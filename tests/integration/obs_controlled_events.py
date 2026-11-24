#!/usr/bin/env python3
"""Controlled, safe events that make failure-only metrics observable (final verification sprint, phase 4). Isolated stack only.

  1. Incident recovery: take a station that has an OPEN STATION_OUTAGE incident and send it a heartbeat -> station.online -> the incident is
     RESOLVED -> gridpulse_incident_recovery_seconds gets its first observation.
  2. Reconciliation finding: create a short-lived reservation for a session that does not exist (an "orphan", INV-2 is not violated: it is one reservation)
     -> the next reconciliation run reports R1_ORPHAN_RESERVATION and repairs it -> gridpulse_reconciliation_findings_total{check="R1"}.

    python tests/integration/obs_controlled_events.py
Evidence: docs/progress/evidence/obs-controlled-events-<UTC>.json. Exit 0 only if both effects are observed.
"""
from __future__ import annotations

import json
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

ROOT = Path(__file__).resolve().parents[2]
GW = "http://127.0.0.1:8080"
PROM = "http://127.0.0.1:9090"
http = httpx.Client(auth=GatewayAuth(), timeout=30.0)
checks: list[dict] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""))
    return ok


def prom(q: str) -> list:
    return http.get(PROM + "/api/v1/query", params={"query": q}).json()["data"]["result"]


def wait(pred, timeout: float, every: float = 3.0):
    end = time.time() + timeout
    while time.time() < end:
        r = pred()
        if r:
            return r
        time.sleep(every)
    return None


def main() -> int:
    print("1. incident recovery")
    inc = http.get(f"{GW}/api/v1/incidents", params={"size": 200}).json()["items"]
    open_out = [i for i in inc if i["type"] == "STATION_OUTAGE" and i["status"] != "RESOLVED" and i["subjectType"] == "STATION"]
    if check("an OPEN STATION_OUTAGE incident exists to recover", bool(open_out), f"{len(open_out)} open"):
        target = open_out[0]
        sid = target["subjectId"]
        t0 = time.time()
        for _ in range(8):   # heartbeats for a few seconds so the station stays online
            http.post(f"{GW}/api/v1/stations/{sid}/heartbeat")
            time.sleep(1)
        resolved = wait(lambda: next((i for i in http.get(f"{GW}/api/v1/incidents", params={"size": 200}).json()["items"] if i["incidentId"] == target["incidentId"] and i["status"] == "RESOLVED"), None), 90)
        check("the incident is RESOLVED after the station heartbeats again", resolved is not None, f"after {time.time() - t0:.0f} s" + (f", timeToRecoverSec={resolved['timeToRecoverSec']}" if resolved else ""))
        time.sleep(8)   # one scrape interval + margin
        s = prom("gridpulse_incident_recovery_seconds_count")
        check("gridpulse_incident_recovery_seconds now has observations", bool(s) and sum(float(x["value"][1]) for x in s) >= 1, str([(x["metric"].get("type"), x["value"][1]) for x in s]))

    print("2. reconciliation finding")
    feeders = http.get(f"{GW}/api/v1/feeders", params={"size": 200}).json()["items"]
    feeder = feeders[-1]["feederId"]
    ghost_session = str(uuid.uuid4())
    r = http.post(f"{GW}/api/v1/reservations", json={"requestId": str(uuid.uuid4()), "sessionId": ghost_session, "feederId": feeder, "requestedKw": 1, "minKw": 1, "priority": 50, "ttlSec": 120},
                  headers={"Idempotency-Key": str(uuid.uuid4())})
    if check("orphan reservation created for a session that does not exist", r.status_code in (200, 201), f"HTTP {r.status_code} {r.text[:120]}"):
        before = sum(float(x["value"][1]) for x in prom('gridpulse_reconciliation_findings_total{check="R1"}'))
        found = wait(lambda: sum(float(x["value"][1]) for x in prom('gridpulse_reconciliation_findings_total{check="R1"}')) > before, 150, 5)
        check("the reconciler reported an R1 finding", bool(found), f"R1 findings {before:g} -> {sum(float(x['value'][1]) for x in prom('gridpulse_reconciliation_findings_total{check=\"R1\"}')):g}")
        res = http.get(f"{GW}/api/v1/reservations", params={"sessionId": ghost_session}).json()["items"]
        gone = wait(lambda: all(x["status"] == "RELEASED" for x in http.get(f"{GW}/api/v1/reservations", params={"sessionId": ghost_session}).json()["items"]), 120, 5)
        check("the orphan reservation was repaired (released), capacity is back", bool(gone), str([x["status"] for x in res]))
    ok = all(c["status"] == "PASS" for c in checks)
    out = ROOT / "docs/progress/evidence" / f"obs-controlled-events-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "checks": checks}, indent=2), encoding="utf-8")
    print(f"\n{'CONTROLLED EVENTS PASSED' if ok else 'CONTROLLED EVENTS FAILED'} - {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
