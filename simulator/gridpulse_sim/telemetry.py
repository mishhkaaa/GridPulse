"""Telemetry producer: the simulator acts as charger hardware and publishes meter.reading.recorded straight to Kafka (ADR-0009)."""
from __future__ import annotations

import json
import threading
import uuid
from datetime import datetime, timezone

TOPIC = "gridpulse.telemetry.raw.v1"
PRODUCER_NAME = "Simulated charger device (simulator)"


def build_reading(session_id: str, charger_id: str, seq: int, measured_at_iso: str, power_kw: float, cumulative_kwh: float, soc_percent: float,
                  correlation_id: str | None = None) -> dict:
    """The full envelope (docs/contracts/event-catalog.md). Idempotency key at the consumer is (sessionId, seq): seq is monotonic per session."""
    return {
        "eventId": str(uuid.uuid4()), "eventType": "meter.reading.recorded", "schemaVersion": 1,
        "occurredAt": measured_at_iso, "producer": PRODUCER_NAME, "aggregateType": "ChargingSession", "aggregateId": session_id,
        "correlationId": correlation_id or str(uuid.uuid4()), "causationId": None,
        "payload": {"sessionId": session_id, "chargerId": charger_id, "seq": seq, "measuredAt": measured_at_iso,
                    "powerKw": round(power_kw, 3), "cumulativeEnergyKwh": round(cumulative_kwh, 4), "socPercent": round(min(100.0, max(0.0, soc_percent)), 2)},
    }


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


class TelemetryProducer:
    """Thin wrapper over confluent-kafka with delivery accounting and backpressure handling (BufferError => poll and retry)."""

    def __init__(self, bootstrap: str, topic: str = TOPIC, extra_conf: dict | None = None):
        from confluent_kafka import Producer  # imported lazily so unit tests and `plan`/`validate` need no broker library
        conf = {"bootstrap.servers": bootstrap, "acks": "all", "enable.idempotence": True, "linger.ms": 20, "compression.type": "lz4",
                "queue.buffering.max.messages": 200000, "client.id": "gridpulse-sim"}
        conf.update(extra_conf or {})
        self._p = Producer(conf)
        self.topic = topic
        self.sent = 0
        self.delivered = 0
        self.errors = 0
        self._lock = threading.Lock()

    def _on_delivery(self, err, msg) -> None:
        with self._lock:
            if err is None:
                self.delivered += 1
            else:
                self.errors += 1

    def send(self, reading: dict) -> None:
        payload = json.dumps(reading, separators=(",", ":")).encode("utf-8")
        key = reading["payload"]["sessionId"].encode("utf-8")
        while True:
            try:
                self._p.produce(self.topic, key=key, value=payload, on_delivery=self._on_delivery)
                break
            except BufferError:
                self._p.poll(0.05)  # local queue full: apply backpressure instead of dropping
        self.sent += 1
        self._p.poll(0)

    def flush(self, timeout: float = 30.0) -> int:
        return self._p.flush(timeout)
