#!/usr/bin/env python3
"""Dead-letter handling of Person 1's consumers on the REAL stack (final-completion phase 1.5).

Publishes one poison record (not JSON) to gridpulse.grid.events.v1, which Allocation and Charging Session both consume, and proves:
  1. the record is published to gridpulse.grid.events.v1.dlq with x-dlq-reason / x-original-topic / x-original-partition / x-original-offset,
  2. the consumer groups of both P1 services return to lag 0 (the poison record does NOT block the partition),
  3. a valid event published afterwards is still consumed (lag 0 again).

    python tests/integration/real_dlq.py

Evidence: docs/progress/evidence/real-dlq-<UTC>.json. Exit 0 only if every check passes.
NOTE: the poison record is also dead-lettered by any other service that consumes the topic; the DLQ record it leaves behind is test data
(replay or acknowledge it through the Incident service if a CONSUMER_DLQ incident is raised).
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

from confluent_kafka import Consumer, Producer, TopicPartition

ROOT = Path(__file__).resolve().parents[2]
DOCKER = shutil.which("docker") or r"C:\Users\mishk\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe"
TOPIC = "gridpulse.grid.events.v1"
DLQ = TOPIC + ".dlq"
GROUPS = ["allocation-service", "charging-session-service"]
BOOT = "127.0.0.1:9092"


def lag(group: str) -> int | None:
    r = subprocess.run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", group],
                       capture_output=True, text=True, timeout=60)
    total, seen = 0, False
    for line in r.stdout.splitlines():
        p = line.split()
        if len(p) >= 6 and p[0] == group and p[1] == TOPIC and p[5].lstrip("-").isdigit():
            total += int(p[5])
            seen = True
    return total if seen else None


def wait_lag_zero(timeout=120) -> bool:
    end = time.time() + timeout
    while time.time() < end:
        if all(lag(g) == 0 for g in GROUPS):
            return True
        time.sleep(3)
    return False


def dlq_records_after(marker: bytes, timeout=45):
    """All DLQ copies of the poison record (several services consume the topic, each dead-letters its own copy)."""
    c = Consumer({"bootstrap.servers": BOOT, "group.id": "dlq-read-" + uuid.uuid4().hex[:8], "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([DLQ])
    found, end = [], time.time() + timeout
    while time.time() < end:
        m = c.poll(1.0)
        if m is None or m.error():
            continue
        if marker in (m.value() or b""):
            found.append({"headers": {k: v.decode("utf-8", "replace") for k, v in (m.headers() or [])}, "value": m.value().decode("utf-8", "replace")})
    c.close()
    return found


def main() -> int:
    checks = []

    def check(name, ok, detail=""):
        checks.append({"check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""))

    check("consumer lag is 0 before the test", wait_lag_zero(), "")
    marker = "POISON-" + uuid.uuid4().hex
    p = Producer({"bootstrap.servers": BOOT, "enable.idempotence": True})
    p.produce(TOPIC, key=b"poison", value=f"this is not json {marker}".encode())
    p.flush(30)
    print("published poison record", marker)

    recs = dlq_records_after(marker.encode())
    check("poison record reached the .dlq topic", bool(recs), f"{len(recs)} copies")
    for svc, pkg in (("allocation-service", "com.gridpulse.allocation"), ("charging-session-service", "com.gridpulse.session")):
        mine = [r for r in recs if pkg in r["headers"].get("x-dlq-exception", "")]
        check(f"{svc} dead-lettered its copy", bool(mine))
        if mine:
            h = mine[0]["headers"]
            for k in ("x-dlq-reason", "x-dlq-exception", "x-original-topic", "x-original-partition", "x-original-offset"):
                check(f"{svc}: DLQ header {k} present", k in h, h.get(k, "")[:100])
            check(f"{svc}: x-original-topic is the source topic", h.get("x-original-topic") == TOPIC)
    check("consumer groups of both P1 services return to lag 0 (partition not blocked)", wait_lag_zero(180),
          f"lags={ {g: lag(g) for g in GROUPS} }")

    # a valid event after the poison one must still be consumed
    ev = {"eventId": str(uuid.uuid4()), "eventType": "grid.capacity.changed", "eventVersion": 1, "occurredAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z"),
          "producer": "real_dlq-test", "correlationId": str(uuid.uuid4()), "causationId": None,
          "payload": {"feederId": str(uuid.uuid4()), "version": 1, "previousKw": 10, "newKw": 10, "reservedKw": 0, "availableKw": 10, "reason": "TEST", "curtailed": False}}
    p.produce(TOPIC, key=ev["payload"]["feederId"].encode(), value=json.dumps(ev).encode())
    p.flush(30)
    check("a valid event published after the poison one is consumed (lag 0)", wait_lag_zero(120))

    ok = all(c["status"] == "PASS" for c in checks)
    out = ROOT / "docs/progress/evidence" / f"real-dlq-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "topic": TOPIC, "marker": marker, "dlqRecord": recs[:1], "checks": checks}, indent=2), encoding="utf-8")
    print(f"\n{'DLQ TEST PASSED' if ok else 'DLQ TEST FAILED'} - evidence: {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
