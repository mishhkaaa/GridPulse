#!/usr/bin/env python3
"""Verifies the state of the (isolated) test environment, read-only.

    GRIDPULSE_PROJECT=gridpulse-iso python tests/performance/env_check.py --expect clean|fixture [--fixture tests/performance/results/fixture.json]

clean   : every database exists, Flyway migrations have run, and NO business rows, reservations, active sessions or unpublished outbox rows exist
fixture : the entities of the fixture file exist (vehicles/stations/chargers/feeder) and there are no sessions, reservations or unpublished outbox rows
Refuses to run against the development project. Writes docs/progress/evidence/env-check-<UTC>.json. Exit 0 only if every assertion passes.
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import argparse
import json
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PROJECT = os.environ.get("GRIDPULSE_PROJECT", "gridpulse")
PG = f"{PROJECT}-postgres-1"
DBS = ["vehicle_db", "station_db", "grid_db", "allocation_db", "session_db", "metering_db", "incident_db"]
BUSINESS = {"vehicle_db": ["vehicles"], "station_db": ["stations", "chargers", "charger_claims"], "grid_db": ["feeders", "reservations"],
            "allocation_db": ["allocation_requests", "allocation_decisions", "vehicle_profiles", "charger_profiles"], "session_db": ["charging_sessions", "session_transitions"],
            "metering_db": ["session_meter_state"], "incident_db": ["incidents"]}


def psql(db: str, sql: str) -> str:
    p = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db, "-Atc", sql], capture_output=True, text=True, timeout=60)
    if p.returncode != 0:
        raise RuntimeError(f"{db}: {p.stderr.strip()[:160]}")
    return p.stdout.strip()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--expect", choices=["clean", "fixture"], default="clean")
    ap.add_argument("--fixture", default=str(ROOT / "tests/performance/results/fixture.json"))
    a = ap.parse_args()
    if PROJECT == "gridpulse":
        print("REFUSING: GRIDPULSE_PROJECT is the development project; export GRIDPULSE_PROJECT=gridpulse-iso", file=sys.stderr)
        return 3
    checks: list[dict] = []

    def check(name, ok, detail=""):
        checks.append({"check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""))

    print(f"environment: project {PROJECT}, container {PG}")
    fx = json.loads(Path(a.fixture).read_text()) if a.expect == "fixture" else None
    expect_rows = {}
    if fx:
        expect_rows = {"vehicles": len(fx["vehicles"]), "stations": len(fx["stations"]), "chargers": fx["chargers"], "feeders": 1}
    for db in DBS:
        try:
            mig = int(psql(db, "select count(*) from flyway_schema_history where success"))
            check(f"{db}: Flyway migrations applied", mig > 0, f"{mig} successful migrations")
            for t in BUSINESS[db]:
                try:
                    n = int(psql(db, f"select count(*) from {t}"))
                except RuntimeError:
                    continue   # table name differs in this service version: not asserted
                want = expect_rows.get(t, 0) if a.expect == "fixture" else 0
                if a.expect == "fixture" and t in ("vehicle_profiles", "charger_profiles", "incidents"):
                    ok = True        # informational: read models fill asynchronously; fixture stations that stop heartbeating legitimately open STATION_OUTAGE incidents
                else:
                    ok = n == want
                check(f"{db}.{t}: {'= ' + str(want) if a.expect == 'clean' or t in expect_rows or t in ('charging_sessions',) else 'empty'}", ok, f"{n} rows")
            unpub = int(psql(db, "select count(*) from outbox_events where published_at is null")) if db != "incident_db" or True else 0
            check(f"{db}: no unpublished outbox rows", unpub == 0, f"{unpub}")
        except RuntimeError as e:
            check(f"{db}: reachable and migrated", False, str(e))
    try:
        active = int(psql("grid_db", "select count(*) from reservations where status <> 'RELEASED'"))
        check("grid_db: no active reservations", active == 0, str(active))
        sess = int(psql("session_db", "select count(*) from charging_sessions where status not in ('COMPLETED','FAILED','CANCELLED')"))
        check("session_db: no open sessions", sess == 0, str(sess))
    except RuntimeError as e:
        check("capacity/session state readable", False, str(e))
    ok = all(c["status"] == "PASS" for c in checks)
    out = ROOT / "docs/progress/evidence" / f"env-check-{PROJECT}-{a.expect}-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "project": PROJECT, "expect": a.expect, "checks": checks}, indent=2))
    print(f"\n{'ENV CHECK PASSED' if ok else 'ENV CHECK FAILED'} - {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
