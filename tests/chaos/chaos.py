#!/usr/bin/env python3
"""GridPulse chaos experiments (docs/experiments/chaos-testing.md, recovery-consistency.md). Owner: Person 2.

SAFETY MODEL - read before running
  * Only targets in the TARGETS registry can be touched; nothing is matched by wildcard.
  * A process target is hit only if BOTH (a) its command line matches the expected artefact (e.g. services/station-service/target/station-service-*.jar)
    AND (b) it is the process LISTENING on the target's port. Unrelated java/python/postgres processes are never candidates.
  * Container targets are named explicitly (gridpulse-kafka-1) and only paused/unpaused (reversible), never removed.
  * Every destructive scenario needs --confirm-destructive; container faults additionally need --allow-infra. Without them the plan is printed and nothing happens.
  * --dry-run prints the exact plan. Every run records timestamps, restores what it broke, validates recovery and writes machine-readable JSON
    (tests/chaos/results/<UTC>-<scenario>.json, git-ignored; copy summaries you want to keep to docs/progress/evidence/).
  * Intended for the ISOLATED local development stack (scripts/infra-up.sh + scripts/p2-up.sh --fast). Never point it at a shared environment.

Usage
    python tests/chaos/chaos.py list
    python tests/chaos/chaos.py run station-kill --duration-sec 20 --confirm-destructive [--dry-run]
    python tests/chaos/chaos.py run kafka-pause --confirm-destructive --allow-infra
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import argparse
import ast
import json
import os
import random
import re
import shutil
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests" / "consistency" / "recovery"))
import checks as C  # noqa: E402

RESULTS = ROOT / "tests" / "chaos" / "results"
NOW = lambda: datetime.now(timezone.utc)
ISO = lambda d: d.isoformat(timespec="milliseconds").replace("+00:00", "Z")


# ----------------------------------------------------------------------------- targets
@dataclass(frozen=True)
class Target:
    name: str
    kind: str                    # "process" | "container"
    port: int | None = None
    artefact: str | None = None  # regex that the command line must match
    container: str | None = None
    external: bool = False       # not owned by Person 2 (Allocation): harness only, restore command must be supplied
    infra: bool = False


def _svc(name: str, port: int, jar: str) -> Target:
    return Target(name, "process", port, rf"services[\\/]{jar}[\\/]target[\\/]{jar}-[0-9.]+(-SNAPSHOT)?\.jar")


TARGETS = {t.name: t for t in [
    _svc("vehicle", 8081, "vehicle-service"), _svc("station", 8082, "station-service"), _svc("metering", 8086, "metering-service"),
    _svc("incident", 8087, "incident-recovery-service"),
    _svc("grid", 8083, "grid-capacity-service"), _svc("session", 8085, "charging-session-service"),
    Target("allocation", "process", 8084, r"allocation-service[\\/]target[\\/]allocation-service-[0-9.]+(-SNAPSHOT)?\.jar", external=True),
    Target("kafka", "container", container=os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-kafka-1", infra=True),
]}


# Runtime: "process" = host-process stack (scripts/stack-up.sh); "compose" = the services are CONTAINERS of the isolated project (scripts/iso-env.sh).
# In compose mode a fault is `docker kill` / `docker start` of exactly <project>-<service>-1, and the project must be an isolated one.
RUNTIME = os.environ.get("GRIDPULSE_RUNTIME", "process")
PROJECT = os.environ.get("GRIDPULSE_PROJECT", "gridpulse")
SERVICE_OF = {"vehicle": "vehicle-service", "station": "station-service", "grid": "grid-capacity-service", "allocation": "allocation-service",
              "session": "charging-session-service", "metering": "metering-service", "incident": "incident-recovery-service"}


def container_of(t: "Target") -> str:
    if not re.fullmatch(r"gridpulse-iso(-[a-z0-9]+)*", PROJECT):
        raise RuntimeError(f"compose runtime refuses project '{PROJECT}': only isolated projects (gridpulse-iso*) may be faulted")
    return f"{PROJECT}-{SERVICE_OF[t.name]}-1"


def run(cmd: list[str], timeout: int = 60, **kw) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, **kw)


def bash() -> str:
    explicit = os.environ.get("GRIDPULSE_BASH")
    if explicit:
        return explicit
    for cand in (r"C:\Program Files\Git\bin\bash.exe", shutil.which("bash") or ""):
        if cand and Path(cand).exists():
            return cand
    raise RuntimeError("bash not found (set GRIDPULSE_BASH to Git Bash)")


def _listening_pids(port: int) -> set[int]:
    out = run(["netstat", "-ano", "-p", "tcp"]).stdout if os.name == "nt" else run(["ss", "-ltnp"]).stdout
    pids = set()
    for line in out.splitlines():
        if (f":{port} " in line or f":{port}\t" in line) and ("LISTEN" in line.upper()):
            m = re.search(r"(\d+)\s*$", line) if os.name == "nt" else re.search(r"pid=(\d+)", line)
            if m:
                pids.add(int(m.group(1)))
    return pids


def _matching_pids(pattern: str) -> dict[int, str]:
    if os.name == "nt":
        ps = "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match '" + pattern.replace("'", "''") + "' } | Select-Object ProcessId,CommandLine | ConvertTo-Json -Compress"
        raw = run(["powershell", "-NoProfile", "-Command", ps]).stdout.strip()
        if not raw:
            return {}
        data = json.loads(raw)
        data = data if isinstance(data, list) else [data]
        return {int(d["ProcessId"]): d["CommandLine"] for d in data}
    out = run(["pgrep", "-af", pattern]).stdout
    return {int(l.split()[0]): l.split(None, 1)[1] for l in out.splitlines() if l.strip()}


def find_process(t: Target) -> dict[int, str]:
    """PIDs that match the artefact AND own the listening port. Empty if the target is not running."""
    return {pid: cmd for pid, cmd in _matching_pids(t.artefact).items() if pid in _listening_pids(t.port)}


def healthy(t: Target) -> bool:
    try:
        return C.httpx.get(f"http://127.0.0.1:{t.port}/actuator/health", timeout=2).json().get("status") == "UP"
    except Exception:  # noqa: BLE001
        return False


# ----------------------------------------------------------------------------- experiment context
class Ctx:
    def __init__(self, name: str, args):
        self.name, self.args = name, args
        self.env = C.Env(p1_is_stub=not args.p1_real)
        self.timeline: dict[str, str] = {}
        self.results: list[C.CheckResult] = []
        self.notes: list[str] = []
        self.metrics: dict[str, dict] = {}
        self.traffic: subprocess.Popen | None = None
        self.out_dir = RESULTS / f"{NOW().strftime('%Y%m%dT%H%M%SZ')}-{name}"
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self.t0 = time.time()

    def mark(self, event: str) -> float:
        moment = NOW()
        self.timeline[event] = ISO(moment)
        print(f"  [{time.time() - self.t0:6.1f}s] {event}", flush=True)
        if getattr(self.args, "grafana_annotations", False):
            password = os.environ.get("GRAFANA_ADMIN_PASSWORD")
            if not password:
                self.notes.append(f"Grafana annotation {event}: PENDING (GRAFANA_ADMIN_PASSWORD is unset)")
            else:
                try:
                    r = self.env.http.post("http://127.0.0.1:3000/api/annotations", auth=(os.environ.get("GRAFANA_ADMIN_USER", "admin"), password),
                                           json={"time": int(moment.timestamp() * 1000), "tags": ["gridpulse-chaos", self.name],
                                                 "text": f"{self.name}: {event}"}, timeout=2.0)
                    self.notes.append(f"Grafana annotation {event}: {'created' if r.status_code == 200 else 'PENDING (HTTP ' + str(r.status_code) + ')'}")
                except Exception as exc:
                    self.notes.append(f"Grafana annotation {event}: PENDING ({type(exc).__name__})")
        return time.time()

    def check(self, name: str, ok: bool, detail: str = "", against: str = "p2", **extra) -> bool:
        self.results.append(C.CheckResult(name, "PASS" if ok else "FAIL", detail, against, extra))
        print(f"    [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""), flush=True)
        return ok

    def add(self, r: C.CheckResult) -> None:
        self.results.append(r)
        print(f"    [{r.status}] {r.name}" + (f" - {r.detail}" if r.detail else ""), flush=True)

    # ---- traffic (domain simulator, Person 1 stubs underneath)
    def start_traffic(self, scenario: str) -> dict:
        if self.args.p1_real and scenario in ("chaos", "burst"):
            scenario = f"real-{scenario}"   # time-model-feasible scenarios for the real services (docs/progress/integration-sprint-1.md)
        out = self.out_dir / "sim"
        self.traffic = subprocess.Popen([sys.executable, "-m", "gridpulse_sim", "run", str(ROOT / "simulator" / "scenarios" / f"{scenario}.json"), "--out", str(out), "--drain-sec", "240" if self.args.p1_real else "25"],
                                        cwd=ROOT / "simulator", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.traffic_started = NOW()
        topo = wait_for(lambda: json.loads((out / "topology.json").read_text()) if (out / "topology.json").exists() else None, 90, 0.5)
        if not topo:
            raise RuntimeError("simulator did not finish setup within 90 s (are the services and stubs running?)")
        self.mark("traffic_setup_done")
        return topo

    def finish_traffic(self, timeout: float | None = None) -> dict:
        timeout = timeout if timeout is not None else (420.0 if self.args.p1_real else 180.0)   # must exceed the simulator's --drain-sec (240 real / 25 stub)
        assert self.traffic
        try:
            self.traffic.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            self.traffic.kill()
        summ = out_summary(self.out_dir / "sim")
        self.mark("traffic_finished")
        if not summ.get("counts"):
            self.check("simulator summary was written (the run was not cut off)", False, f"no summary.json after {timeout:.0f} s: the traffic process was killed before it could report")
        return summ

    def sessions_of_run(self) -> list[dict]:
        since = self.traffic_started.isoformat()[:19]
        return [s for s in self.env.pages("session", "/api/v1/sessions") if s["createdAt"] >= since]

    def charging(self) -> int:
        return sum(1 for s in self.sessions_of_run() if s["status"] == "CHARGING")


def scenario_rates(ctx: "Ctx") -> tuple[float, float]:
    """(speed, reading interval in SIM seconds) of the scenario the traffic runs, so expectations follow the real telemetry rate."""
    name = "real-chaos" if ctx.args.p1_real else "chaos"
    sc = json.loads((ROOT / "simulator" / "scenarios" / f"{name}.json").read_text(encoding="utf-8"))
    return float(sc["speed"]), float(sc.get("telemetry", {}).get("readingIntervalSimSec", 30))


def expected_readings(ctx: "Ctx", sessions: int, seconds: float) -> float:
    """Readings the simulator produces for `sessions` CHARGING sessions in `seconds` of WALL time: one per reading interval of simulated time per session.
    (The old fixed thresholds assumed the 60x scenario; at speed 4 a 20 s outage produces ~10 readings, not hundreds.)"""
    speed, interval_sim = scenario_rates(ctx)
    return sessions * seconds / (interval_sim / speed)


def settle_sessions(ctx: "Ctx", timeout: float = 180) -> list:
    """Waits (bounded) until every session of the run is terminal; returns the sessions. Replaces assertions that raced the end of the traffic."""
    end = time.time() + timeout
    while time.time() < end:
        sess = ctx.sessions_of_run()
        if sess and all(x["status"] in C.TERMINAL for x in sess):
            return sess
        time.sleep(3)
    return ctx.sessions_of_run()


def out_summary(d: Path) -> dict:
    p = d / "summary.json"
    return json.loads(p.read_text()) if p.exists() else {"counts": {}, "http": {}}


def wait_for(pred, timeout: float, every: float = 1.0):
    end, last = time.time() + timeout, None
    while time.time() < end:
        try:
            last = pred()
            if last:
                return last
        except Exception:  # noqa: BLE001
            pass
        time.sleep(every)
    return last


# ----------------------------------------------------------------------------- fault actions
def banner(plan: list[str]) -> None:
    print("PLAN (nothing outside this list will be touched):")
    for p in plan:
        print("  -", p)


def kill(ctx: Ctx, t: Target) -> list[int]:
    if RUNTIME == "compose":
        name = container_of(t)
        r = run(["docker", "kill", name])
        if r.returncode != 0:
            raise RuntimeError(f"{t.name}: docker kill {name} failed: {r.stderr.strip()[:120]}")
        print(f"    killed container {name}")
        wait_for(lambda: not healthy(t), 20, 0.5)
        ctx.mark(f"{t.name}_killed")
        return [0]
    pids = find_process(t)
    if not pids:
        raise RuntimeError(f"{t.name}: no process matching artefact AND listening on :{t.port} - refusing to guess")
    for pid, cmd in pids.items():
        print(f"    killing pid {pid}: {cmd[:110]}")
        run(["taskkill", "/PID", str(pid), "/F", "/T"]) if os.name == "nt" else os.kill(pid, 9)
    wait_for(lambda: not find_process(t), 15, 0.5)
    ctx.mark(f"{t.name}_killed")
    return list(pids)


def restore(ctx: Ctx, t: Target, restart_cmd: str | None = None, timeout: float = 300) -> float:
    """Restart through the project's own start script (only missing services start). Returns seconds until health is UP again."""
    t_start = time.time()
    ctx.mark(f"{t.name}_restart_requested")
    if RUNTIME == "compose":
        r = run(["docker", "start", container_of(t)])
        if r.returncode != 0:
            raise RuntimeError(f"docker start {container_of(t)} failed: {r.stderr.strip()[:120]}")
    elif ctx.args.p1_real:
        # real stack: scripts/stack-up.sh starts only the services that are not running (with Eureka + gateway when Eureka answers)
        gw = ["--gateway"] if healthy(Target("eureka", "process", 8761)) else []
        subprocess.Popen([bash(), "scripts/stack-up.sh", "--fast", *gw], cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    elif t.external:
        if not restart_cmd:
            raise RuntimeError(f"{t.name} is not a Person 2 service: pass --restart-cmd to restore it")
        subprocess.Popen(restart_cmd, shell=True, cwd=ROOT)
    else:
        subprocess.Popen([bash(), "scripts/p2-up.sh", "--fast"], cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    ok = wait_for(lambda: healthy(t), timeout, 1.0)
    took = time.time() - t_start
    ctx.mark(f"{t.name}_healthy" if ok else f"{t.name}_NOT_healthy")
    ctx.check(f"{t.name} is healthy again after restart", bool(ok), f"{took:.1f} s from restart request", recoverySec=round(took, 2))
    return took


def snapshot(ctx: Ctx, label: str) -> None:
    names = {"vehicle": ["gridpulse_outbox_pending", "gridpulse_events_duplicate_total"], "station": ["gridpulse_outbox_pending", "gridpulse_events_duplicate_total", "gridpulse_station_offline_total"],
             "metering": ["gridpulse_outbox_pending", "gridpulse_meter_readings_ingested_total", "gridpulse_meter_readings_duplicate_total", "gridpulse_meter_readings_invalid_total"],
             "incident": ["gridpulse_outbox_pending", "gridpulse_events_duplicate_total", "gridpulse_incidents_total"]}
    snap = {}
    for svc, ms in names.items():
        try:
            snap[svc] = {m: C.metric(ctx.env, svc, m) for m in ms}
        except Exception:  # noqa: BLE001
            snap[svc] = "unavailable"
    ctx.metrics[label] = snap


# ----------------------------------------------------------------------------- scenarios
def s_station_kill(ctx: Ctx, d: float) -> None:
    """Station Service SIGKILL during active charging. Expect: others keep working, sessions keep charging, claims survive, NO false station.offline after restart."""
    t = TARGETS["station"]
    topo = ctx.start_traffic("chaos")
    wait_for(lambda: ctx.charging() >= 2, 90, 1)
    claims_before = {c["sessionId"] for c in ctx.env.pages("station", "/api/v1/claims") if c["status"] in ("HELD", "CONFIRMED")}
    n_charging = max(1, ctx.charging())
    readings_before = C.metric(ctx.env, "metering", "gridpulse_meter_readings_ingested_total")
    snapshot(ctx, "before")
    kill(ctx, t)
    time.sleep(min(6, d))
    ctx.check("blast radius: Vehicle, Metering and Incident stay healthy while Station is down", all(healthy(TARGETS[n]) for n in ("vehicle", "metering", "incident")))
    time.sleep(max(0.0, d - 6))
    ingested_during = C.metric(ctx.env, "metering", "gridpulse_meter_readings_ingested_total") - readings_before
    want = max(1.0, 0.5 * expected_readings(ctx, n_charging, d))    # half of the production rate: tolerant of scheduling jitter, still proves telemetry kept flowing
    ctx.check("existing sessions keep charging: Metering ingested telemetry during the Station outage", ingested_during >= want,
              f"+{ingested_during:g} readings (>= {want:.1f} expected from {n_charging} charging sessions over {d:g} s at the scenario's reading rate)")
    t_restart = time.time()
    restore(ctx, t)
    # Heartbeats resume as soon as the service is back. Any OFFLINE status in the window after restart would be a FALSE offline.
    window, offline_seen = 14, set()
    for _ in range(window):
        for s in ctx.env.pages("station", "/api/v1/stations"):
            if s["stationId"] in {v["stationId"] for v in topo["stations"].values()} and s["status"] == "OFFLINE":
                offline_seen.add(s["stationId"])
        time.sleep(1)
    ctx.check("no false station.offline after restart (stations kept heartbeating; Redis scores were stale only because the SERVICE was down)", not offline_seen,
              f"{len(offline_seen)} of {len(topo['stations'])} stations flapped OFFLINE within {window} s after restart", stationsFlapped=len(offline_seen))
    snapshot(ctx, "after")
    claims_after = {c["sessionId"] for c in ctx.env.pages("station", "/api/v1/claims") if c["status"] in ("HELD", "CONFIRMED")}
    ended = {s["sessionId"] for s in ctx.sessions_of_run() if s["status"] in C.TERMINAL}
    lost = claims_before - claims_after - ended
    ctx.check("claims survived the crash (durable in PostgreSQL): none vanished for a session that did not end", not lost, f"{len(claims_before)} active claims before the kill, {len(lost)} lost")
    summ = ctx.finish_traffic()
    ctx.add(C.claims_exclusive(ctx.env))
    settled = settle_sessions(ctx, 180)
    ctx.check("sessions of the run all ended (COMPLETED/CANCELLED) - nothing stuck", all(s["status"] in C.TERMINAL for s in settled),
              str({s["status"] for s in settled}))
    ctx.timeline["recoveryAfterRestartSec"] = str(round(time.time() - t_restart, 1))
    _ = summ


def s_metering_kill(ctx: Ctx, d: float) -> None:
    """Metering SIGKILL mid-stream. Expect: sessions cannot complete while it is down, telemetry accumulates in Kafka, backlog drains, nothing lost or duplicated."""
    t = TARGETS["metering"]
    ctx.start_traffic("chaos")
    wait_for(lambda: ctx.charging() >= 3, 90, 1)
    completed_at_kill = sum(1 for s in ctx.sessions_of_run() if s["status"] == "COMPLETED")
    n_charging = max(1, ctx.charging())
    kill(ctx, t)
    time.sleep(d)
    lag_down = C.kafka_group_lag("metering-service")
    want_lag = max(1.0, 0.5 * expected_readings(ctx, n_charging, d))
    ctx.check("telemetry accumulates in Kafka while Metering is down (backpressure is visible as consumer lag)", lag_down["total"] >= want_lag,
              f"lag {lag_down['total']} (>= {want_lag:.1f} expected: {n_charging} charging sessions x {d:g} s at the scenario's reading rate)")
    completed_during = sum(1 for s in ctx.sessions_of_run() if s["status"] == "COMPLETED") - completed_at_kill
    ctx.check("no session completes while Metering is down (completion needs progress events)", completed_during == 0, f"{completed_during} completed during outage")
    restore(ctx, t)
    drained, secs, last = C.wait_group_drained("metering-service", 120)
    ctx.check("consumer resumed from committed offsets and drained the backlog", drained, f"{secs:.1f} s to lag 0 (last {last.get('total')})", drainSec=round(secs, 2))
    summ = ctx.finish_traffic()
    settle_sessions(ctx, 180)
    wait_group_quiet("metering-service")
    # What the counters mean (do not equate them blindly):
    #   telemetryReadingsSent  = readings GENERATED and handed to the Kafka producer by the simulator (not yet broker-acknowledged)
    #   telemetrySendErrors    = producer delivery callbacks that reported failure (so: acknowledged = sent - errors)
    #   readingCount (Metering)= readings PERSISTED for the session (duplicates are dropped, so a redelivery after the crash does not add rows)
    # Documented guarantee: every acknowledged reading is retained by Kafka and, after Metering recovers, is either stored, dropped as a duplicate or dead-lettered.
    sent = summ["counts"].get("telemetryReadingsSent", 0)
    send_errors = summ["counts"].get("telemetrySendErrors", 0)
    stored = 0
    for s in ctx.sessions_of_run():
        r = ctx.env.get("metering", f"/api/v1/metering/sessions/{s['sessionId']}/summary")
        stored += r.json()["readingCount"] if r.status_code == 200 else 0
    # post-restart counters only (they restart at 0 with the process): duplicates redelivered after the crash, invalid and unattached readings
    dup = C.metric(ctx.env, "metering", "gridpulse_meter_readings_duplicate_total")
    invalid = C.metric(ctx.env, "metering", "gridpulse_meter_readings_invalid_total")
    unattached = C.metric(ctx.env, "metering", "gridpulse_meter_readings_unattached_total")
    ctx.add(C.event_accounting(sent - send_errors, stored, dup, invalid + unattached))
    for s in [x for x in ctx.sessions_of_run() if x["status"] == "COMPLETED"][:5]:
        ctx.add(C.readings_unique_and_monotonic(ctx.env, s["sessionId"]))
        ctx.add(C.energy_not_double_counted(ctx.env, s["sessionId"]))
    done_after = sum(1 for s in ctx.sessions_of_run() if s["status"] == "COMPLETED")
    ctx.check("completions resumed after recovery", done_after > completed_at_kill, f"{completed_at_kill} -> {done_after} completed")
    ctx.add(C.claims_exclusive(ctx.env))


def s_incident_kill(ctx: Ctx, d: float) -> None:
    """Incident & Recovery SIGKILL across a station outage. Expect: on restart the retained station events are processed and the incident is opened/resolved
    exactly once, with a recovery time that reflects the REAL outage (event time), not the replay time."""
    t = TARGETS["incident"]
    topo = ctx.start_traffic("smoke")
    victim = topo["stations"]["0"]["stationId"]
    time.sleep(6)                                    # outage starts at sim 1200 s = 20 s wall; kill BEFORE it
    kill(ctx, t)
    time.sleep(d)                                    # default 45 s: spans outage start, detection (6 s timeout) and the recovery heartbeat
    restore(ctx, t)
    summ = ctx.finish_traffic()
    run_end = summ.get("wallFinishedAt", ISO(NOW()))
    items = wait_for(lambda: (lambda l: l if l and l[0]["status"] == "RESOLVED" else None)(
        [i for i in ctx.env.pages("incident", "/api/v1/incidents", type="STATION_OUTAGE", subjectId=victim) if i["openedAt"] <= run_end]), 60, 1)
    ctx.check("the outage that happened while Incident was down was detected after restart and resolved", bool(items), "" if items else "no resolved incident")
    if items:
        ctx.check("exactly one incident for the outage (no duplicates from replay)", len(items) == 1, f"{len(items)}")
        inc = items[0]
        ev = [e for e in kafka_all("gridpulse.station.events.v1") if e["payload"].get("stationId") == victim and e["occurredAt"] <= run_end]
        off = [e for e in ev if e["eventType"] == "station.offline"]
        on = [e for e in ev if e["eventType"] == "station.online"]
        if off and on:
            real = (datetime.fromisoformat(on[0]["occurredAt"].replace("Z", "+00:00")) - datetime.fromisoformat(off[0]["occurredAt"].replace("Z", "+00:00"))).total_seconds()
            ctx.check("recovery time reflects the real outage, not the moment of replay", abs(inc["timeToRecoverSec"] - real) < 3, f"incident {inc['timeToRecoverSec']} s vs station events {real:.1f} s")
        ctx.add(C.incident_events_once(kafka_all("gridpulse.incident.events.v1"), victim))
    ctx.add(C.incidents_not_duplicated(ctx.env))


def s_kafka_pause(ctx: Ctx, d: float) -> None:
    """Broker unavailable for D seconds (docker pause - reversible). Expect: Vehicle API keeps accepting writes (outbox), backlog drains, no event lost."""
    t = TARGETS["kafka"]
    pending0 = C.metric(ctx.env, "vehicle", "gridpulse_outbox_pending")
    print(f"    docker pause {t.container}")
    run(["docker", "pause", t.container])
    ctx.mark("kafka_paused")
    ids, statuses = [], []
    try:
        end = time.time() + d
        i = 0
        while time.time() < end:
            r = ctx.env.http.post(ctx.env.urls["vehicle"] + "/api/v1/vehicles", headers={"Idempotency-Key": str(uuid.uuid4())},
                                  json={"registrationNumber": f"CH{uuid.uuid4().hex[:8].upper()}", "batteryCapacityKwh": 55, "maxChargePowerKw": 11, "connectorType": "CCS2"})
            statuses.append(r.status_code)
            if r.status_code == 201:
                ids.append(r.json()["vehicleId"])
            i += 1
            time.sleep(0.5)
        pending_during = C.metric(ctx.env, "vehicle", "gridpulse_outbox_pending")
        ctx.check("Vehicle API stays available and accepts writes while Kafka is down (transactional outbox)", bool(statuses) and all(s == 201 for s in statuses), f"{len(ids)} x 201 of {len(statuses)} requests")
        ctx.check("backlog is visible in gridpulse_outbox_pending", pending_during >= len(ids) * 0.8, f"pending {pending0:g} -> {pending_during:g}")
    finally:
        run(["docker", "unpause", t.container])
        ctx.mark("kafka_unpaused")
    drained = wait_for(lambda: C.metric(ctx.env, "vehicle", "gridpulse_outbox_pending") == 0, 90, 1)
    ctx.check("outbox drained after the broker returned", bool(drained), f"{ctx.timeline.get('kafka_unpaused')} -> drained")
    evs = wait_for(lambda: (lambda e: e if {x["aggregateId"] for x in e if x["eventType"] == "vehicle.registered"} >= set(ids) else None)(kafka_all("gridpulse.vehicle.events.v1")), 60, 2) or []
    got = {x["aggregateId"] for x in evs if x["eventType"] == "vehicle.registered"}
    ctx.check("no acknowledged write lost its event: every registered vehicle has a vehicle.registered event", set(ids) <= got, f"{len(set(ids) & got)}/{len(ids)}")
    dups = len(ids) and sum(1 for x in evs if x["eventType"] == "vehicle.registered" and x["aggregateId"] in set(ids)) - len(ids)
    ctx.notes.append(f"duplicate vehicle.registered deliveries (allowed, at-least-once): {dups}")


def s_duplicate_delivery(ctx: Ctx, d: float) -> None:
    """Re-publish already-processed events (same eventIds) several times. Expect: no state change, no new incident events, duplicate counters increase."""
    topics = ["gridpulse.station.events.v1", "gridpulse.session.events.v1", "gridpulse.incident.events.v1"]
    pool = []
    for tp in topics:
        pool += [(tp, e) for e in kafka_all(tp, raw=True)][-60:]
    if len(pool) < 5:
        ctx.notes.append("SKIPPED: not enough retained events; run the smoke test first")
        ctx.results.append(C.pending("duplicate delivery", "no retained events to duplicate"))
        return
    # ATTRIBUTION: only the entities referenced by the replayed events can be affected by the replay. Global claim/incident sets also move for
    # unrelated, legitimate reasons (heartbeat timeouts of other stations, reconciliation, TTL sweeps), so they are not part of the assertion.
    scope: set[str] = set()
    for _, rec in pool:
        try:
            ev = json.loads(rec["value"])
        except ValueError:
            continue
        for k in ("sessionId", "stationId", "chargerId", "incidentId", "subjectId", "reservationId", "vehicleId", "feederId"):
            if isinstance(ev.get("payload", {}).get(k), str):
                scope.add(ev["payload"][k])
        scope.add(str(ev.get("aggregateId")))
    in_scope = lambda e: any(str(e.get("payload", {}).get(k)) in scope for k in ("sessionId", "stationId", "chargerId", "incidentId", "subjectId")) or str(e.get("aggregateId")) in scope  # noqa: E731
    n_inc_events = lambda: len({e["eventId"] for e in kafka_all("gridpulse.incident.events.v1") if in_scope(e)})  # noqa: E731
    ctx.notes.append(f"duplicate-delivery attribution scope: {len(scope)} entity ids referenced by {len(pool)} replayed events")
    snap = lambda: ({(c["chargerId"], c["sessionId"], c["status"]) for c in ctx.env.pages("station", "/api/v1/claims") if c["chargerId"] in scope or c["sessionId"] in scope},
                    {(i["incidentId"], i["status"], i["severity"]) for i in ctx.env.pages("incident", "/api/v1/incidents") if i["incidentId"] in scope or i.get("subjectId") in scope})
    # The live system is never perfectly still (claim TTL sweeps, heartbeat timeouts, reconciliation). Wait until it IS still, so any change
    # after the duplicates can only come from the duplicates.
    def still():
        a1 = (snap(), n_inc_events())
        time.sleep(6)
        return a1 if a1 == (snap(), n_inc_events()) else None
    quiet = wait_for(still, 90, 0)
    ctx.check("precondition: the entities under test are quiescent before duplicates are injected", quiet is not None,
              "scoped state stable for 6 s" if quiet else "scoped state kept changing for 90 s - results below are not attributable")
    before, inc_events_before = quiet if quiet else (snap(), n_inc_events())
    snapshot(ctx, "before")
    from confluent_kafka import Producer
    p = Producer({"bootstrap.servers": "127.0.0.1:9092"})
    n = 0
    for tp, rec in pool:
        for _ in range(3):
            p.produce(tp, key=rec["key"], value=rec["value"])
            n += 1
    p.flush(30)
    ctx.mark("duplicates_published")
    time.sleep(max(10, d))
    for g in ("station-service", "incident-recovery-service", "metering-service"):
        wait_group_quiet(g)
    after = snap()
    snapshot(ctx, "after")
    diff = {"claimsAddedOrChanged": sorted(map(str, after[0] - before[0]))[:3], "claimsRemoved": sorted(map(str, before[0] - after[0]))[:3],
            "incidentsAddedOrChanged": sorted(map(str, after[1] - before[1]))[:3], "incidentsRemoved": sorted(map(str, before[1] - after[1]))[:3]}
    ctx.check("state unchanged after redelivery: claims and incidents OF THE REPLAYED ENTITIES identical", before == after, f"{n} duplicate messages published" + ("" if before == after else f"; diff {diff}"))
    ctx.check("no NEW incident events (new eventIds) about the replayed entities were published as a result of the duplicates", n_inc_events() == inc_events_before,
              "the republished copies carry their original eventIds, so the set of distinct ids must not grow")
    for svc in ("station", "incident"):
        b, a = ctx.metrics["before"].get(svc, {}), ctx.metrics["after"].get(svc, {})
        if isinstance(b, dict) and isinstance(a, dict):
            ctx.check(f"{svc}: duplicate-event counter increased (dedupe is doing the work)", a["gridpulse_events_duplicate_total"] > b["gridpulse_events_duplicate_total"],
                      f"{b['gridpulse_events_duplicate_total']:g} -> {a['gridpulse_events_duplicate_total']:g}")
    ctx.add(C.incidents_not_duplicated(ctx.env))
    ctx.add(C.claims_exclusive(ctx.env))


def s_out_of_order(ctx: Ctx, d: float) -> None:
    """Delayed and out-of-order delivery: shuffled telemetry from two producers, and stale replayed station events."""
    from confluent_kafka import Producer
    p = Producer({"bootstrap.servers": "127.0.0.1:9092", "enable.idempotence": True})
    sid, cid, fid = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    ctx.notes.append(f"syntheticSession={sid} charger={cid} feeder={fid}")
    sys.path.insert(0, str(ROOT / "simulator"))
    from gridpulse_sim.telemetry import now_iso
    started = json.loads((ROOT / "docs/contracts/events/examples/charging.started.v1.example.json").read_text())
    started.update(eventId=str(uuid.uuid4()), aggregateId=sid, occurredAt=now_iso())
    started["payload"].update(sessionId=sid, chargerId=cid, feederId=fid, energyRequestedKwh=500.0)
    p.produce("gridpulse.session.events.v1", key=sid, value=json.dumps(started))
    if p.flush(30):
        raise RuntimeError("synthetic charging.started was not delivered")
    try:
        _out_of_order_work(ctx, p, sid, cid, fid)
    finally:
        # Even failed checks must not leave Incident monitoring a synthetic session indefinitely.
        completed = json.loads((ROOT / "docs/contracts/events/examples/charging.completed.v1.example.json").read_text())
        completed.update(eventId=str(uuid.uuid4()), aggregateId=sid, occurredAt=now_iso())
        completed["payload"].update(sessionId=sid, chargerId=cid, feederId=fid, completedAt=now_iso())
        p.produce("gridpulse.session.events.v1", key=sid, value=json.dumps(completed))
        if p.flush(30):
            raise RuntimeError("synthetic charging.completed was not delivered")


def _out_of_order_work(ctx: Ctx, p, sid: str, cid: str, fid: str) -> None:
    from confluent_kafka import Producer
    from gridpulse_sim.telemetry import build_reading
    t0 = datetime.now(timezone.utc)
    readings = [build_reading(sid, cid, seq, ISO(t0.replace(microsecond=0) + timedelta(seconds=seq)), 7.0, seq * 0.05, min(100, 20 + seq * 0.1)) for seq in range(1, 121)]
    random.Random(7).shuffle(readings)
    half = len(readings) // 2

    failures = []
    def send(batch, jitter):
        try:
            pp = Producer({"bootstrap.servers": "127.0.0.1:9092"})
            for r in batch:
                pp.produce("gridpulse.telemetry.raw.v1", key=sid, value=json.dumps(r))
                time.sleep(random.Random(r["payload"]["seq"]).random() * jitter)
            if pp.flush(30):
                raise RuntimeError("telemetry producer did not flush")
        except Exception as exc:
            failures.append(exc)
    th = [threading.Thread(target=send, args=(readings[:half], 0.04)), threading.Thread(target=send, args=(readings[half:], 0.04))]
    [x.start() for x in th]
    [x.join() for x in th]
    if failures:
        raise RuntimeError(f"telemetry producer failed: {failures[0]}") from failures[0]
    ctx.mark("shuffled_readings_sent")
    summ = wait_for(lambda: (lambda r: r.json() if r.status_code == 200 and r.json()["readingCount"] == 120 else None)(ctx.env.get("metering", f"/api/v1/metering/sessions/{sid}/summary")), 60, 1)
    ctx.check("all 120 shuffled readings stored", bool(summ), str(summ))
    if summ:
        ctx.check("latest values follow the highest seq, not arrival order", summ["lastSeq"] == 120 and abs(summ["deliveredEnergyKwh"] - 6.0) < 1e-6 and summ["gapCount"] == 0, str(summ))
    ctx.add(C.readings_unique_and_monotonic(ctx.env, sid)) if summ else None
    # stale replayed state events must not rewrite newer state
    station = str(uuid.uuid4())
    base = datetime.now(timezone.utc)
    def ev(t, when):
        e = json.loads((ROOT / f"docs/contracts/events/examples/{t}.v1.example.json").read_text())
        e.update(eventId=str(uuid.uuid4()), occurredAt=ISO(when), aggregateId=station)
        e["payload"]["stationId"] = station
        return e
    for e in (ev("station.online", base + timedelta(seconds=10)), ev("station.offline", base)):
        p.produce("gridpulse.station.events.v1", key=station, value=json.dumps(e))
    p.flush()
    time.sleep(8)
    r = ctx.env.get("incident", "/api/v1/incidents", subjectId=station).json()
    ctx.check("a stale (older) station.offline delivered after a newer station.online does not open an incident", r["totalItems"] == 0, f"{r['totalItems']} incident(s)")


def s_consumer_resume(ctx: Ctx, d: float) -> None:
    """Kafka consumer crash/restart on an ISOLATED topic and group: resumes from the committed offset, nothing lost, re-delivery bounded by the commit interval."""
    from confluent_kafka import Consumer, Producer
    from confluent_kafka.admin import AdminClient, NewTopic
    topic, group = f"gridpulse.chaos.{uuid.uuid4().hex[:8]}", f"chaos-{uuid.uuid4().hex[:8]}"
    admin = AdminClient({"bootstrap.servers": "127.0.0.1:9092"})
    for f in admin.create_topics([NewTopic(topic, 3, 1)]).values():
        f.result(15)
    n_msgs, commit_every = 3000, 100
    p = Producer({"bootstrap.servers": "127.0.0.1:9092", "enable.idempotence": True})
    for i in range(n_msgs):
        p.produce(topic, key=str(i % 30), value=str(i))
    p.flush()
    seen_file = ctx.out_dir / "consumed.log"

    def child(pause_after: int = 0):
        return subprocess.Popen([sys.executable, __file__, "--child-consume", topic, group, str(seen_file), str(commit_every), str(pause_after)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    c1 = child(1050)
    wait_for(lambda: seen_file.exists() and sum(1 for _ in seen_file.open()) >= 1050, 60, 0.2)
    c1.kill()                                            # hard crash mid-stream: uncommitted work is lost with the process
    c1.wait()
    ctx.mark("consumer_crashed")
    seen_at_crash = sum(1 for _ in seen_file.open())
    ctx.check("consumer crashed with part of the stream still unprocessed", 0 < seen_at_crash < n_msgs,
              f"{seen_at_crash}/{n_msgs} processed before crash", against="kafka")
    c2 = child()
    ok = wait_for(lambda: len({l.split()[0] for l in seen_file.open()}) >= n_msgs, 90, 0.5)
    c2.kill()
    lines = [l.split() for l in seen_file.open()]
    ids = [int(l[0]) for l in lines]
    dup = len(ids) - len(set(ids))
    ctx.check("restarted consumer finished the stream: every message was processed at least once (no loss)", bool(ok) and len(set(ids)) == n_msgs, f"{len(set(ids))}/{n_msgs} distinct, {seen_at_crash} seen before the crash")
    ctx.check("re-delivery after the crash is bounded by the commit interval (at-least-once, not unbounded replay)", dup <= commit_every * 3 + 50, f"{dup} duplicates (limit {commit_every * 3 + 50})", against="kafka", duplicates=dup)
    per_part: dict[int, list[int]] = {}
    for off, part in ((int(l[0]), int(l[1])) for l in lines):
        per_part.setdefault(part, []).append(off)
    ctx.check("per-partition order preserved on first delivery", all(sorted(set(v), key=v.index) == sorted(set(v)) for v in per_part.values()), against="kafka")
    admin.delete_topics([topic])
    run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--delete", "--group", group])


def s_allocation_harness(ctx: Ctx, d: float) -> None:
    """HARNESS for Person 1's Allocation Service (8084): kill, hold, restore, then run the cross-service invariants. Does nothing if it is not running."""
    t = TARGETS["allocation"]
    if not healthy(t):
        ctx.notes.append("SKIPPED: Allocation Service is not running on :8084 (owner: Person 1). Start it, then rerun with --restart-cmd '<command that starts it>'.")
        ctx.results.append(C.pending("allocation kill/restart", "Allocation Service not running"))
        return
    kill(ctx, t)
    time.sleep(d)
    restore(ctx, t, ctx.args.restart_cmd)
    for r in C.cross_service_suite(ctx.env):
        ctx.add(r)


# ----------------------------------------------------------------------------- REAL-STACK scenarios (Person 1 services real, driven through --p1-real)
def _drain_and_verify(ctx: Ctx, label: str) -> None:
    """After traffic ends: every session of the run is terminal, nothing is stuck, then the full database-backed invariant suite."""
    summ = ctx.finish_traffic(240)
    deadline = time.time() + 150
    while time.time() < deadline and not all(s["status"] in C.TERMINAL for s in ctx.sessions_of_run()):
        time.sleep(3)
    sess = ctx.sessions_of_run()
    statuses: dict[str, int] = {}
    for x in sess:
        statuses[x["status"]] = statuses.get(x["status"], 0) + 1
    ctx.check(f"{label}: every accepted session reached a terminal state (none lost or stuck)", bool(sess) and all(x["status"] in C.TERMINAL for x in sess), str(statuses), sessions=len(sess))
    ctx.check(f"{label}: every session COMPLETED (the outage cost time, not correctness)", bool(sess) and all(x["status"] == "COMPLETED" for x in sess), str(statuses))
    wait_group_quiet("charging-session-service")
    for r in C.real_suite(ctx.env):
        ctx.add(r)
    _ = summ


def s_real_kill(target: str, when: str):
    """Factory: SIGKILL one REAL Person 1 service while traffic is flowing, restore it, then prove the invariants."""
    def scenario(ctx: Ctx, d: float) -> None:
        t = TARGETS[target]
        ctx.start_traffic("chaos")
        if when == "charging":
            wait_for(lambda: ctx.charging() >= 2, 150, 1)
        else:                                   # mid-allocation: the first session exists, more are arriving
            wait_for(lambda: len(ctx.sessions_of_run()) >= 1, 90, 0.5)
        ctx.mark("fault_window_open")
        before = len(ctx.sessions_of_run())
        kill(ctx, t)
        t_kill = time.time()
        kill_iso = NOW().isoformat()[:19]
        time.sleep(min(6, d))
        others = [n for n in ("vehicle", "station", "grid", "allocation", "session", "metering", "incident") if n != target]
        ctx.check(f"blast radius: the other six services stay healthy while {target} is down", all(healthy(TARGETS[n]) for n in others if n in TARGETS), against="real")
        time.sleep(max(0.0, d - 6))
        took = restore(ctx, t)
        # counted AFTER the restore: while Session itself is down its API cannot be queried (the gateway answers 503, nothing is accepted)
        accepted = sum(1 for x in ctx.sessions_of_run() if x["createdAt"] >= kill_iso)
        ctx.notes.append(f"{accepted} sessions were accepted from the kill until after the restore (before the kill: {before})")
        ctx.timeline["outageSec"] = str(round(time.time() - t_kill, 1))
        ctx.timeline["recoverySec"] = str(round(took, 1))
        _drain_and_verify(ctx, target)
    scenario.__doc__ = f"SIGKILL the REAL {target} service {'during active charging' if when == 'charging' else 'during allocation'}, restore it, verify INV-1..9 from the databases."
    return scenario


def s_burst_restart(ctx: Ctx, d: float) -> None:
    """Restart the Kafka consumers of Allocation and Session (kill + restart each, one after the other) while a request burst is in flight."""
    ctx.start_traffic("burst")
    wait_for(lambda: len(ctx.sessions_of_run()) >= 1, 90, 0.5)
    for name in ("allocation", "session"):
        t = TARGETS[name]
        kill(ctx, t)
        time.sleep(min(4, d))
        restore(ctx, t)
        time.sleep(3)
    _drain_and_verify(ctx, "burst-restart")


def kafka_all(topic: str, raw: bool = False) -> list:
    from confluent_kafka import Consumer
    c = Consumer({"bootstrap.servers": "127.0.0.1:9092", "group.id": "chaos-read-" + uuid.uuid4().hex[:6], "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([topic])
    out, idle = [], time.time() + 6
    while time.time() < idle:
        m = c.poll(0.5)
        if m is None or m.error():
            continue
        idle = time.time() + 2.5
        out.append({"key": m.key(), "value": m.value()} if raw else json.loads(m.value()))
    c.close()
    return out


def wait_group_quiet(group: str) -> None:
    C.wait_group_drained(group, 45)


SCENARIOS = {
    "station-kill": (s_station_kill, 20, "process"), "metering-kill": (s_metering_kill, 20, "process"), "incident-kill": (s_incident_kill, 45, "process"),
    "kafka-pause": (s_kafka_pause, 20, "infra"), "duplicate-delivery": (s_duplicate_delivery, 10, "state-safe"), "out-of-order": (s_out_of_order, 0, "state-safe"),
    "consumer-resume": (s_consumer_resume, 0, "isolated"), "allocation-harness": (s_allocation_harness, 30, "external"),
    "allocation-kill": (s_real_kill("allocation", "allocating"), 20, "process"), "grid-kill": (s_real_kill("grid", "allocating"), 20, "process"),
    "session-kill": (s_real_kill("session", "charging"), 20, "process"), "burst-restart": (s_burst_restart, 8, "process"),
}


# ----------------------------------------------------------------------------- child process: isolated consumer used by consumer-resume
def child_consume(topic: str, group: str, out: str, commit_every: int, pause_after: int = 0) -> None:
    from confluent_kafka import Consumer
    c = Consumer({"bootstrap.servers": "127.0.0.1:9092", "group.id": group, "auto.offset.reset": "earliest", "enable.auto.commit": False})
    c.subscribe([topic])
    n = 0
    with open(out, "a", buffering=1) as f:
        while True:
            m = c.poll(0.5)
            if m is None or m.error():
                continue
            f.write(f"{int(m.value())} {m.partition()}\n")   # "process" the message
            n += 1
            if n % commit_every == 0:
                c.commit(asynchronous=False)                  # commit AFTER processing: at-least-once
            if pause_after and n == pause_after:
                while True:
                    time.sleep(1)  # parent kills this process after observing a deterministic mid-stream point


def cleanup_synthetic(result_path: str, confirm: bool, dry_run: bool) -> int:
    """Close only a synthetic session identified by a local out-of-order result, then resolve its test incident."""
    import httpx
    from confluent_kafka import Producer

    path = Path(result_path).resolve(strict=True)
    if not path.is_relative_to(RESULTS.resolve()) or not path.name.endswith("-out-of-order.json"):
        raise ValueError("result must be an out-of-order JSON under tests/chaos/results")
    evidence = json.loads(path.read_text(encoding="utf-8"))
    if evidence.get("scenario") != "out-of-order" or "STUB" not in evidence.get("environment", ""):
        raise ValueError("result must describe the isolated stub-backed out-of-order scenario")
    checks = [c for c in evidence["checks"] if c["name"] == "all 120 shuffled readings stored" and c["status"] == "PASS"]
    if len(checks) != 1:
        raise ValueError("result does not identify exactly one successful synthetic session")
    sid = str(uuid.UUID(ast.literal_eval(checks[0]["detail"])["sessionId"]))
    stub_pids = _matching_pids(r"tests[\\/]stubs[\\/]p1_stubs\.py")
    if not set(stub_pids).intersection(_listening_pids(8085)):
        raise RuntimeError("refusing: the Person 1 stub does not own port 8085")
    env = C.Env()
    session = env.get("session", f"/api/v1/sessions/{sid}")
    if session.status_code != 404:
        raise RuntimeError(f"refusing: session lookup returned {session.status_code}, not 404")
    readings = env.pages("metering", "/api/v1/metering/readings", sessionId=sid)
    chargers = {str(uuid.UUID(x["chargerId"])) for x in readings}
    if len(readings) != 120 or len(chargers) != 1:
        raise RuntimeError("refusing: readings do not match the 120-reading single-charger test")
    charger = chargers.pop()
    incidents = [i for i in env.pages("incident", "/api/v1/incidents", type="TELEMETRY_SILENT", subjectId=charger) if i["status"] != "RESOLVED"]
    print(f"PLAN: close synthetic session {sid}; resolve {len(incidents)} TELEMETRY_SILENT incident(s) for charger {charger}")
    if dry_run:
        return 0
    if not confirm:
        print("REFUSING: cleanup requires --confirm-destructive", file=sys.stderr)
        return 3
    event = json.loads((ROOT / "docs/contracts/events/examples/charging.cancelled.v1.example.json").read_text())
    now = ISO(NOW())
    event.update(eventId=str(uuid.uuid4()), aggregateId=sid, occurredAt=now)
    event["payload"].update(sessionId=sid, chargerId=charger, previousStatus="CHARGING", cancelledAt=now)
    producer = Producer({"bootstrap.servers": "127.0.0.1:9092", "enable.idempotence": True})
    producer.produce("gridpulse.session.events.v1", key=sid, value=json.dumps(event))
    if producer.flush(30):
        raise RuntimeError("synthetic cancellation was not delivered")
    for group in ("incident-recovery-service", "metering-service"):
        drained, _, detail = C.wait_group_drained(group, 120)
        if not drained:
            raise RuntimeError(f"{group} did not drain after cancellation: {detail}")
    for incident in incidents:
        response = env.http.post(env.urls["incident"] + f"/api/v1/incidents/{incident['incidentId']}/resolve")
        response.raise_for_status()
        print(f"resolved test incident {incident['incidentId']}: {response.json()['status']}")
    print("synthetic cancellation delivered and consumers drained")
    return 0


def cleanup_failed_synthetic(result_path: str, session_id: str, charger_id: str, confirm: bool, dry_run: bool) -> int:
    """Resolve an incident from a failed, already-finalized zero-reading test fixture, with independent guards."""
    path = Path(result_path).resolve(strict=True)
    if not path.is_relative_to(RESULTS.resolve()) or not path.name.endswith("-out-of-order.json"):
        raise ValueError("result must be an out-of-order JSON under tests/chaos/results")
    evidence = json.loads(path.read_text(encoding="utf-8"))
    if evidence.get("scenario") != "out-of-order" or evidence.get("passed") is not False or "STUB" not in evidence.get("environment", ""):
        raise ValueError("result must be a failed, stub-backed out-of-order scenario")
    sid, cid = str(uuid.UUID(session_id)), str(uuid.UUID(charger_id))
    if not set(_matching_pids(r"tests[\\/]stubs[\\/]p1_stubs\.py")).intersection(_listening_pids(8085)):
        raise RuntimeError("refusing: the Person 1 stub does not own port 8085")
    env = C.Env()
    if env.get("session", f"/api/v1/sessions/{sid}").status_code != 404 or env.get("station", f"/api/v1/chargers/{cid}").status_code != 404:
        raise RuntimeError("refusing: session or charger exists in an owner API")
    if env.pages("metering", "/api/v1/metering/readings", sessionId=sid):
        raise RuntimeError("refusing: fixture has readings; use the normal synthetic cleanup")
    # UUIDs above are canonicalized before inclusion. This query is read-only and restricted to the isolated Metering DB.
    sql = ("SELECT status,energy_requested_kwh,updated_at FROM session_meter_state "
           f"WHERE session_id='{sid}' AND charger_id='{cid}'")
    db = run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", "metering_db", "-A", "-t", "-F", "|", "-c", sql])
    fields = db.stdout.strip().split("|")
    start = datetime.fromisoformat(evidence["startedAt"].replace("Z", "+00:00"))
    end = datetime.fromisoformat(evidence["finishedAt"].replace("Z", "+00:00"))
    if db.returncode or len(fields) != 3 or fields[0] != "FINALIZED" or float(fields[1]) != 500.0:
        raise RuntimeError("refusing: no matching finalized 500-kWh synthetic Metering state")
    finalized = datetime.fromisoformat(fields[2].strip())
    if not start <= finalized <= end + timedelta(seconds=15):
        raise RuntimeError("refusing: fixture finalization falls outside the recorded test window")
    incidents = [i for i in env.pages("incident", "/api/v1/incidents", type="TELEMETRY_SILENT", subjectId=cid) if i["status"] != "RESOLVED"]
    if len(incidents) != 1 or not start <= datetime.fromisoformat(incidents[0]["openedAt"].replace("Z", "+00:00")) <= end:
        raise RuntimeError("refusing: expected one matching incident opened during this failed test")
    incident = incidents[0]
    print(f"PLAN: resolve test incident {incident['incidentId']} for finalized zero-reading fixture {sid}")
    if dry_run:
        return 0
    if not confirm:
        print("REFUSING: cleanup requires --confirm-destructive", file=sys.stderr)
        return 3
    response = env.http.post(env.urls["incident"] + f"/api/v1/incidents/{incident['incidentId']}/resolve")
    response.raise_for_status()
    print(f"resolved test incident {incident['incidentId']}: {response.json()['status']}")
    return 0


def main() -> int:
    if len(sys.argv) > 1 and sys.argv[1] == "--child-consume":
        child_consume(sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5]), int(sys.argv[6]) if len(sys.argv) > 6 else 0)
        return 0
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list")
    cleanup = sub.add_parser("cleanup-synthetic", help="close a documented out-of-order synthetic session and its test incident")
    cleanup.add_argument("result")
    cleanup.add_argument("--confirm-destructive", action="store_true")
    cleanup.add_argument("--dry-run", action="store_true")
    failed_cleanup = sub.add_parser("cleanup-failed-synthetic", help="resolve the incident of a proven finalized failed-test fixture")
    failed_cleanup.add_argument("result")
    failed_cleanup.add_argument("--session-id", required=True)
    failed_cleanup.add_argument("--charger-id", required=True)
    failed_cleanup.add_argument("--confirm-destructive", action="store_true")
    failed_cleanup.add_argument("--dry-run", action="store_true")
    r = sub.add_parser("run")
    r.add_argument("scenario", choices=sorted(SCENARIOS))
    r.add_argument("--duration-sec", type=float, help="how long the fault lasts (scenario default otherwise)")
    r.add_argument("--confirm-destructive", action="store_true", help="REQUIRED for any scenario that kills or pauses something")
    r.add_argument("--allow-infra", action="store_true", help="additionally REQUIRED for container faults (kafka-pause)")
    r.add_argument("--dry-run", action="store_true")
    r.add_argument("--p1-real", action="store_true", help="Person 1 services are the real implementations, not stubs (changes what the report says was verified)")
    r.add_argument("--grafana-annotations", action="store_true", help="write local Grafana timeline annotations; requires GRAFANA_ADMIN_PASSWORD environment variable")
    r.add_argument("--restart-cmd", help="allocation-harness: shell command that restarts the Allocation Service")
    a = ap.parse_args()
    if a.cmd == "cleanup-synthetic":
        return cleanup_synthetic(a.result, a.confirm_destructive, a.dry_run)
    if a.cmd == "cleanup-failed-synthetic":
        return cleanup_failed_synthetic(a.result, a.session_id, a.charger_id, a.confirm_destructive, a.dry_run)
    if a.cmd == "list":
        for k, (_, d, kind) in SCENARIOS.items():
            print(f"{k:20s} default {d:>3.0f}s  kind={kind:10s} {SCENARIOS[k][0].__doc__.strip().splitlines()[0]}")
        return 0
    fn, default_d, kind = SCENARIOS[a.scenario]
    d = a.duration_sec if a.duration_sec is not None else default_d
    destructive = kind in ("process", "infra", "external")
    plan = {"station-kill": ["hard-kill the process owning :8082 that runs services/station-service/target/station-service-*.jar", "restart via scripts/p2-up.sh --fast"],
            "metering-kill": ["hard-kill the process owning :8086 (metering-service jar)", "restart via scripts/p2-up.sh --fast"],
            "incident-kill": ["hard-kill the process owning :8087 (incident-recovery-service jar)", "restart via scripts/p2-up.sh --fast"],
            "kafka-pause": [f"docker pause {TARGETS['kafka'].container} for {d:.0f}s, then docker unpause (reversible)", "register vehicles through the public API meanwhile"],
            "duplicate-delivery": ["re-publish retained events (same eventIds) x3 to the SAME topics (non-destructive, idempotency test)"],
            "out-of-order": ["publish shuffled telemetry for a NEW random session + stale station events for a NEW random station"],
            "consumer-resume": ["create an ISOLATED topic gridpulse.chaos.<id> and group chaos-<id>, crash and restart a child consumer, delete both"],
            "allocation-harness": ["(Person 1's service) hard-kill the process owning :8084, restore with --restart-cmd"],
            "allocation-kill": ["hard-kill the process owning :8084 (allocation-service jar) during allocation, restore via scripts/stack-up.sh", "needs --p1-real"],
            "grid-kill": ["hard-kill the process owning :8083 (grid-capacity-service jar) during reservations, restore via scripts/stack-up.sh", "needs --p1-real"],
            "session-kill": ["hard-kill the process owning :8085 (charging-session-service jar) during active sessions, restore via scripts/stack-up.sh", "needs --p1-real"],
            "burst-restart": ["kill+restart Allocation, then Session (their Kafka consumers) during a request burst", "needs --p1-real"]}[a.scenario]
    banner(plan)
    if a.dry_run:
        return 0
    if destructive and not a.confirm_destructive:
        print("\nREFUSING: this scenario is destructive. Re-run with --confirm-destructive (isolated local stack only).", file=sys.stderr)
        return 3
    if kind == "infra" and not a.allow_infra:
        print("\nREFUSING: container-level fault needs --allow-infra as well.", file=sys.stderr)
        return 3
    if a.scenario in ("allocation-kill", "grid-kill", "session-kill", "burst-restart") and not a.p1_real:
        print("\nREFUSING: this scenario targets the REAL Person 1 services; pass --p1-real.", file=sys.stderr)
        return 3
    ctx = Ctx(a.scenario, a)
    print(f"\nRUN {a.scenario} (p1={'real' if a.p1_real else 'STUB'}) -> {ctx.out_dir}")
    ctx.mark("start")
    error = None
    try:
        fn(ctx, d)
    except Exception as e:  # noqa: BLE001
        error = f"{type(e).__name__}: {e}"
        ctx.check("scenario ran to completion", False, error)
    finally:
        if ctx.traffic and ctx.traffic.poll() is None:
            ctx.traffic.kill()
        # Safety net: whatever happened, make sure everything we may have broken is back.
        if kind == "infra":
            run(["docker", "unpause", TARGETS["kafka"].container])
        if kind == "process" and not a.scenario.startswith("allocation-h"):
            for tn in (("station", "metering", "incident", "vehicle") + (("grid", "allocation", "session") if a.p1_real else ())):
                if not healthy(TARGETS[tn]):
                    restore(ctx, TARGETS[tn])
    ctx.mark("end")
    res = {"scenario": a.scenario, "startedAt": ctx.timeline["start"], "finishedAt": ctx.timeline["end"], "faultDurationSec": d,
           "environment": "isolated local stack: Person 2 services + " + ("Person 1 STUBS" if not a.p1_real else "Person 1 REAL services"),
           "passed": all(r.status != "FAIL" for r in ctx.results) and not error, "timeline": ctx.timeline, "metrics": ctx.metrics, "notes": ctx.notes, "error": error,
           **C.summarize(ctx.results)}
    (RESULTS / f"{ctx.out_dir.name}.json").write_text(json.dumps(res, indent=2), encoding="utf-8")
    n = lambda s: sum(r.status == s for r in ctx.results)
    print(f"\n{'PASSED' if res['passed'] else 'FAILED'}: {a.scenario} - passed {n('PASS')}, failed {n('FAIL')}, pending {n('PENDING')} -> {RESULTS / (ctx.out_dir.name + '.json')}")
    return 0 if res["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
