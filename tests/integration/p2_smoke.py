#!/usr/bin/env python3
"""Standalone smoke test of Person 2's components against Person 1 STUBS (no unfinished Person 1 code needed).

Prerequisites (see docs/development/person2-handoff.md):
    bash scripts/infra-up.sh                 # PostgreSQL, Redis, Kafka
    bash scripts/p2-up.sh --build --fast     # Vehicle, Station, Metering, Incident services + P1 stubs
    python tests/integration/p2_smoke.py

What it verifies (each line is a recorded check; exit code 0 only if all pass):
  1 services healthy  2 simulator registers stations/vehicles  3 demand generated  4 charging via stubs against the REAL Station API
  5 telemetry ingested by Metering  6 completion driven by Metering progress  7 duplicate readings do not change energy  8 station failure
  -> incident opened once  9 station restored -> incident resolved with recovery time  10 reconciliation clean, metrics present, no DLQ.
Results (machine readable): tests/integration/results/p2-smoke-<UTC>.json
"""
from __future__ import annotations

import json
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

from confluent_kafka import Consumer
from jsonschema import Draft202012Validator

ROOT = Path(__file__).resolve().parents[2]
URLS = {"vehicle": "http://127.0.0.1:8081", "station": "http://127.0.0.1:8082", "grid": "http://127.0.0.1:8083", "session": "http://127.0.0.1:8085",
        "metering": "http://127.0.0.1:8086", "incident": "http://127.0.0.1:8087"}
KAFKA = "127.0.0.1:9092"
http = httpx.Client(auth=GatewayAuth(), timeout=10.0)
checks: list[dict] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"check": name, "passed": bool(ok), "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f"  - {detail}" if detail else ""), flush=True)
    return bool(ok)


def get(svc: str, path: str, **params):
    r = http.get(URLS[svc] + path, params=params)
    return r.json() if r.content else None


def get_pages(svc: str, path: str, **params) -> list[dict]:
    """Read every page; a long-lived local database may contain more than one page."""
    items, page = [], 0
    while True:
        r = http.get(URLS[svc] + path, params={**params, "page": page, "size": 200})
        r.raise_for_status()
        body = r.json()
        items.extend(body["items"])
        page += 1
        if page >= body.get("totalPages", 0):
            return items


def wait_for(pred, timeout: float, every: float = 1.0):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        try:
            last = pred()
            if last:
                return last
        except (httpx.HTTPError, KeyError, IndexError, ValueError):
            pass
        time.sleep(every)
    return last


def kafka_events(topic: str, until_ts: float, group: str) -> list[dict]:
    """Reads a topic from the beginning with a throwaway group (non-destructive)."""
    c = Consumer({"bootstrap.servers": KAFKA, "group.id": group, "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([topic])
    out, idle_until = [], time.time() + 8
    while time.time() < min(until_ts, idle_until + 30):
        m = c.poll(0.5)
        if m is None:
            if time.time() > idle_until:
                break
            continue
        if m.error():
            continue
        idle_until = time.time() + 3
        out.append(json.loads(m.value()))
    c.close()
    return out


def schema_ok(ev: dict) -> bool:
    s = json.loads((ROOT / "docs/contracts/events/schemas" / f"{ev['eventType']}.v1.schema.json").read_text(encoding="utf-8"))
    return not list(Draft202012Validator(s).iter_errors(ev))


def main() -> int:
    started = datetime.now(timezone.utc)
    out_dir = ROOT / "tests" / "integration" / "results"
    out_dir.mkdir(parents=True, exist_ok=True)
    run_dir = out_dir / f"p2-smoke-{started.strftime('%Y%m%dT%H%M%SZ')}"

    print("1. service health")
    for name, url in URLS.items():
        if name in ("grid", "session"):
            ok = http.get(url + "/api/v1/feeders" if name == "grid" else url + "/api/v1/sessions").status_code == 200
        else:
            ok = http.get(url + "/actuator/health").json().get("status") == "UP"
        check(f"{name} reachable" + (" (STUB)" if name in ("grid", "session") else ""), ok)
    if not all(c["passed"] for c in checks):
        print("prerequisites not running: bash scripts/infra-up.sh && bash scripts/p2-up.sh --build --fast", file=sys.stderr)
        return 2

    print("2-6. running the simulator scenario (domain mode, ~70 s)")
    proc = subprocess.run([sys.executable, "-m", "gridpulse_sim", "run", str(ROOT / "simulator/scenarios/smoke.json"), "--out", str(run_dir / "sim"), "--drain-sec", "40"],
                          cwd=ROOT / "simulator", capture_output=True, text=True, timeout=400)
    print("   " + (proc.stdout.strip().splitlines()[-1] if proc.stdout.strip() else proc.stderr[-300:]))
    check("simulator finished (exit 0)", proc.returncode == 0, proc.stderr[-200:] if proc.returncode else "")
    summary = json.loads((run_dir / "sim" / "summary.json").read_text()) if (run_dir / "sim" / "summary.json").exists() else {"counts": {}, "http": {}}
    c = summary["counts"]
    check("2 simulator registered 1 feeder, 4 stations, 6 vehicles through the public APIs", (c.get("feedersCreated"), c.get("stationsRegistered"), c.get("vehiclesRegistered")) == (1, 4, 6), str(c))
    check("3 demand generated (sessions requested)", c.get("sessionsRequested", 0) >= 4, f"{c.get('sessionsRequested')} sessions")
    check("5 telemetry published without send errors", c.get("telemetryReadingsSent", 0) > 100 and c.get("telemetrySendErrors", 1) == 0, f"{c.get('telemetryReadingsSent')} readings")
    check("simulator HTTP error rate is zero", summary["http"].get("errors", 1) == 0, str(summary["http"].get("statusCounts")))

    sessions = [s for s in get_pages("session", "/api/v1/sessions") if s["createdAt"] >= started.isoformat()[:19]]
    by_status: dict[str, int] = {}
    for s in sessions:
        by_status[s["status"]] = by_status.get(s["status"], 0) + 1
    print("   sessions by status:", by_status)
    check("4 sessions started charging on chargers claimed through the REAL Station API", sum(1 for s in sessions if s.get("chargerId")) >= 3, str(by_status))
    started_sessions = [s for s in sessions if s.get("chargerId")]
    claims = {s["sessionId"]: get_pages("station", "/api/v1/claims", sessionId=s["sessionId"]) for s in started_sessions}
    matched = sum(any(c["chargerId"] == s["chargerId"] for c in claims[s["sessionId"]]) for s in started_sessions)
    check("4 Station Service has matching claims for the started sessions", bool(started_sessions) and matched == len(started_sessions),
          f"{matched}/{len(started_sessions)} sessions have matching claims")

    completed = [s for s in sessions if s["status"] == "COMPLETED"]
    check("6 sessions completed (completion decided by Metering progress, not by the simulator)", len(completed) >= 2, f"{len(completed)} completed")
    for s in completed[:3]:
        m = get("metering", f"/api/v1/metering/sessions/{s['sessionId']}/summary")
        check(f"5 metering summary of session {s['sessionId'][:8]}: energy >= requested, no gaps", m["deliveredEnergyKwh"] >= s["energyRequestedKwh"] - 1e-6 and m["gapCount"] == 0,
              f"delivered {m['deliveredEnergyKwh']} / requested {s['energyRequestedKwh']} kWh, {m['readingCount']} readings")

    print("7. duplicate telemetry must not change accounting")
    if completed:
        sid = completed[0]["sessionId"]
        before = get("metering", f"/api/v1/metering/sessions/{sid}/summary")
        sys.path.insert(0, str(ROOT / "simulator"))
        from gridpulse_sim.telemetry import TelemetryProducer, build_reading
        prod = TelemetryProducer(KAFKA)
        for r in get("metering", "/api/v1/metering/readings", sessionId=sid, size=20)["items"]:
            for _ in range(3):
                prod.send(build_reading(sid, r["chargerId"], r["seq"], r["measuredAt"], r["powerKw"], r["cumulativeEnergyKwh"], r["socPercent"]))
        prod.flush()
        time.sleep(6)
        after = get("metering", f"/api/v1/metering/sessions/{sid}/summary")
        check("7 60 duplicate readings re-published: count and delivered energy unchanged", (before["readingCount"], before["deliveredEnergyKwh"]) == (after["readingCount"], after["deliveredEnergyKwh"]),
              f"{before['readingCount']} -> {after['readingCount']} readings, {before['deliveredEnergyKwh']} -> {after['deliveredEnergyKwh']} kWh")

    print("8-9. station failure and recovery")
    # The scenario takes down station:0 (hardware outage). After the simulator exits ALL stations stop heartbeating and time out, which is
    # correct behaviour but not part of this scenario - so everything below is scoped to the outage station and to the run window.
    topo = json.loads((run_dir / "sim" / "topology.json").read_text()) if (run_dir / "sim" / "topology.json").exists() else {"stations": {"0": {"stationId": ""}}}
    victim = topo["stations"]["0"]["stationId"]
    run_end = summary.get("wallFinishedAt", datetime.now(timezone.utc).isoformat())
    outage = [i for i in get_pages("incident", "/api/v1/incidents", type="STATION_OUTAGE", subjectId=victim) if i["openedAt"] <= run_end]
    check("8 exactly one STATION_OUTAGE incident was opened for the failed station during the run (dedup)", len(outage) == 1, f"{len(outage)} incident(s) for station {victim[:8]}")
    if outage:
        i = outage[0]
        check("9 incident RESOLVED automatically after the station came back", i["status"] == "RESOLVED" and i["resolution"] == "AUTO_RECOVERED", f"{i['status']} / {i.get('resolution')}")
        check("9 recovery time measured (> heartbeat timeout of 6 s)", (i.get("timeToRecoverSec") or 0) > 6, f"{i.get('timeToRecoverSec')} s")
        evs = [e for e in kafka_events("gridpulse.incident.events.v1", time.time() + 60, "smoke-" + uuid.uuid4().hex[:6])
               if e["payload"].get("subjectId") == victim and e["occurredAt"] <= run_end]
        types = sorted(e["eventType"] for e in evs)
        check("8-9 incident.created and incident.resolved published, schema-valid, once each", types == ["incident.created", "incident.resolved"] and all(schema_ok(e) for e in evs), str(types))
        on_victim = [s for s in sessions if s.get("stationId") == victim]
        stuck = [s["status"] for s in on_victim if s["status"] in ("REQUESTED", "WAITING", "RESERVED")]
        check("8 no session on the failed station is stuck in a pre-charging state after recovery", not stuck, f"{[s['status'] for s in on_victim]}")
        sess_evs = [e for e in kafka_events("gridpulse.session.events.v1", time.time() + 60, "smoke-s-" + uuid.uuid4().hex[:6])
                    if e["payload"].get("sessionId") in {s["sessionId"] for s in on_victim} and e["occurredAt"] <= run_end]
        paused = [e for e in sess_evs if e["eventType"] == "charging.paused"]
        resumed = [e for e in sess_evs if e["eventType"] == "charging.resumed"]
        print(f"   informational: {len(on_victim)} session(s) on the failed station, {len(paused)} paused / {len(resumed)} resumed events (STUB reacting to station.offline/online)")
        check("8-9 every pause caused by the outage was followed by a resume", len(resumed) >= len(paused), f"{len(paused)} paused, {len(resumed)} resumed")

    print("10. consistency, hygiene, observability")
    open_bad = [i for i in get_pages("incident", "/api/v1/incidents") if i["status"] != "RESOLVED" and i["type"] in ("TELEMETRY_SILENT", "CONSUMER_DLQ", "RESERVATION_ORPHAN")]
    check("10 no TELEMETRY_SILENT / CONSUMER_DLQ / RESERVATION_ORPHAN incident is open", not open_bad, str([(i["type"], i["subjectId"]) for i in open_bad]))
    for n in (1, 2):
        run = http.post(URLS["incident"] + "/api/v1/reconciliation/runs", json={"dryRun": False}).json()
        done = wait_for(lambda: (lambda r: r if r["status"] != "RUNNING" else None)(get("incident", f"/api/v1/reconciliation/runs/{run['runId']}")), 60)
        bad = [f for f in (done or {}).get("findings", []) if f["outcome"] in ("REPAIRED", "FAILED", "ESCALATED")]
        check(f"10 reconciliation run {n} completed with no repairs/failures", bool(done) and done["status"] == "COMPLETED" and not bad, str(bad))
    for name, port, needle in (("vehicle", 8081, "gridpulse_vehicles_registered_total"), ("station", 8082, "gridpulse_chargers"), ("metering", 8086, "gridpulse_meter_readings_ingested_total"),
                               ("incident", 8087, "gridpulse_incidents_total")):
        txt = http.get(f"http://127.0.0.1:{port}/actuator/prometheus").text
        check(f"10 {name} exposes {needle}", needle in txt)
    metering = http.get("http://127.0.0.1:8086/actuator/prometheus").text
    dup = [float(l.split()[-1]) for l in metering.splitlines() if l.startswith("gridpulse_meter_readings_duplicate_total")]
    check("7 metering counted the duplicate readings it discarded", bool(dup) and dup[0] >= 1 if completed else True, str(dup))

    result = {"startedAt": started.isoformat(), "finishedAt": datetime.now(timezone.utc).isoformat(), "passed": all(c["passed"] for c in checks),
              "environment": "standalone: Person 2 services + Person 1 STUBS (tests/stubs/p1_stubs.py)", "simulator": summary, "sessionsByStatus": by_status, "checks": checks}
    (out_dir / f"p2-smoke-{started.strftime('%Y%m%dT%H%M%SZ')}.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    n_fail = sum(1 for c in checks if not c["passed"])
    print(f"\n{'SMOKE TEST PASSED' if not n_fail else f'SMOKE TEST FAILED ({n_fail} of {len(checks)} checks)'} - {len(checks)} checks; result file in {out_dir}")
    return 0 if not n_fail else 1


if __name__ == "__main__":
    raise SystemExit(main())
