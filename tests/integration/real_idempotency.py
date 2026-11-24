#!/usr/bin/env python3
"""Consumer idempotency against the REAL services (integration sprint 1, step 4).

Re-publishes every event of the most recent real_flow run (byte-identical, same key, same eventId) three times each and proves that no
service changes state and no new event is emitted: INV-8 "processing the same event twice has the same effect as once".

    python tests/integration/real_flow.py        # first (creates the events)
    python tests/integration/real_idempotency.py

Evidence: docs/progress/evidence/real-idempotency-<UTC>.json. Exit 0 only if every snapshot is identical.
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import glob
import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import httpx
import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

from confluent_kafka import Consumer, Producer

ROOT = Path(__file__).resolve().parents[2]
DOCKER = shutil.which("docker") or r"C:\Users\mishk\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe"
U = {"station": "http://127.0.0.1:8082", "grid": "http://127.0.0.1:8083", "allocation": "http://127.0.0.1:8084", "session": "http://127.0.0.1:8085", "metering": "http://127.0.0.1:8086",
     "incident": "http://127.0.0.1:8087"}
if os.environ.get("GRIDPULSE_RUNTIME", "").lower() == "k8s":   # Minikube: the authenticated gateway is the only HTTP entry point
    U = {k: "http://127.0.0.1:8080" for k in U}
DBS = ["vehicle_db", "station_db", "grid_db", "allocation_db", "session_db", "metering_db", "incident_db"]
GROUPS = ["station-service", "grid-capacity-service", "allocation-service", "charging-session-service", "metering-service", "incident-recovery-service"]
TOPICS = ["vehicle", "station", "grid", "allocation", "session", "incident"]
http = httpx.Client(auth=GatewayAuth(), timeout=60.0)


def psql(db, sql):
    r = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db, "-Atc", sql], capture_output=True, text=True, timeout=60)
    return r.stdout.strip() if r.returncode == 0 else "ERR:" + r.stderr[:100]


def lag_total() -> int | None:
    total = 0
    for g in GROUPS:
        r = subprocess.run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", g],
                           capture_output=True, text=True, timeout=60)
        for line in r.stdout.splitlines():
            p = line.split()
            if len(p) >= 6 and p[0] == g and p[5].lstrip("-").isdigit():
                total += int(p[5])
    return total


EVENT_IDS: list[str] = []
SCOPE_IDS: set[str] = set()


def snapshot(session_ids: list[str], feeder: str) -> dict:
    snap: dict = {"sessions": {}, "outbox": {}, "processed": {}}
    for sid in session_ids:
        s = http.get(f"{U['session']}/api/v1/sessions/{sid}").json()
        t = http.get(f"{U['session']}/api/v1/sessions/{sid}/transitions").json()["items"]
        res = http.get(f"{U['grid']}/api/v1/reservations", params={"sessionId": sid}).json()["items"]
        al = http.get(f"{U['allocation']}/api/v1/allocations", params={"sessionId": sid}).json()["items"]
        cl = http.get(f"{U['station']}/api/v1/claims", params={"sessionId": sid}).json()["items"]
        m = http.get(f"{U['metering']}/api/v1/metering/sessions/{sid}/summary").json()
        snap["sessions"][sid[:8]] = {"status": s["status"], "version": s["version"], "deliveredEnergyKwh": s["deliveredEnergyKwh"], "transitions": len(t),
                                     "reservations": [(r["reservationId"][:8], r["status"], r["releaseReason"], r["grantedKw"]) for r in res],
                                     "allocations": [(a["allocationId"][:8], a["outcome"]) for a in al], "claims": [(c["status"]) for c in cl],
                                     "meter": (m["deliveredEnergyKwh"], m["readingCount"], m["lastSeq"])}
    snap["feeder"] = http.get(f"{U['grid']}/api/v1/feeders/{feeder}").json()
    snap["feeder"] = {k: snap["feeder"][k] for k in ("capacityKw", "committedKw", "version")}
    for db in DBS:
        run_ids = "|".join(sorted(set(session_ids) | SCOPE_IDS))   # outbox rows about THIS run's entities (global counts also move with unrelated activity)
        snap["outbox"][db] = psql(db, f"select count(*) from outbox_events where payload::text ~ '({run_ids})'")
    # Scoped to what duplicates could affect. Global totals (all processed_events rows, all incidents) also move with unrelated background activity
    # (heartbeat timeouts of earlier fixtures, timers), which made them flaky on a system that is not quiescent.
    ids_sql = ",".join(f"'{i}'" for i in EVENT_IDS) or "'00000000-0000-0000-0000-000000000000'"
    for db in ("grid_db", "allocation_db", "session_db", "station_db", "incident_db", "metering_db"):
        snap["processed"][db] = psql(db, f"select count(*) from processed_events where event_id in ({ids_sql})")
    scope = set(session_ids) | SCOPE_IDS
    items = http.get(f"{U['incident']}/api/v1/incidents", params={"size": 200}).json()["items"]
    snap["incidents"] = sorted((i["incidentId"], i["status"]) for i in items if i["subjectId"] in scope)
    return snap


def main() -> int:
    ev_files = sorted(glob.glob(str(ROOT / "docs/progress/evidence/real-flow-*.json")))
    passed = [f for f in ev_files if json.load(open(f, encoding="utf-8")).get("passed")]
    if not passed:
        print("no passing real-flow evidence: run tests/integration/real_flow.py first", file=sys.stderr)
        return 2
    ev = json.load(open(passed[-1], encoding="utf-8"))
    sids, feeder, t0 = ev["ids"]["sessions"], ev["ids"]["feeder"], ev["startedAt"]
    print(f"using {Path(passed[-1]).name}: sessions {[s[:8] for s in sids]}")

    # collect the run's events with their exact bytes
    c = Consumer({"bootstrap.servers": "127.0.0.1:9092", "group.id": "idem-read-" + uuid.uuid4().hex[:8], "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([f"gridpulse.{t}.events.v1" for t in TOPICS])
    msgs, idle = [], time.time() + 8
    while time.time() < idle:
        m = c.poll(0.5)
        if m is None or m.error():
            continue
        idle = time.time() + 3
        try:
            e = json.loads(m.value())
        except ValueError:
            continue
        pl = e.get("payload", {})
        if e.get("occurredAt", "") >= t0 and (pl.get("sessionId") in sids or pl.get("feederId") == feeder or pl.get("vehicleId") in ev["ids"]["vehicles"] or pl.get("stationId") == ev["ids"]["station"]):
            msgs.append((m.topic(), m.key(), m.value(), e["eventType"]))
    c.close()
    by_type: dict[str, int] = {}
    for *_, et in msgs:
        by_type[et] = by_type.get(et, 0) + 1
    print("events to re-deliver:", by_type)
    EVENT_IDS.extend(json.loads(v)["eventId"] for _, _, v, _ in msgs)
    SCOPE_IDS.update([ev["ids"]["station"], feeder, *ev["ids"]["vehicles"], *ev["ids"].get("chargers", [])])
    must = {"allocation.created", "charging.started", "charging.completed", "grid.reservation.released", "charging.requested"}
    checks = [{"check": "run events found for the P1 flows", "status": "PASS" if must <= set(by_type) else "FAIL", "detail": str(sorted(set(by_type)))}]

    # make sure the system is quiet, then take the baseline
    for _ in range(60):
        if lag_total() == 0:
            break
        time.sleep(3)
    time.sleep(5)
    before = snapshot(sids, feeder)

    p = Producer({"bootstrap.servers": "127.0.0.1:9092", "enable.idempotence": True})
    n = 0
    for topic, key, value, _ in msgs:
        for _ in range(3):
            p.produce(topic, key=key, value=value)
            n += 1
    p.flush(60)
    print(f"re-published {n} duplicate messages ({len(msgs)} events x 3)")
    time.sleep(5)
    for _ in range(120):
        if lag_total() == 0:
            break
        time.sleep(3)
    time.sleep(8)
    after = snapshot(sids, feeder)

    for section in ("sessions", "feeder", "processed", "incidents"):
        checks.append({"check": f"{section} identical after duplicate delivery", "status": "PASS" if before[section] == after[section] else "FAIL",
                       "detail": "" if before[section] == after[section] else f"before={before[section]} after={after[section]}"})
    ob_equal = before["outbox"] == after["outbox"]
    checks.append({"check": "no new outbox events in any service (duplicates caused no new effects)", "status": "PASS" if ob_equal else "FAIL",
                   "detail": "" if ob_equal else f"before={before['outbox']} after={after['outbox']}"})
    for c_ in checks:
        print(f"  [{c_['status']}] {c_['check']}" + (f" - {c_['detail'][:300]}" if c_["detail"] else ""))
    ok = all(c_["status"] == "PASS" for c_ in checks)
    out = ROOT / "docs/progress/evidence" / f"real-idempotency-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "basedOn": Path(passed[-1]).name, "duplicatesPublished": n, "eventTypes": by_type, "before": before, "after": after, "checks": checks}, indent=2), encoding="utf-8")
    print(f"\n{'IDEMPOTENCY PASSED' if ok else 'IDEMPOTENCY FAILED'} - evidence: {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
