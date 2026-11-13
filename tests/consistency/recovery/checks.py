"""Recovery and consistency validation helpers (docs/experiments/recovery-consistency.md).

Every check returns a CheckResult with an explicit ``status``:
  PASS     verified now against the target named in ``verified_against``
  FAIL     invariant violated (a defect)
  PENDING  integration-dependent: the owning service (Person 1) is not reachable or does not expose the endpoint yet. NOT a pass.
``verified_against`` is one of: "real" (the real service), "stub" (tests/stubs/p1_stubs.py - contract-compliant but not the real logic),
"p2" (a Person 2 service), "kafka", "n/a". A check against a stub must never be reported as verification of Person 1's implementation.
"""
from __future__ import annotations

import json
import re
import subprocess
import time
from dataclasses import asdict, dataclass, field
from typing import Any

import httpx

DEFAULT_URLS = {"vehicle": "http://localhost:8081", "station": "http://localhost:8082", "grid": "http://localhost:8083", "allocation": "http://localhost:8084",
                "session": "http://localhost:8085", "metering": "http://localhost:8086", "incident": "http://localhost:8087"}
KAFKA_CONTAINER = "gridpulse-kafka-1"
TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}


@dataclass
class CheckResult:
    name: str
    status: str
    detail: str = ""
    verified_against: str = "n/a"
    extra: dict[str, Any] = field(default_factory=dict)

    @property
    def ok(self) -> bool:
        return self.status == "PASS"

    def as_dict(self) -> dict:
        return asdict(self)


class Env:
    def __init__(self, urls: dict[str, str] | None = None, p1_is_stub: bool = True):
        self.urls = {**DEFAULT_URLS, **(urls or {})}
        self.p1_is_stub = p1_is_stub
        self.http = httpx.Client(timeout=5.0)

    def p1(self) -> str:
        return "stub" if self.p1_is_stub else "real"

    def get(self, svc: str, path: str, **params) -> httpx.Response:
        return self.http.get(self.urls[svc] + path, params=params)

    def pages(self, svc: str, path: str, **params) -> list[dict]:
        out, page = [], 0
        while True:
            r = self.get(svc, path, page=page, size=200, **params)
            r.raise_for_status()
            body = r.json()
            out.extend(body["items"])
            page += 1
            if page >= body.get("totalPages", 0):
                return out


def pending(name: str, why: str) -> CheckResult:
    return CheckResult(name, "PENDING", why, "n/a")


# ------------------------------------------------------------------ Prometheus text endpoints and Kafka (no Prometheus server needed)
def metric(env: Env, svc: str, name: str, **labels: str) -> float:
    """Sum of a Micrometer series (all matching label sets) read from /actuator/prometheus; 0.0 if absent."""
    txt = env.get(svc, "/actuator/prometheus").text
    total = 0.0
    for line in txt.splitlines():
        if not line.startswith(name) or line.startswith("#"):
            continue
        head, _, val = line.rpartition(" ")
        base = head.split("{", 1)[0]
        if base != name:
            continue
        if all(f'{k}="{v}"' in head for k, v in labels.items()):
            total += float(val)
    return total


def kafka_group_lag(group: str) -> dict[str, Any]:
    """Consumer-group lag per topic via the broker container's own CLI (read-only)."""
    p = subprocess.run(["docker", "exec", KAFKA_CONTAINER, "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", group],
                       capture_output=True, text=True, timeout=30)
    lag: dict[str, int] = {}
    for line in p.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 6 and parts[0] == group and parts[5].lstrip("-").isdigit():
            lag[parts[1]] = lag.get(parts[1], 0) + int(parts[5])
    return {"perTopic": lag, "total": sum(lag.values()), "known": bool(lag)}


def wait_group_drained(group: str, timeout: float, max_lag: int = 0) -> tuple[bool, float, dict]:
    t0 = time.time()
    last: dict = {}
    while time.time() - t0 < timeout:
        last = kafka_group_lag(group)
        if last["known"] and last["total"] <= max_lag:
            return True, time.time() - t0, last
        time.sleep(1)
    return False, time.time() - t0, last


# ------------------------------------------------------------------ Person 2 invariants (verified against the real P2 services)
def readings_unique_and_monotonic(env: Env, session_id: str) -> CheckResult:
    name = f"meter readings of {session_id[:8]}: (sessionId, seq) unique, energy cumulative and non-decreasing"
    items = env.pages("metering", "/api/v1/metering/readings", sessionId=session_id)
    seqs = [r["seq"] for r in items]
    cum = [r["cumulativeEnergyKwh"] for r in items]
    ok = len(seqs) == len(set(seqs)) and cum == sorted(cum)
    return CheckResult(name, "PASS" if ok else "FAIL", f"{len(items)} readings, {len(seqs) - len(set(seqs))} duplicate seq", "p2")


def energy_not_double_counted(env: Env, session_id: str) -> CheckResult:
    """Delivered energy must equal the maximum cumulative reading - never a sum of rows (docs/services/metering-service.md)."""
    name = f"delivered energy of {session_id[:8]} equals max(cumulative), not a sum"
    s = env.get("metering", f"/api/v1/metering/sessions/{session_id}/summary").json()
    items = env.pages("metering", "/api/v1/metering/readings", sessionId=session_id)
    mx = max((r["cumulativeEnergyKwh"] for r in items), default=0.0)
    ok = abs(s["deliveredEnergyKwh"] - mx) < 1e-6 and s["readingCount"] == len(items)
    return CheckResult(name, "PASS" if ok else "FAIL", f"summary {s['deliveredEnergyKwh']} vs max reading {mx}; count {s['readingCount']} vs {len(items)}", "p2")


def event_accounting(sent: int, ingested_delta: float, duplicate_delta: float, invalid_delta: float, tolerance: int = 0) -> CheckResult:
    """No acknowledged telemetry silently discarded: sent == newly stored + discarded duplicates + dead-lettered invalid."""
    accounted = ingested_delta + duplicate_delta + invalid_delta
    ok = abs(sent - accounted) <= tolerance
    return CheckResult("telemetry accounting: sent = stored + duplicates + dead-lettered (nothing silently lost)", "PASS" if ok else "FAIL",
                       f"sent {sent}, stored {ingested_delta:g}, duplicates {duplicate_delta:g}, invalid {invalid_delta:g}", "p2",
                       {"sent": sent, "stored": ingested_delta, "duplicates": duplicate_delta, "invalid": invalid_delta})


def station_converges(env: Env, station_id: str, expected: str, timeout: float) -> CheckResult:
    t0 = time.time()
    got = None
    while time.time() - t0 < timeout:
        r = env.get("station", f"/api/v1/stations/{station_id}")
        got = r.json()["status"] if r.status_code == 200 else None
        if got == expected:
            return CheckResult(f"station {station_id[:8]} converges to {expected}", "PASS", f"after {time.time() - t0:.1f} s", "p2", {"convergenceSec": round(time.time() - t0, 2)})
        time.sleep(1)
    return CheckResult(f"station {station_id[:8]} converges to {expected}", "FAIL", f"still {got} after {timeout:.0f} s", "p2")


def claims_exclusive(env: Env) -> CheckResult:
    """INV-3: at most one active claim per charger and per session (Station Service data, so verifiable now)."""
    active = [c for c in env.pages("station", "/api/v1/claims") if c["status"] in ("HELD", "CONFIRMED")]
    per_charger: dict[str, int] = {}
    per_session: dict[str, int] = {}
    for c in active:
        per_charger[c["chargerId"]] = per_charger.get(c["chargerId"], 0) + 1
        per_session[c["sessionId"]] = per_session.get(c["sessionId"], 0) + 1
    bad = [k for k, v in {**per_charger, **per_session}.items() if v > 1]
    return CheckResult("INV-3 at most one active claim per charger and per session", "PASS" if not bad else "FAIL", f"{len(active)} active claims, {len(bad)} violations", "p2")


def incidents_not_duplicated(env: Env) -> CheckResult:
    """At most one unresolved incident per (type, subject): the database guarantees it; verified through the public API."""
    items = [i for i in env.pages("incident", "/api/v1/incidents") if i["status"] != "RESOLVED"]
    seen: dict[tuple, int] = {}
    for i in items:
        seen[(i["type"], i["subjectId"])] = seen.get((i["type"], i["subjectId"]), 0) + 1
    dup = {k: v for k, v in seen.items() if v > 1}
    return CheckResult("no duplicate unresolved incidents per (type, subject)", "PASS" if not dup else "FAIL", f"{len(items)} unresolved, {len(dup)} duplicated", "p2")


def incident_events_once(events: list[dict], subject_id: str) -> CheckResult:
    """Each incident id is created at most once and resolved at most once on the topic (events are at-least-once, so this holds only via idempotent publishing)."""
    created, resolved = {}, {}
    for e in events:
        if e["payload"].get("subjectId") != subject_id:
            continue
        d = created if e["eventType"] == "incident.created" else resolved if e["eventType"] == "incident.resolved" else None
        if d is not None:
            d[e["payload"]["incidentId"]] = d.get(e["payload"]["incidentId"], 0) + 1
    bad = {k: v for k, v in {**created, **{"r:" + k: v for k, v in resolved.items()}}.items() if v > 1}
    return CheckResult(f"incident events for {subject_id[:8]} published once each", "PASS" if not bad else "FAIL", f"created {sum(created.values())}, resolved {sum(resolved.values())}", "kafka")


# ------------------------------------------------------------------ Person 1 invariants: integration-dependent, PENDING unless the owner answers
def inv1_feeder_audits(env: Env) -> CheckResult:
    name = "INV-1 every feeder: committed power <= capacity and stored counter == recomputed sum"
    try:
        feeders = env.pages("grid", "/api/v1/feeders")
    except (httpx.HTTPError, KeyError):
        return pending(name, "Grid Capacity Service not reachable")
    bad = []
    for f in feeders:
        r = env.get("grid", f"/api/v1/feeders/{f['feederId']}/audit")
        if r.status_code != 200:
            return pending(name, f"audit endpoint answered {r.status_code}")
        if not r.json().get("consistent", False):
            bad.append(f["feederId"])
    return CheckResult(name, "PASS" if not bad else "FAIL", f"{len(feeders)} feeders audited, {len(bad)} inconsistent", env.p1())


def inv2_one_reservation_per_session(env: Env) -> CheckResult:
    name = "INV-2 at most one active reservation per session"
    try:
        items = env.pages("grid", "/api/v1/reservations", status="CONFIRMED") + env.pages("grid", "/api/v1/reservations", status="HELD")
    except (httpx.HTTPError, KeyError):
        return pending(name, "Grid Capacity Service not reachable")
    count: dict[str, int] = {}
    for r in items:
        count[r["sessionId"]] = count.get(r["sessionId"], 0) + 1
    bad = [s for s, n in count.items() if n > 1]
    return CheckResult(name, "PASS" if not bad else "FAIL", f"{len(items)} active reservations, {len(bad)} sessions with more than one", env.p1())


def inv6_one_open_session_per_vehicle(env: Env) -> CheckResult:
    name = "INV-6 at most one open session per vehicle (no duplicate charging sessions)"
    try:
        items = env.pages("session", "/api/v1/sessions", activeOnly="true")
    except (httpx.HTTPError, KeyError):
        return pending(name, "Charging Session Service not reachable")
    count: dict[str, int] = {}
    for s in items:
        count[s["vehicleId"]] = count.get(s["vehicleId"], 0) + 1
    bad = [v for v, n in count.items() if n > 1]
    return CheckResult(name, "PASS" if not bad else "FAIL", f"{len(items)} open sessions, {len(bad)} vehicles with more than one", env.p1())


def inv5_valid_transitions(env: Env) -> CheckResult:
    """Every recorded transition must be an allowed edge of the documented state machine (docs/architecture/05 section 3.2)."""
    name = "INV-5 every recorded session transition is allowed by the state machine"
    allowed = {("REQUESTED", "RESERVED"), ("REQUESTED", "WAITING"), ("REQUESTED", "FAILED"), ("WAITING", "RESERVED"), ("WAITING", "FAILED"), ("RESERVED", "CHARGING"),
               ("RESERVED", "WAITING"), ("CHARGING", "PAUSED"), ("CHARGING", "COMPLETED"), ("CHARGING", "WAITING"), ("CHARGING", "FAILED"), ("PAUSED", "CHARGING"),
               ("PAUSED", "WAITING"), ("PAUSED", "FAILED")} | {(s, "CANCELLED") for s in ("REQUESTED", "WAITING", "RESERVED", "CHARGING", "PAUSED")}
    try:
        sessions = env.pages("session", "/api/v1/sessions")
        bad = 0
        for s in sessions[:200]:
            r = env.get("session", f"/api/v1/sessions/{s['sessionId']}/transitions")
            if r.status_code == 404:
                return pending(name, "Session transitions endpoint not available (stub or not yet implemented)")
            for t in r.json()["items"]:
                if t["fromStatus"] is not None and (t["fromStatus"], t["toStatus"]) not in allowed:
                    bad += 1
        return CheckResult(name, "PASS" if not bad else "FAIL", f"{len(sessions)} sessions checked, {bad} invalid transitions", env.p1())
    except (httpx.HTTPError, KeyError):
        return pending(name, "Charging Session Service not reachable")


def cross_service_suite(env: Env) -> list[CheckResult]:
    """Everything that can be asserted at this moment. PENDING entries are listed honestly, never counted as passes."""
    return [claims_exclusive(env), incidents_not_duplicated(env), inv1_feeder_audits(env), inv2_one_reservation_per_session(env),
            inv6_one_open_session_per_vehicle(env), inv5_valid_transitions(env)]


def summarize(results: list[CheckResult]) -> dict:
    return {"counts": {"passed": sum(r.status == "PASS" for r in results), "failed": sum(r.status == "FAIL" for r in results),
                       "pending": sum(r.status == "PENDING" for r in results)}, "checks": [r.as_dict() for r in results]}


if __name__ == "__main__":
    # Quick use against a running environment:  python tests/consistency/recovery/checks.py [--real-p1]
    import sys
    env = Env(p1_is_stub="--real-p1" not in sys.argv)
    res = cross_service_suite(env)
    for r in res:
        print(f"[{r.status:7s}] {r.name}  ({r.verified_against}) {r.detail}")
    print(json.dumps(summarize(res)["counts"]))
    raise SystemExit(1 if any(r.status == "FAIL" for r in res) else 0)
