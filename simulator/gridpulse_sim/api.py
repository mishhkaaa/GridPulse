"""REST client for the public GridPulse APIs (via the gateway or direct service URLs). The simulator never touches a database."""
from __future__ import annotations

import threading
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

import httpx

from .gwauth import GatewayAuth


@dataclass
class Metrics:
    """Request-level statistics for run-summary.schema.json (http block). Thread-safe."""
    requests: int = 0
    errors: int = 0
    status_counts: dict[str, int] = field(default_factory=dict)
    latencies_ms: list[float] = field(default_factory=list)
    _lock: threading.Lock = field(default_factory=threading.Lock, repr=False)

    def record(self, status: int, latency_ms: float) -> None:
        with self._lock:
            self.requests += 1
            if status == 0 or status >= 500:
                self.errors += 1
            self.status_counts[str(status)] = self.status_counts.get(str(status), 0) + 1
            self.latencies_ms.append(latency_ms)

    def percentile(self, q: float) -> float:
        with self._lock:
            xs = sorted(self.latencies_ms)
        if not xs:
            return 0.0
        return round(xs[min(len(xs) - 1, int(q / 100.0 * len(xs)))], 3)

    def summary(self) -> dict:
        return {"requests": self.requests, "errors": self.errors, "statusCounts": dict(self.status_counts),
                "latencyMs": {"p50": self.percentile(50), "p95": self.percentile(95), "p99": self.percentile(99)}}


@dataclass
class Result:
    status: int
    body: Any
    latency_ms: float

    @property
    def ok(self) -> bool:
        return 200 <= self.status < 300


class Api:
    def __init__(self, urls: dict[str, str], metrics: Metrics | None = None, timeout_s: float = 30.0, client: httpx.Client | None = None):
        """urls: service name (vehicle|station|grid|session) -> base URL."""
        self.urls = urls
        self.metrics = metrics or Metrics()
        self.http = client or httpx.Client(auth=GatewayAuth(), timeout=timeout_s, limits=httpx.Limits(max_connections=64, max_keepalive_connections=32))

    def _call(self, method: str, service: str, path: str, *, json: Any = None, idem: bool = False, correlation: str | None = None) -> Result:
        headers = {"X-Correlation-Id": correlation or str(uuid.uuid4())}
        if idem:
            headers["Idempotency-Key"] = str(uuid.uuid4())
        t0 = time.perf_counter()
        try:
            r = self.http.request(method, self.urls[service] + path, json=json, headers=headers)
            status, body = r.status_code, (r.json() if r.content and "json" in r.headers.get("content-type", "") else None)
        except (httpx.HTTPError, ValueError):
            status, body = 0, None
        latency = (time.perf_counter() - t0) * 1000.0
        self.metrics.record(status, latency)
        return Result(status, body, latency)

    # ---- setup
    def create_feeder(self, name: str, capacity_kw: float) -> Result:
        return self._call("POST", "grid", "/api/v1/feeders", json={"name": name, "capacityKw": capacity_kw}, idem=True)

    def create_station(self, name: str, feeder_id: str, chargers: list[dict]) -> Result:
        return self._call("POST", "station", "/api/v1/stations", json={"name": name, "feederId": feeder_id, "chargers": chargers}, idem=True)

    def register_vehicle(self, reg: str, battery_kwh: float, max_kw: float, connector: str, priority: str) -> Result:
        return self._call("POST", "vehicle", "/api/v1/vehicles", idem=True, json={"registrationNumber": reg, "batteryCapacityKwh": battery_kwh,
                                                                                 "maxChargePowerKw": max_kw, "connectorType": connector, "priorityClass": priority})

    # ---- runtime
    def request_session(self, vehicle_id: str, station_id: str | None, initial: float, target: float, departure_at: str) -> Result:
        body = {"vehicleId": vehicle_id, "initialSocPercent": initial, "targetSocPercent": target, "departureAt": departure_at}
        if station_id:
            body["stationId"] = station_id
        return self._call("POST", "session", "/api/v1/sessions", json=body, idem=True)

    def get_session(self, session_id: str) -> Result:
        return self._call("GET", "session", f"/api/v1/sessions/{session_id}")

    def cancel_session(self, session_id: str, reason: str) -> Result:
        return self._call("POST", "session", f"/api/v1/sessions/{session_id}/cancel", json={"reason": reason})

    def fault_charger(self, charger_id: str, reason: str) -> Result:
        return self._call("POST", "station", f"/api/v1/chargers/{charger_id}/fault", json={"reason": reason})

    def recover_charger(self, charger_id: str) -> Result:
        return self._call("POST", "station", f"/api/v1/chargers/{charger_id}/recover")

    def heartbeat(self, station_id: str) -> Result:
        return self._call("POST", "station", f"/api/v1/stations/{station_id}/heartbeat")

    def station_offline(self, station_id: str) -> Result:
        return self._call("POST", "station", f"/api/v1/stations/{station_id}/offline")

    def station_online(self, station_id: str) -> Result:
        return self._call("POST", "station", f"/api/v1/stations/{station_id}/online")

    def get_feeder(self, feeder_id: str) -> Result:
        return self._call("GET", "grid", f"/api/v1/feeders/{feeder_id}")

    def set_capacity(self, feeder_id: str, capacity_kw: float, reason: str, expected_version: int | None = None) -> Result:
        body: dict = {"capacityKw": capacity_kw, "reason": reason}
        if expected_version is not None:
            body["expectedVersion"] = expected_version
        return self._call("PUT", "grid", f"/api/v1/feeders/{feeder_id}/capacity", json=body)

    def close(self) -> None:
        self.http.close()
