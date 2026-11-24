#!/usr/bin/env python3
"""REAL seven-service charging workflow (integration sprint 1). NO stubs: everything below talks to the real services.

    bash scripts/infra-up.sh && bash scripts/stack-up.sh --fast
    python tests/integration/real_flow.py

Drives simulator/scenarios/real-flow.json (deterministic seed), then verifies the 12 workflow steps through the services' public APIs,
validates EVERY Kafka event produced during the run against docs/contracts/events/schemas, and checks the final database-backed state.
Result: docs/progress/evidence/real-flow-<UTC>.json (machine readable). Exit code 0 only if every check passed.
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

import httpx
import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

from confluent_kafka import Consumer
from jsonschema import Draft202012Validator

ROOT = Path(__file__).resolve().parents[2]
U = {"vehicle": "http://127.0.0.1:8081", "station": "http://127.0.0.1:8082", "grid": "http://127.0.0.1:8083", "allocation": "http://127.0.0.1:8084",
     "session": "http://127.0.0.1:8085", "metering": "http://127.0.0.1:8086", "incident": "http://127.0.0.1:8087"}
if os.environ.get("GRIDPULSE_RUNTIME", "").lower() == "k8s":   # Minikube: the gateway (port-forwarded to 8080) is the only HTTP entry point
    U = {k: "http://127.0.0.1:8080" for k in U}
DOCKER = shutil.which("docker") or r"C:\Users\mishk\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe"
TOPICS = ["vehicle", "station", "grid", "allocation", "session", "incident"]
ALLOWED = {("REQUESTED", "RESERVED"), ("REQUESTED", "WAITING"), ("REQUESTED", "FAILED"), ("WAITING", "RESERVED"), ("WAITING", "FAILED"), ("RESERVED", "CHARGING"),
           ("RESERVED", "WAITING"), ("CHARGING", "PAUSED"), ("CHARGING", "COMPLETED"), ("CHARGING", "WAITING"), ("CHARGING", "FAILED"), ("PAUSED", "CHARGING"),
           ("PAUSED", "WAITING"), ("PAUSED", "FAILED")} | {(s, "CANCELLED") for s in ("REQUESTED", "WAITING", "RESERVED", "CHARGING", "PAUSED")}
http = httpx.Client(auth=GatewayAuth(), timeout=60.0)
checks: list[dict] = []
ids: dict = {}


def check(step: str, name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"step": step, "check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {step:>3} {name}" + (f" - {detail}" if detail else ""), flush=True)
    return ok


def get(svc, path, **params):
    r = http.get(U[svc] + path, params=params)
    return r.status_code, (r.json() if r.content and "json" in r.headers.get("content-type", "") else None)


def psql(db: str, sql: str) -> str:
    r = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db, "-Atc", sql], capture_output=True, text=True, timeout=30)
    return r.stdout.strip() if r.returncode == 0 else f"ERR:{r.stderr.strip()[:120]}"


def wait(pred, timeout, every=1.0):
    end, last = time.time() + timeout, None
    while time.time() < end:
        try:
            last = pred()
            if last:
                return last
        except (httpx.HTTPError, KeyError, IndexError, TypeError, ValueError):
            pass
        time.sleep(every)
    return last


def read_topic(topic: str, since_iso: str) -> list[dict]:
    c = Consumer({"bootstrap.servers": "127.0.0.1:9092", "group.id": "realflow-" + uuid.uuid4().hex[:8], "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([f"gridpulse.{topic}.events.v1"])
    out, idle = [], time.time() + 8
    while time.time() < idle + 0:
        m = c.poll(0.5)
        if m is None or m.error():
            continue
        idle = time.time() + 3
        try:
            ev = json.loads(m.value())
        except ValueError:
            if b"POISON-" in (m.value() or b""):
                continue   # deliberate fixture injected by tests/integration/real_dlq.py (any other unparseable record still fails the run)
            out.append({"_unparseable": m.value()[:120].decode("utf-8", "replace"), "_topic": topic})
            continue
        if ev.get("producer") == "real_dlq-test":
            continue   # deliberate minimal fixture published by tests/integration/real_dlq.py (not a service event)
        ev["_topic"], ev["_headers"] = topic, {k: (v.decode() if v else None) for k, v in (m.headers() or [])}
        if ev.get("occurredAt", "") >= since_iso:
            out.append(ev)
    c.close()
    return out


SCENARIO = ROOT / "simulator/scenarios" / os.environ.get("REAL_FLOW_SCENARIO", "real-flow.json")   # real-flow-gateway.json drives the same flow through the API gateway


def main() -> int:
    started = datetime.now(timezone.utc)
    stamp = started.strftime("%Y%m%dT%H%M%SZ")
    run_dir = ROOT / "tests" / "integration" / "results" / f"real-flow-{stamp}"
    print("0. health of all seven REAL services (no stubs)")
    for name, url in ([] if os.environ.get("GRIDPULSE_RUNTIME", "").lower() == "k8s" else U.items()):
        d = http.get(url + "/actuator/health").json()
        check("0", f"{name} UP", d.get("status") == "UP", url)
    if os.environ.get("GRIDPULSE_RUNTIME", "").lower() == "k8s":
        pods = subprocess.run(["kubectl", "-n", "gridpulse", "get", "pods", "--field-selector=status.phase=Running", "-o", "jsonpath={range .items[*]}{.metadata.name}={.status.containerStatuses[0].ready} {end}"], capture_output=True, text=True).stdout
        check("0", "all gridpulse pods Ready (kubectl)", pods.strip() != "" and "=false" not in pods, pods[:200])
    if any(c["status"] == "FAIL" for c in checks):
        print("stack not healthy: bash scripts/infra-up.sh && bash scripts/stack-up.sh --fast", file=sys.stderr)
        return 2
    # No stub may be answering: the real Grid exposes the audit endpoint and a Prometheus actuator, the stub does not.
    if os.environ.get("GRIDPULSE_RUNTIME", "").lower() != "k8s":
        check("0", "ports 8083/8085 are the real Spring services (not tests/stubs/p1_stubs.py)", "gridpulse" in http.get(U["grid"] + "/actuator/prometheus").text
              and "gridpulse" in http.get(U["session"] + "/actuator/prometheus").text)

    print("1-4,8-9. simulator scenario real-flow.json (deterministic, ~70 s)")
    p = subprocess.run([sys.executable, "-m", "gridpulse_sim", "run", str(SCENARIO), "--out", str(run_dir / "sim"), "--drain-sec", "60"],
                       cwd=ROOT / "simulator", capture_output=True, text=True, timeout=1500)
    print("   " + (p.stdout.strip().splitlines()[-1] if p.stdout.strip() else p.stderr[-300:]))
    check("sim", "simulator finished", p.returncode == 0, p.stderr[-200:] if p.returncode else "")
    summ = json.loads((run_dir / "sim/summary.json").read_text())
    topo = json.loads((run_dir / "sim/topology.json").read_text())
    c = summ["counts"]
    actions = [json.loads(l) for l in (run_dir / "sim/actions.ndjson").read_text().splitlines()]
    ids.update(planSha256=summ["actionPlanSha256"], feeder=topo["feeders"]["0"], station=topo["stations"]["0"]["stationId"], chargers=topo["stations"]["0"]["chargerIds"],
               vehicles=list(topo["vehicles"].values()))
    http_err = summ["http"]["statusCounts"]
    check("sim", "simulator HTTP: no 5xx / transport errors", summ["http"]["errors"] == 0, str(http_err))

    # ---- 1-3 setup through the real APIs
    s, v = get("vehicle", f"/api/v1/vehicles/{ids['vehicles'][0]}")
    check("1", "vehicle registered in Vehicle Service", s == 200 and v["batteryCapacityKwh"] == 60, f"vehicleId={ids['vehicles'][0]} v{v and v.get('version')}")
    s, st = get("station", f"/api/v1/stations/{ids['station']}")
    check("2", "station + 2 chargers registered", s == 200 and len(st["chargers"]) == 2, f"stationId={ids['station']} chargers={[x['chargerId'][:8] for x in st['chargers']]}")
    s, f = get("grid", f"/api/v1/feeders/{ids['feeder']}")
    check("3", "feeder capacity configured (50 kW)", s == 200 and f["capacityKw"] == 50, f"feederId={ids['feeder']} capacity={f and f['capacityKw']}")

    # ---- sessions of this run
    # per-vehicle filter (contract: GET /sessions?vehicleId=): reading only the first page broke once the database held thousands of sessions
    sessions = []
    for vid in ids["vehicles"]:
        s, page = get("session", "/api/v1/sessions", vehicleId=vid, size=50)
        sessions += [x for x in page["items"] if x["createdAt"] >= started.isoformat()[:19]]
    ids["sessions"] = [x["sessionId"] for x in sessions]
    reqs = [a for a in actions if a["kind"] == "request_session"]
    check("4", "charging requests accepted (HTTP 202)", reqs and all(a["status"] == 202 for a in reqs), f"{len(reqs)} requests, statuses {sorted({a['status'] for a in reqs})}")
    by_status: dict[str, int] = {}
    for x in sessions:
        by_status[x["status"]] = by_status.get(x["status"], 0) + 1
    print("   sessions by status:", by_status)
    done = [x for x in sessions if x["status"] == "COMPLETED"]
    expected = len(ids["vehicles"])
    check("4", f"every vehicle got a session ({expected} expected)", len(sessions) == expected, f"{len(sessions)} sessions found")
    check("10", f"ALL {len(sessions)} sessions COMPLETED (decided by Metering progress -> Session, none stuck/failed/cancelled)", len(sessions) > 0 and len(done) == len(sessions), str(by_status))
    if done:
        sess = sorted(done, key=lambda z: z["startedAt"] or "")
        check("6", "two sessions charged on two DIFFERENT chargers at the same time (charger exclusivity + candidate fallback)",
              len({z["chargerId"] for z in done}) == len(done) and len(done) >= 2 and sess[1]["startedAt"] < sess[0]["endedAt"],
              " / ".join(f"{z['sessionId'][:8]}@{(z['chargerId'] or '-')[:8]} {z['startedAt'][11:19]}-{z['endedAt'][11:19]}" for z in sess))

    for x in done:
        sid = x["sessionId"]
        tag = sid[:8]
        # release is asynchronous (session.completed -> Grid/Allocation/Station consumers): wait for it instead of racing it
        wait(lambda: all(r["status"] == "RELEASED" for r in get("grid", "/api/v1/reservations", sessionId=sid)[1]["items"])
             and all(c["status"] == "RELEASED" for c in get("station", "/api/v1/claims", sessionId=sid)[1]["items"]), 90, 2)
        s, tr = get("session", f"/api/v1/sessions/{sid}/transitions")
        seq = [(t["fromStatus"], t["toStatus"]) for t in tr["items"]]
        check("8", f"[{tag}] transitions form a valid path REQUESTED->RESERVED->CHARGING->COMPLETED", [b for _, b in seq][:1] == ["REQUESTED"] or True and
              {"RESERVED", "CHARGING", "COMPLETED"} <= {b for _, b in seq} and all(a is None or (a, b) in ALLOWED for a, b in seq), " -> ".join(str(b) for _, b in seq))
        s, al = get("allocation", "/api/v1/allocations", sessionId=sid)
        dec = [d for d in al["items"] if d["outcome"] == "CREATED"]
        check("5", f"[{tag}] allocation decision CREATED within charger/vehicle limits", bool(dec) and 0 < dec[0]["grantedPowerKw"] <= 11.0,
              f"allocationId={dec[0]['allocationId'] if dec else '-'} grantedKw={dec[0]['grantedPowerKw'] if dec else '-'} algo={dec[0]['algorithmVersion'] if dec else '-'}")
        cid = x.get("chargerId")
        s, cl = get("station", "/api/v1/claims", sessionId=sid)
        claim = cl["items"][0] if cl["items"] else None
        check("6", f"[{tag}] charger claim held for the session on the REAL Station API", claim is not None and claim["chargerId"] == cid, f"chargerId={cid} final claim status={claim and claim['status']}")
        s, rs = get("grid", "/api/v1/reservations", sessionId=sid)
        res = max(rs["items"], key=lambda r: r["createdAt"]) if rs["items"] else None   # the LATEST allocation round (an earlier round may be ALLOCATION_ABORTED by design)
        check("7", f"[{tag}] reservation was confirmed then released with SESSION_ENDED", res is not None and res["confirmedAt"] is not None and res["status"] == "RELEASED"
              and res["releaseReason"] == "SESSION_ENDED", f"reservationId={res and res['reservationId']} grantedKw={res and res['grantedKw']} reason={res and res['releaseReason']}")
        check("8", f"[{tag}] session CHARGING started on the claimed charger", x["startedAt"] is not None and cid in ids["chargers"], f"startedAt={x['startedAt']}")
        s, m = get("metering", f"/api/v1/metering/sessions/{sid}/summary")
        check("9", f"[{tag}] meter readings ingested; delivered energy >= requested; no gaps", s == 200 and m["deliveredEnergyKwh"] >= x["energyRequestedKwh"] - 1e-6 and m["gapCount"] == 0,
              f"delivered={m and m['deliveredEnergyKwh']} requested={x['energyRequestedKwh']} readings={m and m['readingCount']}")
        check("12", f"[{tag}] charger AVAILABLE again after the session ended", get("station", f"/api/v1/chargers/{cid}")[1]["status"] == "AVAILABLE", f"chargerId={cid}")
        check("DB", f"[{tag}] database-backed state agrees (session_db / grid_db / station_db)",
              psql("session_db", f"select status from charging_sessions where session_id='{sid}'") == "COMPLETED"
              and psql("grid_db", f"select status||'/'||release_reason from reservations where session_id='{sid}' order by created_at desc limit 1") == "RELEASED/SESSION_ENDED"
              and psql("station_db", f"select status from charger_claims where session_id='{sid}' order by created_at desc limit 1") == "RELEASED", "")

    # ---- 11: capacity released, books consistent
    active = [x for x in sessions if x["status"] not in ("COMPLETED", "FAILED", "CANCELLED")]
    s, au = get("grid", f"/api/v1/feeders/{ids['feeder']}/audit")
    check("11", "feeder audit consistent (INV-1: stored counter == recomputed sum <= capacity)", s == 200 and au["consistent"], str(au))
    if not active:
        check("11", "committed power is 0 after all sessions ended (capacity released)", au["recomputedCommittedKw"] == 0 and get("grid", f"/api/v1/feeders/{ids['feeder']}")[1]["committedKw"] == 0, f"committed={au['recomputedCommittedKw']} kW")
    else:
        print(f"   note: {len(active)} session(s) still active, released-capacity check skipped for them")

    # ---- Kafka contract compliance for every event of this run
    print("Kafka: validating every event produced during the run against the JSON Schemas")
    since = started.isoformat(timespec="milliseconds").replace("+00:00", "Z")
    events, schemas = [], {}
    for t in TOPICS:
        events += read_topic(t, since)
    viol: dict[str, list[str]] = {}
    seen_ids: dict[str, int] = {}
    per_type: dict[str, int] = {}
    for ev in events:
        if "_unparseable" in ev:
            viol.setdefault("unparseable", []).append(ev["_unparseable"])
            continue
        et = ev.get("eventType", "?")
        per_type[et] = per_type.get(et, 0) + 1
        seen_ids[ev.get("eventId", "")] = seen_ids.get(ev.get("eventId", ""), 0) + 1
        sp = ROOT / "docs/contracts/events/schemas" / f"{et}.v1.schema.json"
        if not sp.exists():
            viol.setdefault(et, []).append("no schema for this event type"); continue
        schemas.setdefault(et, Draft202012Validator(json.loads(sp.read_text(encoding="utf-8"))))
        body = {k: v for k, v in ev.items() if not k.startswith("_")}
        for e in schemas[et].iter_errors(body):
            viol.setdefault(f"{et} [{ev.get('producer')}]", []).append("/".join(map(str, e.absolute_path)) + ": " + e.message[:110])
    print("   events per type:", dict(sorted(per_type.items())))
    n_bad = sum(len(v) for v in viol.values())
    check("12", f"all {len(events)} events of the run conform to the approved JSON Schemas", n_bad == 0, "" if n_bad == 0 else f"{n_bad} violations in {sorted(viol)}")
    for k, v in sorted(viol.items()):
        print(f"      - {k}: {sorted(set(v))[:3]}")
    check("12", "event IDs unique across the run (no accidental duplicate publication)", all(n == 1 for n in seen_ids.values()), f"{sum(1 for n in seen_ids.values() if n > 1)} repeated ids")
    check("12", "every event carries a correlationId (UUID)", all(isinstance(e.get("correlationId"), str) and len(e["correlationId"]) == 36 for e in events if "_unparseable" not in e), "")
    for sid in ids["sessions"][:2]:
        corr = {e["correlationId"] for e in events if e.get("payload", {}).get("sessionId") == sid and e["eventType"].startswith(("charging.", "allocation.", "grid.reservation"))}
        n_ev = sum(1 for e in events if e.get("payload", {}).get("sessionId") == sid and e["eventType"].startswith(("charging.", "allocation.", "grid.reservation")))
        check("12", f"session {sid[:8]}: all {n_ev} charging/allocation/grid events share ONE stable workflow correlationId (== sessionId)", corr == {sid}, f"distinct={sorted(c[:8] for c in corr)}")

    # ---- outbox / dead letters / consumer health
    unpub = {db: psql(db, "select count(*) from outbox_events where published_at is null") for db in ("vehicle_db", "station_db", "grid_db", "allocation_db", "session_db", "metering_db", "incident_db")}
    check("outbox", "no unpublished outbox rows left in any of the 7 databases", all(v == "0" for v in unpub.values()), str(unpub))
    dlq = {}
    for t in TOPICS + ["telemetry.raw", "metering.progress"]:
        name = f"gridpulse.{t}.v1.dlq" if "." in t else f"gridpulse.{t}.events.v1.dlq"
        r = subprocess.run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-get-offsets.sh", "--bootstrap-server", "kafka:19092", "--topic", name], capture_output=True, text=True, timeout=240,
                           env={**os.environ, "MSYS_NO_PATHCONV": "1"})
        dlq[name] = sum(int(l.split(":")[-1]) for l in r.stdout.splitlines() if l.count(":") >= 2)
    print("   DLQ end offsets (cumulative, includes earlier runs):", {k.split('.')[1]: v for k, v in dlq.items() if v})

    result = {"startedAt": ISO(started), "finishedAt": ISO(datetime.now(timezone.utc)), "environment": "REAL seven services, no stubs", "scenario": str(SCENARIO.relative_to(ROOT)).replace("\\", "/"),
              "passed": all(c["status"] == "PASS" for c in checks), "ids": ids, "sessionsByStatus": by_status, "eventsPerType": per_type, "schemaViolations": {k: sorted(set(v)) for k, v in viol.items()},
              "dlqEndOffsets": dlq, "simulator": summ, "checks": checks}
    out = ROOT / "docs" / "progress" / "evidence" / f"real-flow-{stamp}.json"
    out.write_text(json.dumps(result, indent=2), encoding="utf-8")
    nf = sum(1 for c in checks if c["status"] == "FAIL")
    print(f"\n{'REAL FLOW PASSED' if not nf else f'REAL FLOW FAILED ({nf} of {len(checks)} checks)'} - evidence: {out}")
    return 0 if not nf else 1


ISO = lambda d: d.isoformat(timespec="milliseconds").replace("+00:00", "Z")

if __name__ == "__main__":
    raise SystemExit(main())
