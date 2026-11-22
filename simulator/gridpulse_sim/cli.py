"""Command line: gridpulse-sim validate|plan|run|load  (python -m gridpulse_sim ...)."""
from __future__ import annotations

import argparse
import json
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

from . import scenario
from .api import Api, Metrics
from .clock import SimClock, iso
from .plan import build_plan


def _cmd_validate(args) -> int:
    try:
        scenario.load(args.scenario)
    except scenario.ScenarioError as e:
        print(e, file=sys.stderr)
        return 2
    print("OK")
    return 0


def _apply_overrides(scn: dict, args) -> dict:
    if getattr(args, "seed", None) is not None:
        scn["seed"] = args.seed
    if getattr(args, "speed", None) is not None:
        scn["speed"] = args.speed
    return scn


def _cmd_plan(args) -> int:
    try:
        scn = _apply_overrides(scenario.load(args.scenario), args)
    except scenario.ScenarioError as e:
        print(e, file=sys.stderr)
        return 2
    plan = build_plan(scn)
    kinds: dict[str, int] = {}
    for a in plan.actions:
        kinds[a.kind] = kinds.get(a.kind, 0) + 1
    print(json.dumps({"scenario": scn["name"], "seed": scn["seed"], "actions": len(plan.actions), "byKind": dict(sorted(kinds.items())),
                      "skippedNoFreeVehicle": plan.skipped_no_vehicle, "scenarioSha256": scenario.canonical_sha256(scn), "actionPlanSha256": plan.sha256}, indent=2))
    if args.dump:
        for a in plan.actions:
            print(a.line())
    return 0


def _cmd_run(args) -> int:
    from .runner import Runner, SetupError
    from .telemetry import TelemetryProducer
    try:
        scn = _apply_overrides(scenario.load(args.scenario), args)
    except scenario.ScenarioError as e:
        print(e, file=sys.stderr)
        return 2
    plan = build_plan(scn)
    out = Path(args.out) if args.out else Path("runs") / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    api = Api({s: scenario.target_url(scn, s) for s in ("vehicle", "station", "grid", "session")})
    producer = TelemetryProducer(args.kafka or scn.get("targets", {}).get("kafkaBootstrap", "127.0.0.1:9092"))
    runner = Runner(scn, plan, api, producer, SimClock(scn["speed"]), out)
    print(f"run {runner.run_id}: {scn['name']} seed={scn['seed']} speed={scn['speed']} planSha256={plan.sha256[:16]} -> {out}")
    if args.metrics_port:
        from .metrics import serve
        try:
            serve(runner, args.metrics_port)
            print(f"simulator metrics on http://127.0.0.1:{args.metrics_port}/metrics")
        except OSError as e:
            print(f"metrics endpoint disabled (port {args.metrics_port} busy: {e})", file=sys.stderr)
    try:
        summary = runner.run(drain_wall_sec=args.drain_sec)
    except SetupError as e:
        print(f"ABORTED: {e}", file=sys.stderr)
        return 3
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
        return 130
    print(json.dumps(summary["counts"], indent=2))
    print(f"http: {summary['http']['requests']} requests, {summary['http']['errors']} errors, p95 {summary['http']['latencyMs']['p95']} ms; summary: {out / 'summary.json'}")
    return 0


def _cmd_load(args) -> int:
    if args.mode == "telemetry":
        from .load import synthetic_sessions, telemetry_burst
        from .telemetry import TelemetryProducer
        res = telemetry_burst(TelemetryProducer(args.kafka), synthetic_sessions(args.sessions), args.rate, args.duration)
        print(json.dumps(res.as_dict(), indent=2))
        return 0
    return _load_requests(args)


def _load_requests(args) -> int:
    """Open-loop POST /sessions traffic with random vehicle ids (the Session Service does not validate vehicle existence; Allocation will reject
    them as VEHICLE_UNKNOWN, which loads the intake -> Kafka -> Allocation path without needing a registered fleet)."""
    metrics = Metrics()
    api = Api({"session": args.session_url.rstrip("/")}, metrics)
    dep = iso(datetime.now(timezone.utc) + timedelta(hours=2))
    total = int(args.rate * args.duration)
    t0 = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        futures = []
        for i in range(total):
            delay = t0 + i / args.rate - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            futures.append(pool.submit(api.request_session, str(uuid.uuid4()), None, 20.0, 80.0, dep))
        for f in futures:
            f.result()
    took = time.perf_counter() - t0
    print(json.dumps({"requested": total, "durationSec": round(took, 2), "achievedRatePerSec": round(total / took, 2), **metrics.summary()}, indent=2))
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="gridpulse-sim", description="GridPulse domain simulator")
    sub = p.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("validate", help="validate a scenario file against the schema")
    v.add_argument("scenario")
    v.set_defaults(fn=_cmd_validate)
    pl = sub.add_parser("plan", help="build the deterministic action plan (no network) and print its hash")
    pl.add_argument("scenario")
    pl.add_argument("--seed", type=int)
    pl.add_argument("--dump", action="store_true", help="print every action")
    pl.set_defaults(fn=_cmd_plan)
    r = sub.add_parser("run", help="DOMAIN mode: run a scenario against the services")
    r.add_argument("scenario")
    r.add_argument("--out")
    r.add_argument("--seed", type=int)
    r.add_argument("--speed", type=float)
    r.add_argument("--kafka")
    r.add_argument("--drain-sec", type=float, default=30.0)
    r.add_argument("--metrics-port", type=int, default=0, help="expose Prometheus metrics of the run on this port (e.g. 9108); 0 = off")
    r.set_defaults(fn=_cmd_run)
    ld = sub.add_parser("load", help="HIGH-LOAD mode: event/request traffic at a target rate (not a domain simulation)")
    ld.add_argument("mode", choices=["telemetry", "requests"])
    ld.add_argument("--rate", type=float, required=True, help="events or requests per second")
    ld.add_argument("--duration", type=float, default=30.0)
    ld.add_argument("--sessions", type=int, default=200, help="telemetry: number of synthetic sessions")
    ld.add_argument("--kafka", default="127.0.0.1:9092")
    ld.add_argument("--session-url", default="http://127.0.0.1:8085", help="requests: Session Service or gateway base URL")
    ld.add_argument("--concurrency", type=int, default=32)
    ld.set_defaults(fn=_cmd_load)
    args = p.parse_args(argv)
    return args.fn(args)


if __name__ == "__main__":
    raise SystemExit(main())
