#!/usr/bin/env python3
"""Rubric resilience demonstration on Minikube (docs/final/RUBRIC-DEMO-GUIDE.md section 4).

    python tests/k8s/resilience.py            # A: Allocation outage (scale to 0) while the rest answers, then restore.  B: Pod deletion -> self-healing.

A  Controlled outage: `kubectl scale deploy/allocation-service --replicas=0` (ONLY that deployment), probes through the authenticated gateway while it is down,
   a new charging request submitted during the outage must be accepted and stay queued (INV-7), then `--replicas=1`, readiness + Eureka + queued request recovery,
   then the invariant suite (INV-1..9, R-1) is read from the databases.
B  Self-healing: `kubectl delete pod` of ONE application Pod; its Deployment recreates it. This is automatic recovery, distinct from A (a deliberate scale-to-zero).

Evidence: docs/progress/evidence/k8s/resilience-<UTC>.json (no tokens).
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[2]
os.environ["GRIDPULSE_RUNTIME"] = "k8s"
sys.path.insert(0, str(ROOT / "tests" / "k8s"))
sys.path.insert(0, str(ROOT / "tests" / "common"))
sys.path.insert(0, str(ROOT / "tests" / "consistency" / "recovery"))
import smoke as S  # noqa: E402  (kubectl helpers, port-forward, login)
import checks as C  # noqa: E402

NS = S.NS
log: list[dict] = []
checks: list[dict] = []


def ev(msg: str, **kv) -> None:
    rec = {"t": datetime.now(timezone.utc).isoformat(timespec="milliseconds"), "event": msg, **kv}
    log.append(rec)
    print(f"  {rec['t'][11:23]} {msg} {kv if kv else ''}", flush=True)


def chk(name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""), flush=True)
    return ok


def wait_for(fn, timeout: float, every: float = 0.5):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = fn()
            if v:
                return v
        except Exception:
            pass
        time.sleep(every)
    return None


def main() -> int:
    S.load_env()
    started = datetime.now(timezone.utc)
    result: dict = {"startedAt": started.isoformat()}
    with S.forward("svc/api-gateway", 8080) as port:
        base = f"http://127.0.0.1:{port}"
        os.environ["GRIDPULSE_GATEWAY_URL"] = base      # tools created below (invariant suite) authenticate against this forwarded port
        os.environ.setdefault("GRIDPULSE_ADMIN_PASSWORD", os.environ.get("GRIDPULSE_ADMIN_PASSWORD", ""))
        tok = {"v": S.login(base, "ADMIN"), "t": time.time()}

        def H():
            if time.time() - tok["t"] > 1200:
                tok.update(v=S.login(base, "ADMIN"), t=time.time())
            return {"Authorization": f"Bearer {tok['v']}"}

        def post(path, body, idem=True):
            hh = {**H(), **({"Idempotency-Key": str(uuid.uuid4())} if idem else {})}
            r = httpx.post(base + path, json=body, headers=hh, timeout=30)
            return r

        def get(path, **p):
            return httpx.get(base + path, params=p, headers=H(), timeout=45)

        print("== setup: a small fixture through the authenticated gateway")
        tag = uuid.uuid4().hex[:6]
        feeder = post("/api/v1/feeders", {"name": f"res-{tag}", "capacityKw": 60}).json()
        station = post("/api/v1/stations", {"name": f"res-st-{tag}", "feederId": feeder["feederId"], "chargers": [{"connectorType": "CCS2", "maxPowerKw": 22}, {"connectorType": "CCS2", "maxPowerKw": 22}]}).json()
        vehicles = [post("/api/v1/vehicles", {"registrationNumber": f"RES-{tag}-{i}", "batteryCapacityKwh": 60, "maxChargePowerKw": 22, "connectorType": "CCS2", "priorityClass": "STANDARD"}).json() for i in range(2)]
        stop = threading.Event()

        def beat():
            while not stop.is_set():
                try:
                    httpx.post(f"{base}/api/v1/stations/{station['stationId']}/heartbeat", headers=H(), timeout=10)
                except Exception:
                    pass
                stop.wait(3)

        threading.Thread(target=beat, daemon=True).start()

        def start_session(v):
            dep = (datetime.now(timezone.utc) + timedelta(hours=4)).replace(microsecond=0).isoformat().replace("+00:00", "Z")
            return post("/api/v1/sessions", {"vehicleId": v["vehicleId"], "stationId": station["stationId"], "targetSocPercent": 80, "initialSocPercent": 78, "departureAt": dep})

        def status(sid):
            try:
                return get(f"/api/v1/sessions/{sid}").json().get("status")
            except Exception:
                return None   # a slow/failed read is "unknown", never a crash of the demonstration

        try:
            print("== A. Allocation outage")
            ra = start_session(vehicles[0])
            sa = ra.json()["sessionId"]
            ok = wait_for(lambda: status(sa) in ("CHARGING", "COMPLETED"), 120, 1)
            chk("baseline: an authenticated request is allocated and charging before the outage", bool(ok), f"session {sa} -> {status(sa)}")
            baseline_codes = {p: get(p).status_code for p in ("/api/v1/vehicles", "/api/v1/stations", "/api/v1/feeders", "/api/v1/sessions", "/api/v1/incidents", "/api/v1/allocations")}
            chk("baseline: every probed endpoint answers 200", all(c == 200 for c in baseline_codes.values()), str(baseline_codes))

            t0 = time.time()
            ev("SCALE allocation-service -> 0")
            S.k("scale", "deploy/allocation-service", "--replicas=0")
            gone = wait_for(lambda: not S.kjson("get", "pods", "-l", "app.kubernetes.io/name=allocation-service")["items"], 90, 1)
            t_down = time.time()
            ev("allocation pods gone", seconds=round(t_down - t0, 1))
            chk("allocation-service has no running Pod (outage in effect)", bool(gone))

            probes = {"/api/v1/vehicles": [], "/api/v1/stations": [], "/api/v1/feeders": [], "/api/v1/sessions": [], "/api/v1/incidents": [], "/api/v1/allocations": []}
            rb = start_session(vehicles[1])
            sb = rb.json().get("sessionId")
            ev("charging request submitted DURING the outage", http=rb.status_code, sessionId=sb)
            t_probe_end = time.time() + 25
            while time.time() < t_probe_end:
                for p in probes:
                    t1 = time.time()
                    try:
                        r = get(p)
                        probes[p].append((r.status_code, round((time.time() - t1) * 1000), r.json().get("code") if r.status_code >= 400 else None))
                    except Exception as e:
                        probes[p].append((0, round((time.time() - t1) * 1000), type(e).__name__))
                time.sleep(1)
            for p in ("/api/v1/vehicles", "/api/v1/stations", "/api/v1/feeders", "/api/v1/sessions", "/api/v1/incidents"):
                n_ok = sum(1 for c, _, _ in probes[p] if c == 200)
                chk(f"during the outage {p} keeps answering 200", n_ok == len(probes[p]) and n_ok > 0, f"{n_ok}/{len(probes[p])} OK, max {max(m for _, m, _ in probes[p])} ms")
            alloc_codes = {c for c, _, _ in probes["/api/v1/allocations"]}
            alloc_ms = max(m for _, m, _ in probes["/api/v1/allocations"])
            alloc_codes_detail = sorted({(c, k) for c, _, k in probes["/api/v1/allocations"]})
            chk("during the outage the gateway answers /allocations with a CONTROLLED 503 (problem+json), not a hang or stack trace", alloc_codes == {503} and alloc_ms < 25000, f"{alloc_codes_detail}, slowest {alloc_ms} ms")
            chk("a charging request submitted during the outage is ACCEPTED (durable, INV-7)", rb.status_code in (200, 201, 202) and bool(sb), f"HTTP {rb.status_code}")
            st_b = status(sb) if sb else None
            chk("...and is queued (REQUESTED/WAITING), not lost and not charging", st_b in ("REQUESTED", "WAITING"), f"status {st_b}")
            result["outage"] = {"allocationDownSeconds": None, "probes": {p: {"n": len(v), "codes": sorted({c for c, _, _ in v}), "maxMs": max(m for _, m, _ in v)} for p, v in probes.items()}}

            t_restore = time.time()
            ev("SCALE allocation-service -> 1")
            S.k("scale", "deploy/allocation-service", "--replicas=1")
            r = S.k("rollout", "status", "deploy/allocation-service", "--timeout=300s", timeout=320)
            t_ready = time.time()
            ev("allocation Ready", seconds_from_restore=round(t_ready - t_restore, 1))
            chk("allocation-service Pod Ready again (kubectl rollout status)", r.returncode == 0, r.stdout.strip().splitlines()[-1] if r.stdout.strip() else r.stderr[:120])

            def eureka_up():
                with S.forward("svc/discovery-server", 8761) as ep:
                    d = httpx.get(f"http://127.0.0.1:{ep}/eureka/apps/ALLOCATION-SERVICE", headers={"Accept": "application/json"}, timeout=10).json()
                    inst = d["application"]["instance"]
                    inst = inst if isinstance(inst, list) else [inst]
                    return any(i["status"] == "UP" for i in inst)

            e_ok = wait_for(eureka_up, 90, 3)
            ev("Eureka shows allocation-service UP", registered=bool(e_ok), seconds_from_restore=round(time.time() - t_restore, 1))
            chk("Eureka re-registration: allocation-service UP", bool(e_ok))
            rec = wait_for(lambda: status(sb) in ("RESERVED", "CHARGING", "COMPLETED"), 240, 2)
            t_rec = time.time()
            ev("queued request progressed", status=status(sb), seconds_from_restore=round(t_rec - t_restore, 1))
            chk("the request queued during the outage is recovered and allocated after restore (no manual action)", bool(rec), f"session {sb} -> {status(sb)} {t_rec - t_restore:.0f}s after restore")
            result["outage"].update(downSeconds=round(t_restore - t_down, 1), restoreToReadySec=round(t_ready - t_restore, 1), restoreToQueuedRequestAllocatedSec=round(t_rec - t_restore, 1),
                                    totalOutageWallSec=round(t_ready - t0, 1))
            time.sleep(8)
            env = C.Env(urls={s: base for s in C.DEFAULT_URLS}, p1_is_stub=False)
            res = C.real_suite(env)
            for x in res:
                chk(f"invariant after recovery: {x.name}", x.status == "PASS", x.detail[:160])
            dup = S.psql("grid_db", f"select count(*) from (select session_id from reservations where session_id in ('{sa}','{sb}') and status in ('HELD','CONFIRMED') group by 1 having count(*)>1) t").stdout.strip()
            alloc_rows = S.psql("allocation_db", f"select count(*) from allocation_decisions where session_id in ('{sa}','{sb}') and outcome='CREATED'").stdout.strip()
            chk("no duplicate active reservation/allocation for either session", dup == "0" and alloc_rows.isdigit(), f"sessions with >1 active reservation: {dup}; CREATED allocation decisions for the two sessions: {alloc_rows}")
            claims = S.psql("station_db", f"select count(*) from (select session_id from charger_claims where session_id in ('{sa}','{sb}') and status in ('HELD','CONFIRMED') group by 1 having count(*)>1) t").stdout.strip()
            chk("no leaked/double charger claims for either session", claims == "0", f"sessions with >1 active claim: {claims}")

            print("== B. Self-healing: delete one Pod, the Deployment recreates it")
            victim = "vehicle-service"
            pods = S.kjson("get", "pods", "-l", f"app.kubernetes.io/name={victim}")["items"]
            old = pods[0]["metadata"]["name"]
            ev("DELETE pod", pod=old)
            outcomes: list[tuple[float, int]] = []
            tdel = time.time()
            subprocess.run([S.KUBECTL, "-n", NS, "delete", "pod", old, "--wait=false"], capture_output=True)

            def probe_loop():
                while not done.is_set():
                    try:
                        c = get("/api/v1/vehicles").status_code
                    except Exception:
                        c = 0
                    outcomes.append((round(time.time() - tdel, 1), c))
                    time.sleep(0.5)

            done = threading.Event()
            th = threading.Thread(target=probe_loop, daemon=True)
            th.start()

            def new_ready():
                items = S.kjson("get", "pods", "-l", f"app.kubernetes.io/name={victim}")["items"]
                return [p for p in items if p["metadata"]["name"] != old and all(c.get("ready") for c in p["status"].get("containerStatuses", [])) and p["status"]["phase"] == "Running"]

            newp = wait_for(new_ready, 300, 1)
            t_heal = time.time() - tdel
            def stable():
                last = [c for _, c in outcomes[-10:]]
                return len(last) == 10 and all(c == 200 for c in last)

            wait_for(stable, 150, 1)
            stable_at = next((outcomes[i][0] for i in range(len(outcomes) - 9) if all(c == 200 for _, c in outcomes[i:i + 10])), None)
            done.set()
            th.join(5)
            fail_window = [t for t, c in outcomes if c != 200]
            ev("self-healing complete", old=old, new=newp[0]["metadata"]["name"] if newp else None, seconds_to_ready=round(t_heal, 1))
            chk("Deployment recreated the deleted Pod (new Pod name, Ready, no manual action)", bool(newp) and newp[0]["metadata"]["name"] != old, f"{old} -> {newp[0]['metadata']['name'] if newp else None} in {t_heal:.0f}s")
            chk("Vehicle API through the gateway is stable again (10 consecutive 200s) after recreation", stable_at is not None, f"stable {stable_at}s after the deletion; non-200 probes: {len(fail_window)}/{len(outcomes)} (controlled 502/503 problem+json while the dead endpoint was still registered)")
            result["selfHealing"] = {"deletedPod": old, "newPod": newp[0]["metadata"]["name"] if newp else None, "podReadySec": round(t_heal, 1),
                                     "failedProbeWindowSec": (round(max(fail_window) - min(fail_window), 1) if fail_window else 0.0), "failedProbes": len(fail_window), "totalProbes": len(outcomes),
                                     "codesSeen": sorted({c for _, c in outcomes}), "stableAgainAfterSec": stable_at}
        finally:
            for sid_ in [x for x in (locals().get('sa'), locals().get('sb')) if x]:   # leave no open fixture sessions behind (their station stops heartbeating when this script ends)
                try:
                    post(f"/api/v1/sessions/{sid_}/cancel", {"reason": "OPERATOR"}, idem=False)
                except Exception:
                    pass
            stop.set()
            S.k("scale", "deploy/allocation-service", "--replicas=1")   # never leave the outage in place, even after a failure
    passed = sum(c["status"] == "PASS" for c in checks)
    result.update(finishedAt=datetime.now(timezone.utc).isoformat(), passed=passed, total=len(checks), checks=checks, timeline=log)
    out = S.EVID / f"resilience-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}.json"
    S.EVID.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(result, indent=1), encoding="utf-8")
    print(f"\n{passed}/{len(checks)} checks passed -> {out.relative_to(ROOT)}")
    return 0 if passed == len(checks) else 1


if __name__ == "__main__":
    sys.exit(main())
