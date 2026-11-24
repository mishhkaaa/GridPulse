#!/usr/bin/env python3
"""Open-loop load driver for the REAL stack through the API gateway (final-completion phase 6: load, spike and stress experiments).

Why Python and not k6: k6 is not installed on the target machine and the project's other tooling (simulator, chaos, checks) is Python; the driver is
open-loop (requests are issued on a schedule regardless of response time, so latency is not hidden by coordinated omission).

Workload = the core transaction: POST /api/v1/sessions (Idempotency-Key, durable accept, INV-7), followed by the asynchronous pipeline
charging.requested -> Allocation -> Grid reserve + Station claim -> allocation.created -> Session confirm -> CHARGING. Each request uses its own
vehicle (INV-6 allows one open session per vehicle), so a fixture of vehicles, stations and one large feeder is created first.

    python tests/performance/load.py fixture --vehicles 500 --stations 25 --chargers 4 --feeder-kw 5000
    python tests/performance/load.py load   --steps 2,4,8,12 --step-sec 45
    python tests/performance/load.py spike  --base 2 --peak 20 --base-sec 30 --peak-sec 20 --recover-sec 90
    python tests/performance/load.py stress --start 4 --step 4 --step-sec 40 --max-rate 60 --slo-p95-ms 1000
    python tests/performance/load.py cleanup

Output: tests/performance/results/<experiment>-<UTC>/ with summary.json (measurements + environment), samples.csv (resource/Kafka samples every 5 s),
steps.csv and PNG plots. Nothing here invents numbers: every figure is computed from responses and Prometheus samples collected during the run.
"""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import argparse
import asyncio
import csv
import json
import os
import math
import platform
import random
import statistics
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

ROOT = Path(__file__).resolve().parents[2]
RESULTS = ROOT / "tests/performance/results"
FIXTURE = RESULTS / "fixture.json"
GW = "http://127.0.0.1:8080"
PROM = "http://127.0.0.1:9090"
UTC = lambda: datetime.now(timezone.utc)  # noqa: E731
STAMP = lambda: UTC().strftime("%Y%m%dT%H%M%SZ")  # noqa: E731

SAMPLE_QUERIES = {
    "cpu": "avg by (service) (process_cpu_usage)",
    "heapMb": 'sum by (service) (jvm_memory_used_bytes{area="heap"}) / 1048576',
    "lag": "max by (service) (kafka_consumer_fetch_manager_records_lag_max)",
    "outbox": "sum by (service) (gridpulse_outbox_pending)",
    "hikariActive": "sum by (service) (hikaricp_connections_active)",
    "hikariPending": "sum by (service) (hikaricp_connections_pending)",
    "allocQueue": "sum(gridpulse_allocation_queue_size)",
    "gw5xx": 'sum(rate(spring_cloud_gateway_requests_seconds_count{outcome="SERVER_ERROR"}[30s]))',
    "systemCpu": "avg(system_cpu_usage)",
}


# ----------------------------------------------------------------------------------------------------------------- fixture
def api_post(c: httpx.Client, path: str, body: dict) -> dict:
    r = c.post(GW + path, json=body, headers={"Idempotency-Key": str(uuid.uuid4())})
    r.raise_for_status()
    return r.json()


WARM_VEHICLES = 60   # the last N vehicles of the fixture are reserved for the (unmeasured) warm-up


PRESETS = {   # vehicles, stations, chargers per station, feeder kW  (small = functional smoke, medium = load/spike, high = stress/soak)
    "small": (20, 3, 2, 500.0),
    "medium": (300, 15, 4, 5000.0),
    "high": (3000, 25, 4, 20000.0),
}


def cmd_fixture(a) -> int:
    """Deterministic fixture: names and attributes derive from --seed only (same seed + preset = the same fixture content)."""
    RESULTS.mkdir(parents=True, exist_ok=True)
    nv, ns, nc, kw = PRESETS[a.preset] if a.preset else (a.vehicles, a.stations, a.chargers, a.feeder_kw)
    rng = random.Random(a.seed)
    tag = f"S{a.seed}"
    c = httpx.Client(auth=GatewayAuth(), timeout=60.0)
    feeder = api_post(c, "/api/v1/feeders", {"name": f"Perf Feeder {tag}", "capacityKw": kw})
    stations = []
    for i in range(ns):
        st = api_post(c, "/api/v1/stations", {"name": f"Perf Station {tag}-{i:02d}", "feederId": feeder["feederId"],
                                              "chargers": [{"maxPowerKw": 22 if j % 2 == 0 else 11, "connectorType": "CCS2" if j % 2 == 0 else "TYPE2"} for j in range(nc)]})
        c.post(f"{GW}/api/v1/stations/{st['stationId']}/heartbeat")
        stations.append(st["stationId"])
    vehicles = []
    for i in range(nv):
        battery = rng.choice([40, 50, 60, 75, 82])
        v = api_post(c, "/api/v1/vehicles", {"registrationNumber": f"PF-{tag}-{i:04d}", "batteryCapacityKwh": battery, "maxChargePowerKw": 11 if rng.random() < 0.7 else 22,
                                             "connectorType": "CCS2" if i % 2 == 0 else "TYPE2", "priorityClass": rng.choices(["STANDARD", "PRIORITY", "EMERGENCY"], [0.9, 0.08, 0.02])[0]})
        vehicles.append(v["vehicleId"])
        if i % 100 == 99:
            time.sleep(1.5)   # stay below the gateway's per-client rate limit
    FIXTURE.write_text(json.dumps({"tag": tag, "seed": a.seed, "preset": a.preset, "createdAt": UTC().isoformat(), "feederId": feeder["feederId"], "stations": stations, "vehicles": vehicles,
                                   "chargers": ns * nc, "feederKw": kw}, indent=2))
    print(f"fixture {tag} ({a.preset or 'custom'}): {len(vehicles)} vehicles, {len(stations)} stations x {nc} chargers, feeder {kw} kW -> {FIXTURE}")
    time.sleep(8)   # read models (Allocation) learn the new entities from events
    return 0


def load_fixture() -> dict:
    if not FIXTURE.exists():
        raise SystemExit("no fixture: run  python tests/performance/load.py fixture  first")
    return json.loads(FIXTURE.read_text())


# ----------------------------------------------------------------------------------------------------------------- sampling
class Sampler(threading.Thread):
    """Every `interval` s: one Prometheus instant query per metric family, flattened to rows. Runs beside the load, never touches the services."""

    def __init__(self, interval: float = 5.0):
        super().__init__(daemon=True)
        self.interval = interval
        self.rows: list[dict] = []
        self.stop_flag = threading.Event()
        self.t0 = time.time()

    def run(self) -> None:
        c = httpx.Client(auth=GatewayAuth(), timeout=10.0)
        while not self.stop_flag.is_set():
            t = time.time() - self.t0
            row: dict = {"t": round(t, 1)}
            for key, q in SAMPLE_QUERIES.items():
                try:
                    res = c.get(PROM + "/api/v1/query", params={"query": q}).json()["data"]["result"]
                    for r in res:
                        v = float(r["value"][1])
                        if math.isfinite(v):
                            row[f"{key}.{r['metric'].get('service', 'all').replace('-service', '')}"] = round(v, 4)
                except Exception:  # noqa: BLE001 - a missed sample is a gap, never a failure of the experiment
                    pass
            self.rows.append(row)
            self.stop_flag.wait(self.interval)

    def stop(self) -> list[dict]:
        self.stop_flag.set()
        self.join(timeout=15)
        return self.rows


class Heartbeats(threading.Thread):
    """Stations only count as ONLINE while heartbeats arrive (that is the system's own failure detector); the driver plays the role of the stations."""

    def __init__(self, stations: list[str]):
        super().__init__(daemon=True)
        self.stations = stations
        self.stop_flag = threading.Event()

    def run(self) -> None:
        c = httpx.Client(auth=GatewayAuth(), timeout=10.0)
        while not self.stop_flag.is_set():
            for s in self.stations:
                try:
                    c.post(f"{GW}/api/v1/stations/{s}/heartbeat")
                except Exception:  # noqa: BLE001
                    pass
            self.stop_flag.wait(2.0)

    def stop(self) -> None:
        self.stop_flag.set()


# ----------------------------------------------------------------------------------------------------------------- one load step
class Step:
    def __init__(self, name: str, rate: float, seconds: float):
        self.name, self.rate, self.seconds = name, rate, seconds
        self.lat_ms: list[float] = []
        self.codes: dict[str, int] = {}
        self.sessions: list[str] = []
        self.started = 0.0
        self.ended = 0.0
        self.issued = 0

    def summary(self) -> dict:
        n = len(self.lat_ms)
        pct = lambda p: (sorted(self.lat_ms)[min(n - 1, int(p * n))] if n else None)  # noqa: E731
        ok = self.codes.get("202", 0)
        bad = self.issued - ok
        return {"step": self.name, "offeredRps": self.rate, "seconds": self.seconds, "issued": self.issued, "accepted202": ok, "failed": bad, "errorRate": round(bad / self.issued, 4) if self.issued else None,
                "achievedRps": round(ok / max(self.ended - self.started, 1e-9), 2), "p50ms": pct(0.5), "p95ms": pct(0.95), "p99ms": pct(0.99), "maxMs": max(self.lat_ms) if n else None,
                "codes": self.codes, "startedAt": self.started, "endedAt": self.ended}


async def run_step(client: httpx.AsyncClient, fx: dict, pool: list[str], step: Step, ceiling_ms: float = 30000) -> None:
    """Open loop: request i is issued at start + i/rate no matter how slow earlier ones are."""
    step.started = time.time()
    interval = 1.0 / step.rate
    n_total = int(step.rate * step.seconds)
    tasks: list[asyncio.Task] = []
    departure = (UTC() + timedelta(hours=3)).strftime("%Y-%m-%dT%H:%M:%SZ")

    async def one(vehicle: str) -> None:
        body = {"vehicleId": vehicle, "initialSocPercent": 60, "targetSocPercent": 80, "departureAt": departure}
        t0 = time.perf_counter()
        try:
            r = await client.post(GW + "/api/v1/sessions", json=body, headers={"Idempotency-Key": str(uuid.uuid4())}, timeout=ceiling_ms / 1000)
            code = str(r.status_code)
            if r.status_code == 202:
                step.sessions.append(r.json()["sessionId"])
        except httpx.TimeoutException:
            code = "timeout"
        except httpx.HTTPError:
            code = "error"
        step.lat_ms.append((time.perf_counter() - t0) * 1000.0)
        step.codes[code] = step.codes.get(code, 0) + 1

    t_begin = time.perf_counter()
    for i in range(n_total):
        if not pool:
            print(f"   fixture exhausted after {i} requests (needs more vehicles)")
            break
        delay = t_begin + i * interval - time.perf_counter()
        if delay > 0:
            await asyncio.sleep(delay)
        step.issued += 1
        tasks.append(asyncio.create_task(one(pool.pop())))
    await asyncio.gather(*tasks)
    step.ended = time.time()


async def run_plan(fx: dict, plan: list[tuple[str, float, float]], stop_when=None) -> list[Step]:
    pool = list(fx["vehicles"])
    random.Random(7).shuffle(pool)
    steps: list[Step] = []
    limits = httpx.Limits(max_connections=400, max_keepalive_connections=100)
    async with httpx.AsyncClient(auth=GatewayAuth(), limits=limits) as client:
        for name, rate, secs in plan:
            st = Step(name, rate, secs)
            print(f"-- {name}: {rate:g} req/s for {secs:g}s", flush=True)
            await run_step(client, fx, pool, st)
            s = st.summary()
            print(f"   accepted {s['accepted202']}/{s['issued']}  achieved {s['achievedRps']} rps  p50 {s['p50ms'] and round(s['p50ms'])} ms  p95 {s['p95ms'] and round(s['p95ms'])} ms  p99 {s['p99ms'] and round(s['p99ms'])} ms  errors {s['errorRate']}  codes {s['codes']}", flush=True)
            steps.append(st)
            if stop_when and stop_when(st):
                print("   stop condition reached")
                break
    return steps


# ----------------------------------------------------------------------------------------------------------------- analysis
def environment() -> dict:
    mem = None
    try:
        out = subprocess.run(["powershell", "-NoProfile", "-Command", "(Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory/1GB; (Get-CimInstance Win32_Processor).Name; (Get-CimInstance Win32_Processor).NumberOfLogicalProcessors"],
                             capture_output=True, text=True, timeout=30).stdout.split("\n")
        mem = {"ramGb": round(float(out[0]), 1), "cpu": out[1].strip(), "logicalCpus": int(out[2])}
    except Exception:  # noqa: BLE001
        pass
    return {"os": platform.platform(), "python": platform.python_version(), "machine": mem, "note": "ALL seven services, the gateway, PostgreSQL, Kafka, Redis, Prometheus, Tempo, Grafana and the load driver share ONE laptop; "
            "JVMs run with -Xmx384m. Numbers describe this environment, not a production deployment."}


def session_timings(c: httpx.Client, ids: list[str]) -> dict[str, float]:
    """time-to-CHARGING (s) per accepted session: startedAt - createdAt from the Session service (authoritative timestamps)."""
    out: dict[str, float] = {}
    wanted = set(ids)
    page = 0
    while True:
        r = c.get(f"{GW}/api/v1/sessions", params={"page": page, "size": 200}).json()
        for s in r["items"]:
            if s["sessionId"] in wanted and s.get("startedAt"):
                out[s["sessionId"]] = (datetime.fromisoformat(s["startedAt"].replace("Z", "+00:00")) - datetime.fromisoformat(s["createdAt"].replace("Z", "+00:00"))).total_seconds()
        page += 1
        if page >= r.get("totalPages", 0):
            return out


def final_state(c: httpx.Client, ids: list[str]) -> dict[str, int]:
    counts: dict[str, int] = {}
    wanted = set(ids)
    page = 0
    while True:
        r = c.get(f"{GW}/api/v1/sessions", params={"page": page, "size": 200}).json()
        for s in r["items"]:
            if s["sessionId"] in wanted:
                counts[s["status"]] = counts.get(s["status"], 0) + 1
        page += 1
        if page >= r["totalPages"]:
            return counts


def lag_total() -> int | None:
    try:
        r = httpx.get(PROM + "/api/v1/query", params={"query": "sum(kafka_consumer_fetch_manager_records_lag_max)"}, timeout=10).json()["data"]["result"]
        return int(float(r[0]["value"][1])) if r else None
    except Exception:  # noqa: BLE001
        return None


def drain_seconds(timeout: float = 180) -> float | None:
    """Seconds until consumer lag is back to ~0 (the pipeline has caught up); None if it did not within `timeout`."""
    t0 = time.time()
    while time.time() - t0 < timeout:
        lag = lag_total()
        if lag is not None and lag <= 1:
            return round(time.time() - t0, 1)
        time.sleep(3)
    return None


def write_outputs(kind: str, params: dict, steps: list[Step], samples: list[dict], extra: dict, fx: dict) -> Path:
    out = RESULTS / f"{kind}-{STAMP()}"
    out.mkdir(parents=True, exist_ok=True)
    summaries = [s.summary() for s in steps]
    with open(out / "steps.csv", "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=[k for k in summaries[0] if k != "codes"] if summaries else ["step"])
        w.writeheader()
        for s in summaries:
            w.writerow({k: v for k, v in s.items() if k != "codes"})
    cols = sorted({k for r in samples for k in r})
    with open(out / "samples.csv", "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=cols)
        w.writeheader()
        w.writerows(samples)
    (out / "summary.json").write_text(json.dumps({"experiment": kind, "finishedAt": UTC().isoformat(), "params": params, "environment": environment(), "fixture": {k: fx[k] for k in ("tag", "chargers", "feederKw")} | {"vehicles": len(fx["vehicles"])},
                                                  "steps": summaries, **extra}, indent=2))
    try:
        plot(out, summaries, samples, kind)
    except Exception as e:  # noqa: BLE001
        print("plotting failed:", e)
    print("results:", out)
    return out


def plot(out: Path, steps: list[dict], samples: list[dict], kind: str) -> None:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    fig, ax = plt.subplots(1, 2, figsize=(12, 4))
    x = [s["offeredRps"] for s in steps]
    ax[0].plot(x, [s["p50ms"] for s in steps], "o-", label="p50")
    ax[0].plot(x, [s["p95ms"] for s in steps], "s-", label="p95")
    ax[0].plot(x, [s["p99ms"] for s in steps], "^-", label="p99")
    ax[0].set_xlabel("offered rate (req/s)")
    ax[0].set_ylabel("POST /sessions latency (ms)")
    ax[0].set_yscale("log")
    ax[0].legend()
    ax[0].set_title(f"{kind}: latency vs offered load")
    ax[1].plot(x, x, "k--", label="offered")
    ax[1].plot(x, [s["achievedRps"] for s in steps], "o-", label="accepted (202)")
    ax[1].set_xlabel("offered rate (req/s)")
    ax[1].set_ylabel("req/s")
    ax[1].legend()
    ax[1].set_title("throughput")
    fig.tight_layout()
    fig.savefig(out / "latency_throughput.png", dpi=110)
    plt.close(fig)
    if samples:
        fig, ax = plt.subplots(1, 3, figsize=(16, 4))
        ts = [r["t"] for r in samples]
        for col, a, title in (("cpu.", ax[0], "CPU utilisation (process)"), ("lag.", ax[1], "Kafka consumer lag (records)"), ("outbox.", ax[2], "Outbox backlog")):
            for c in sorted({k for r in samples for k in r if k.startswith(col)}):
                ys = [r.get(c) for r in samples]
                if any(v for v in ys if v):
                    a.plot(ts, [v if v is not None else float("nan") for v in ys], label=c.split(".", 1)[1])
            a.set_title(title)
            a.set_xlabel("seconds since start")
            a.legend(fontsize=7)
        fig.tight_layout()
        fig.savefig(out / "resources.png", dpi=110)
        plt.close(fig)


def peak(samples: list[dict], prefix: str) -> dict:
    cols = sorted({k for r in samples for k in r if k.startswith(prefix)})
    return {c.split(".", 1)[1]: max((r.get(c) or 0) for r in samples) for c in cols}


def psql(sql: str, db: str = "session_db") -> str:
    r = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db, "-Atc", sql], capture_output=True, text=True, timeout=120)
    if r.returncode != 0:
        raise RuntimeError(r.stderr[:200])
    return r.stdout.strip()


def collect_extra(fx: dict, steps: list[Step], samples: list[dict]) -> dict:
    """Outcome of the asynchronous pipeline, read from the authoritative Session database for the sessions created during the experiment
    (time window, this driver is the only client). The list API is not used: with thousands of rows it times out, which is itself a finding."""
    t0 = datetime.fromtimestamp(min(s.started for s in steps), timezone.utc).isoformat()
    t1 = datetime.fromtimestamp(max(s.ended for s in steps), timezone.utc).isoformat()
    where = f"created_at between '{t0}' and '{t1}'"
    states = {r.split("|")[0]: int(r.split("|")[1]) for r in psql(f"select status, count(*) from charging_sessions where {where} group by 1").splitlines() if r}
    ttc = psql(f"select count(*), percentile_cont(0.5) within group (order by extract(epoch from started_at - created_at)), percentile_cont(0.95) within group (order by extract(epoch from started_at - created_at)), "
               f"percentile_cont(0.99) within group (order by extract(epoch from started_at - created_at)), max(extract(epoch from started_at - created_at)) from charging_sessions where {where} and started_at is not null").split("|")
    n, p50, p95, p99, mx = (float(x) if x else None for x in ttc)
    rnd = lambda v: round(v, 2) if v is not None else None  # noqa: E731
    secs = max(1.0, max(s.ended for s in steps) - min(s.started for s in steps))
    dec = {r.split("|")[0]: int(r.split("|")[1]) for r in psql(f"select outcome, count(*) from allocation_decisions where decided_at between '{t0}' and now() group by 1", "allocation_db").splitlines() if r}
    completed = int(psql(f"select count(*) from charging_sessions where {where} and status = 'COMPLETED'") or 0)
    stages = {"windowSec": round(secs, 1),
              "1_httpRequestsIssuedPerSec": round(sum(s.issued for s in steps) / secs, 2),
              "2_httpAcknowledged202PerSec": round(sum(len(s.sessions) for s in steps) / secs, 2),
              "3_allocationDecisionsPerSec": round(sum(dec.values()) / secs, 2), "3_allocationDecisionsByOutcome": dec,
              "4_sessionsAdmittedToChargingPerSec": round(int(n or 0) / secs, 3),
              "5_sessionsCompletedPerSec": round(completed / secs, 3), "5_sessionsCompleted": completed}
    return {"stages": stages, "sessionsAccepted": sum(len(s.sessions) for s in steps), "reachedCharging": int(n or 0), "timeToChargingSec": {"p50": rnd(p50), "p95": rnd(p95), "p99": rnd(p99), "max": rnd(mx)},
            "finalStates": states, "peakCpu": peak(samples, "cpu."), "peakLag": peak(samples, "lag."), "peakOutbox": peak(samples, "outbox."), "peakHikariActive": peak(samples, "hikariActive."),
            "peakHikariPending": peak(samples, "hikariPending."), "peakAllocQueue": max((r.get("allocQueue.all") or 0) for r in samples) if samples else None}


def split_fixture(fx: dict) -> tuple[dict, dict]:
    """(measurement fixture, warm-up fixture): disjoint vehicle sets."""
    return {**fx, "vehicles": fx["vehicles"][:-WARM_VEHICLES]}, {**fx, "vehicles": fx["vehicles"][-WARM_VEHICLES:]}


def common(fx: dict, run_fn, kind: str, params: dict, post_wait: float, warmup_sec: float = 0.0, warm_fx: dict | None = None) -> Path:
    hb = Heartbeats(fx["stations"])
    hb.start()
    sampler = Sampler()
    sampler.start()
    try:
        if warmup_sec > 0 and warm_fx:
            print(f"-- warm-up: 2 req/s for {warmup_sec:g}s (not measured)", flush=True)
            asyncio.run(run_plan(warm_fx, [("warmup", 2.0, warmup_sec)]))
            time.sleep(5)
        steps = run_fn()
        time.sleep(post_wait)
        drain = drain_seconds()
    finally:
        samples = sampler.stop()
        hb.stop()
    extra = collect_extra(fx, steps, samples)
    extra["kafkaDrainAfterLoadSec"] = drain
    return write_outputs(kind, params, steps, samples, extra, fx)


# ----------------------------------------------------------------------------------------------------------------- experiments
def cmd_load(a) -> int:
    fx_all = load_fixture()
    fx, warm = split_fixture(fx_all)
    rates = [float(x) for x in a.steps.split(",")]
    plan = [(f"load-{r:g}rps", r, a.step_sec) for r in rates]
    common(fx_all, lambda: asyncio.run(run_plan(fx, plan)), "load", {"rates": rates, "stepSec": a.step_sec, "warmupSec": a.warmup_sec, "label": a.label}, post_wait=10, warmup_sec=a.warmup_sec, warm_fx=warm)
    return 0


def cmd_spike(a) -> int:
    fx_all = load_fixture()
    fx, warm = split_fixture(fx_all)
    plan = [("base", a.base, a.base_sec), ("SPIKE", a.peak, a.peak_sec), ("recovery", a.base, a.recover_sec)]
    out = common(fx_all, lambda: asyncio.run(run_plan(fx, plan)), "spike", {"base": a.base, "peak": a.peak, "baseSec": a.base_sec, "peakSec": a.peak_sec, "recoverSec": a.recover_sec, "warmupSec": a.warmup_sec,
                                                                          "factor": a.peak / a.base, "label": a.label}, post_wait=5, warmup_sec=a.warmup_sec, warm_fx=warm)
    # recovery duration: first sample after the spike ended at which lag and outbox are back to the pre-spike level
    s = json.loads((out / "summary.json").read_text())
    rows = list(csv.DictReader(open(out / "samples.csv")))
    t_spike_end = next(st["endedAt"] for st in s["steps"] if st["step"] == "SPIKE") - next(st["startedAt"] for st in s["steps"] if st["step"] == "base")
    lag_cols = [c for c in rows[0] if c.startswith("lag.")] if rows else []
    rec = None
    for r in rows:
        if float(r["t"]) >= t_spike_end and all((float(r[c]) if r.get(c) not in (None, "") else 0) <= 1 for c in lag_cols):
            rec = round(float(r["t"]) - t_spike_end, 1)
            break
    s["spikeRecoverySecAfterPeak"] = rec
    (out / "summary.json").write_text(json.dumps(s, indent=2))
    print("lag back to ~0 after the spike ended:", rec, "s")
    return 0


def cmd_stress(a) -> int:
    fx_all = load_fixture()
    fx, warm = split_fixture(fx_all)
    rates, r = [], a.start
    while r <= a.max_rate:
        rates.append(r)
        r += a.step
    plan = [(f"stress-{x:g}rps", x, a.step_sec) for x in rates]
    violated = {"n": 0}

    def stop_when(st: Step) -> bool:
        s = st.summary()
        bad = (s["p95ms"] or 0) > a.slo_p95_ms or (s["errorRate"] or 0) > a.slo_error_rate
        violated["n"] = violated["n"] + 1 if bad else 0
        return violated["n"] >= 2

    out = common(fx_all, lambda: asyncio.run(run_plan(fx, plan, stop_when)), "stress", {"rates": rates, "stepSec": a.step_sec, "sloP95Ms": a.slo_p95_ms, "sloErrorRate": a.slo_error_rate, "warmupSec": a.warmup_sec, "label": a.label},
                 post_wait=10, warmup_sec=a.warmup_sec, warm_fx=warm)
    s = json.loads((out / "summary.json").read_text())
    ok_step = lambda st: st["p95ms"] is not None and st["p95ms"] <= a.slo_p95_ms and st["errorRate"] is not None and st["errorRate"] <= a.slo_error_rate  # noqa: E731
    sustainable = [st for st in s["steps"] if ok_step(st)]
    s["maxSustainableOfferedRps"] = max((st["offeredRps"] for st in sustainable), default=None)
    first_bad = next((st for st in s["steps"] if not ok_step(st)), None)
    s["sloReached"] = first_bad is not None   # False = the SLO was never violated: the sweep did not find the limit
    s["firstSloViolation"] = {"step": first_bad["step"], "p95ms": first_bad["p95ms"], "errorRate": first_bad["errorRate"]} if first_bad else None
    (out / "summary.json").write_text(json.dumps(s, indent=2))
    print("max sustainable offered rate:", s["maxSustainableOfferedRps"], "req/s; first SLO violation:", s["firstSloViolation"])
    return 0


def cmd_cleanup(a) -> int:
    """Cancel every open session of the fixture's vehicles (releases chargers and reservations). Bounded concurrency."""
    fx = load_fixture()
    c = httpx.Client(auth=GatewayAuth(), timeout=60.0)
    vehicles = set(fx["vehicles"])
    open_ids, page = [], 0
    while True:
        r = c.get(f"{GW}/api/v1/sessions", params={"activeOnly": "true", "page": page, "size": 200}).json()
        open_ids += [s["sessionId"] for s in r["items"] if s["vehicleId"] in vehicles]
        page += 1
        if page >= r["totalPages"]:
            break
    print(f"cancelling {len(open_ids)} open fixture sessions")
    for i, sid in enumerate(open_ids):
        c.post(f"{GW}/api/v1/sessions/{sid}/cancel", json={"reason": "OPERATOR"})
        if i % 50 == 49:
            time.sleep(1.0)
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    f = sub.add_parser("fixture")
    f.add_argument("--preset", choices=sorted(PRESETS), help="small | medium | high (overrides --vehicles/--stations/--chargers/--feeder-kw)")
    f.add_argument("--seed", type=int, default=1)
    f.add_argument("--vehicles", type=int, default=500)
    f.add_argument("--stations", type=int, default=25)
    f.add_argument("--chargers", type=int, default=4)
    f.add_argument("--feeder-kw", type=float, default=5000)
    ld = sub.add_parser("load")
    ld.add_argument("--steps", default="2,4,8,12")
    ld.add_argument("--step-sec", type=float, default=45)
    ld.add_argument("--warmup-sec", type=float, default=15)
    ld.add_argument("--label", default="")
    sp = sub.add_parser("spike")
    sp.add_argument("--base", type=float, default=2)
    sp.add_argument("--peak", type=float, default=20)
    sp.add_argument("--base-sec", type=float, default=30)
    sp.add_argument("--peak-sec", type=float, default=20)
    sp.add_argument("--recover-sec", type=float, default=90)
    sp.add_argument("--warmup-sec", type=float, default=15)
    sp.add_argument("--label", default="")
    st = sub.add_parser("stress")
    st.add_argument("--start", type=float, default=4)
    st.add_argument("--step", type=float, default=4)
    st.add_argument("--max-rate", type=float, default=60)
    st.add_argument("--step-sec", type=float, default=40)
    st.add_argument("--slo-p95-ms", type=float, default=1000)
    st.add_argument("--slo-error-rate", type=float, default=0.01)
    st.add_argument("--warmup-sec", type=float, default=15)
    st.add_argument("--label", default="")
    sub.add_parser("cleanup")
    a = ap.parse_args()
    return {"fixture": cmd_fixture, "load": cmd_load, "spike": cmd_spike, "stress": cmd_stress, "cleanup": cmd_cleanup}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
