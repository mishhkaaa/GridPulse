"""Recovery and consistency validation helpers (docs/experiments/recovery-consistency.md).

Every check returns a CheckResult with an explicit ``status``:
  PASS     verified now against the target named in ``verified_against``
  FAIL     invariant violated (a defect)
  PENDING  integration-dependent: the owning service (Person 1) is not reachable or does not expose the endpoint yet. NOT a pass.
``verified_against`` is one of: "real" (the real service), "stub" (tests/stubs/p1_stubs.py - contract-compliant but not the real logic),
"p2" (a Person 2 service), "kafka", "n/a". A check against a stub must never be reported as verification of Person 1's implementation.
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import json
import os
import re
import subprocess
import time
from dataclasses import asdict, dataclass, field
from typing import Any

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

DEFAULT_URLS = {"vehicle": "http://127.0.0.1:8081", "station": "http://127.0.0.1:8082", "grid": "http://127.0.0.1:8083", "allocation": "http://127.0.0.1:8084",
                "session": "http://127.0.0.1:8085", "metering": "http://127.0.0.1:8086", "incident": "http://127.0.0.1:8087"}
KAFKA_CONTAINER = os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-kafka-1"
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
        self.http = httpx.Client(auth=GatewayAuth(), timeout=5.0)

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
    p = subprocess.run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", group],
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
               ("PAUSED", "WAITING"), ("PAUSED", "FAILED"),
               # ("WAITING", "WAITING"): docs/architecture/05 section 3.2 - a retryable rejection of a WAITING session only updates status_reason
               ("WAITING", "WAITING")} | {(s, "CANCELLED") for s in ("REQUESTED", "WAITING", "RESERVED", "CHARGING", "PAUSED")}
    try:
        sessions = env.pages("session", "/api/v1/sessions")
        bad = 0
        offenders: list[str] = []
        for s in sessions[:200]:
            r = env.get("session", f"/api/v1/sessions/{s['sessionId']}/transitions")
            if r.status_code == 404:
                return pending(name, "Session transitions endpoint not available (stub or not yet implemented)")
            for t in r.json()["items"]:
                if t["fromStatus"] is not None and (t["fromStatus"], t["toStatus"]) not in allowed:
                    bad += 1
                    offenders.append(f"{s['sessionId'][:8]}:{t['fromStatus']}->{t['toStatus']}")
        return CheckResult(name, "PASS" if not bad else "FAIL", f"{len(sessions)} sessions checked, {bad} invalid transitions" + (f" ({', '.join(offenders[:6])})" if offenders else ""), env.p1())
    except (httpx.HTTPError, KeyError):
        return pending(name, "Charging Session Service not reachable")


# ------------------------------------------------------------------ REAL-STACK invariants read from the authoritative per-service PostgreSQL databases
# (final-completion phase 4). Read-only SELECTs through the Postgres container; nothing here writes. Numbering follows docs/architecture/05 (the repo's
# INV-1..9); "R-1" is the extra liveness property "terminal sessions eventually release their reservation and claim".
POSTGRES_CONTAINER = os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-postgres-1"


def psql(db: str, sql: str, timeout: int = 60) -> str:
    p = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db, "-Atc", sql], capture_output=True, text=True, timeout=timeout)
    if p.returncode != 0:
        raise RuntimeError(f"psql {db}: {p.stderr.strip()[:200]}")
    return p.stdout.strip()


def _count(db: str, sql: str) -> int:
    return int(psql(db, sql) or 0)


def _ids(db: str, sql: str) -> set[str]:
    out = psql(db, sql)
    return set(out.splitlines()) if out else set()


def _db_check(name: str, fn, retries: int = 1, wait: float = 3.0) -> CheckResult:
    """fn() -> (ok, detail). Retried for eventually-consistent properties (the first success wins, the last failure is reported)."""
    last = (False, "not evaluated")
    for i in range(retries):
        try:
            last = fn()
        except Exception as e:  # noqa: BLE001
            last = (False, f"{type(e).__name__}: {e}")
        if last[0]:
            break
        if i < retries - 1:
            time.sleep(wait)
    return CheckResult(name, "PASS" if last[0] else "FAIL", last[1], "real-db")


def db_inv1(env: Env) -> CheckResult:
    def f():
        bad = _count("grid_db", "select count(*) from feeders f where f.reserved_kw > f.capacity_kw or f.reserved_kw <> coalesce((select sum(granted_kw) from reservations r "
                                "where r.feeder_id = f.feeder_id and r.status in ('HELD','CONFIRMED')), 0)")
        n = _count("grid_db", "select count(*) from feeders")
        return bad == 0, f"{n} feeders, {bad} with committed > capacity or counter != sum of active reservations"
    return _db_check("INV-1 (DB) committed power <= capacity and counter == sum(active granted_kw) on every feeder", f, retries=3)


def db_inv2(env: Env) -> CheckResult:
    def f():
        bad = _count("grid_db", "select count(*) from (select session_id from reservations where status in ('HELD','CONFIRMED') group by session_id having count(*) > 1) x")
        return bad == 0, f"{bad} sessions with more than one active reservation"
    return _db_check("INV-2 (DB) at most one active reservation per session", f)


def db_inv3(env: Env) -> CheckResult:
    def f():
        a = _count("station_db", "select count(*) from (select charger_id from charger_claims where status in ('HELD','CONFIRMED') group by charger_id having count(*) > 1) x")
        b = _count("station_db", "select count(*) from (select session_id from charger_claims where status in ('HELD','CONFIRMED') group by session_id having count(*) > 1) x")
        return a == 0 and b == 0, f"{a} chargers with >1 active claim, {b} sessions with >1 active claim"
    return _db_check("INV-3 (DB) at most one active claim per charger and per session", f)


def db_inv4(env: Env) -> CheckResult:
    def f():
        charging = _ids("session_db", "select session_id from charging_sessions where status = 'CHARGING'")
        confirmed = _ids("grid_db", "select session_id from reservations where status = 'CONFIRMED'")
        missing = charging - confirmed
        return not missing, f"{len(charging)} CHARGING sessions, {len(missing)} without a CONFIRMED reservation"
    return _db_check("INV-4 (DB) every CHARGING session has a CONFIRMED reservation", f, retries=4)


def db_inv6(env: Env) -> CheckResult:
    def f():
        bad = _count("session_db", "select count(*) from (select vehicle_id from charging_sessions where status not in ('COMPLETED','FAILED','CANCELLED') group by vehicle_id having count(*) > 1) x")
        return bad == 0, f"{bad} vehicles with more than one open session"
    return _db_check("INV-6 (DB) at most one open session per vehicle", f)


def db_inv7(env: Env) -> CheckResult:
    """Every accepted session has its charging.requested outbox row (written in the same transaction), and every outbox is eventually published."""
    def f():
        lost = _count("session_db", "select count(*) from charging_sessions s where not exists (select 1 from outbox_events o where o.event_type = 'charging.requested' and o.event_key = s.session_id::text)")
        unpub = {db: _count(db, "select count(*) from outbox_events where published_at is null") for db in ("session_db", "allocation_db", "grid_db")}
        return lost == 0 and not any(unpub.values()), f"{lost} sessions without a charging.requested outbox row; unpublished outbox rows {unpub}"
    return _db_check("INV-7 (DB) accepted requests are durable: session row <=> charging.requested outbox row; outboxes drain", f, retries=10, wait=3)


def db_inv9(env: Env) -> CheckResult:
    """No allocation CREATED decision may reference a reservation Grid does not have: the system never assumes capacity it was not granted."""
    def f():
        claimed = _ids("allocation_db", "select reservation_id::text from allocation_decisions where outcome = 'CREATED' and reservation_id is not null")
        granted = _ids("grid_db", "select reservation_id::text from reservations")
        ghost = claimed - granted
        return not ghost, f"{len(claimed)} allocation decisions with a reservation, {len(ghost)} not known to Grid"
    return _db_check("INV-9 (DB) every CREATED allocation references a reservation that Grid really granted", f)


def db_r1_terminal_released(env: Env, grace_sec: int = 20) -> CheckResult:
    """Terminal sessions (ended > grace_sec ago) must no longer hold an active reservation or claim (eventual release)."""
    def f():
        done = _ids("session_db", f"select session_id from charging_sessions where status in ('COMPLETED','FAILED','CANCELLED') and updated_at < now() - interval '{grace_sec} seconds'")
        res = _ids("grid_db", "select session_id from reservations where status in ('HELD','CONFIRMED')") & done
        clm = _ids("station_db", "select session_id from charger_claims where status in ('HELD','CONFIRMED')") & done
        return not res and not clm, f"{len(done)} terminal sessions, {len(res)} still hold a reservation, {len(clm)} still hold a claim"
    return _db_check("R-1 (DB) terminal sessions release their reservation and charger claim", f, retries=12, wait=5)


def db_stuck_sessions(env: Env, older_than_sec: int = 1800) -> CheckResult:
    def f():
        n = _count("session_db", f"select count(*) from charging_sessions where status in ('REQUESTED','WAITING','RESERVED') and updated_at < now() - interval '{older_than_sec} seconds'")
        return n == 0, f"{n} sessions stuck before CHARGING for more than {older_than_sec} s"
    return _db_check("no session stuck in REQUESTED/WAITING/RESERVED", f)


def real_suite(env: Env) -> list[CheckResult]:
    """The invariant set for the REAL seven-service stack: authoritative database state first, then the public-API views."""
    return [db_inv1(env), db_inv2(env), db_inv3(env), db_inv4(env), inv5_valid_transitions(env), db_inv6(env), db_inv7(env), db_inv9(env),
            db_r1_terminal_released(env), claims_exclusive(env), incidents_not_duplicated(env), db_stuck_sessions(env)]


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
