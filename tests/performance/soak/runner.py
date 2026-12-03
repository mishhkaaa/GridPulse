#!/usr/bin/env python3
"""Run a scenario and record soak observations; a short run is not a soak verdict."""
from __future__ import annotations

import sys as _sys2, pathlib as _pl2
_sys2.path.insert(0, str(next(p for p in _pl2.Path(__file__).resolve().parents if (p / "tests" / "common" / "runtime.py").exists()) / "tests" / "common"))
from runtime import exec_prefix  # noqa: E402  (docker exec or kubectl exec, GRIDPULSE_RUNTIME)
import argparse
import json
import os
import platform
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

from analysis import analyze

ROOT = Path(__file__).resolve().parents[3]
DEFAULT_OUT = ROOT / "tests/performance/results/raw"
PROM_QUERIES = {
    "heapLiveBytes": "sum by(service) (jvm_gc_live_data_size_bytes)",
    "heapUsedBytes": 'sum by(service) (jvm_memory_used_bytes{area="heap"})',
    "processRssBytes": 'sum by(service) (process_resident_memory_bytes{job="gridpulse-services"})',
    "threads": "sum by(service) (jvm_threads_live_threads)",
    "openFds": "sum by(service) (process_files_open_files)",
    "hikariActive": "sum by(service) (hikaricp_connections_active)",
    "hikariPending": "sum by(service) (hikaricp_connections_pending)",
    "consumerLag": "sum by(service) (kafka_consumer_fetch_manager_records_lag_max)",
    "outboxPending": "sum by(service) (gridpulse_outbox_pending)",
    "telemetryPerSec": "sum(rate(gridpulse_meter_readings_ingested_total[5m]))",
    "httpRequestsPerSec": "sum(rate(gridpulse_sim_http_requests_total[5m]))",
    "httpErrorsPerSec": "sum(rate(gridpulse_sim_http_errors_total[5m]))",
    "httpErrorFraction": "sum(rate(gridpulse_sim_http_errors_total[5m])) / clamp_min(sum(rate(gridpulse_sim_http_requests_total[5m])), 1e-12)",
    "cumulativeHttpP95Millis": "gridpulse_sim_http_latency_p95_ms",
    "activeSessions": "gridpulse_sim_active_sessions",
}
CONTAINERS = (os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-postgres-1", os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-redis-1", os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + "-kafka-1")
DATABASES = ("vehicle_db", "station_db", "metering_db", "incident_db")
GROUPS = ("station-service", "metering-service", "incident-recovery-service")


def stamp() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def prometheus_values(client: httpx.Client, base: str, query: str) -> tuple[dict[str, float], str | None]:
    try:
        r = client.get(base.rstrip("/") + "/api/v1/query", params={"query": query})
        r.raise_for_status()
        body = r.json()
        results = body.get("data", {}).get("result", [])
        if body.get("status") != "success" or not results:
            return {}, "series absent"
        values = {}
        for item in results:
            value = float(item["value"][1])
            if not __import__("math").isfinite(value):
                return {}, "non-finite value"
            labels = item.get("metric", {})
            suffix = "{" + ",".join(f"{k}={labels[k]}" for k in sorted(labels)) + "}" if labels else ""
            if suffix in values:
                return {}, "duplicate label set"
            values[suffix] = value
        return values, None
    except (httpx.HTTPError, KeyError, TypeError, ValueError) as exc:
        return {}, str(exc)


def docker_stats() -> dict:
    try:
        p = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{json .}}", *CONTAINERS],
                           capture_output=True, text=True, timeout=30)
        if p.returncode:
            return {"status": "PENDING", "error": p.stderr.strip()}
        return {"status": "OBSERVED", "containers": [json.loads(line) for line in p.stdout.splitlines() if line.strip()]}
    except (OSError, subprocess.TimeoutExpired, ValueError) as exc:
        return {"status": "PENDING", "error": str(exc)}


def database_sizes() -> dict:
    """Read-only catalog queries, limited to the four Person 2 databases and named container."""
    sql = ("SELECT c.relname, pg_total_relation_size(c.oid) FROM pg_class c "
           "JOIN pg_namespace n ON n.oid=c.relnamespace "
           "WHERE n.nspname='public' AND c.relkind IN ('r','p') ORDER BY c.relname")
    result = {}
    for db in DATABASES:
        try:
            p = subprocess.run([*exec_prefix("postgres"), "psql", "-U", "postgres", "-d", db,
                                "-A", "-t", "-F", "|", "-c", sql], capture_output=True, text=True, timeout=30)
            if p.returncode:
                result[db] = {"status": "PENDING", "error": p.stderr.strip()}
            else:
                result[db] = {"status": "OBSERVED", "tables": {line.split("|", 1)[0]: int(line.split("|", 1)[1])
                                                               for line in p.stdout.splitlines() if "|" in line}}
        except (OSError, subprocess.TimeoutExpired, ValueError) as exc:
            result[db] = {"status": "PENDING", "error": str(exc)}
    return result


def session_counts(client: httpx.Client, base: str) -> dict:
    counts: dict[str, int] = {}
    try:
        page = 0
        while True:
            r = client.get(base.rstrip("/") + "/api/v1/sessions", params={"page": page, "size": 200})
            r.raise_for_status()
            body = r.json()
            for item in body["items"]:
                status = item["status"]
                counts[status] = counts.get(status, 0) + 1
            page += 1
            if page >= body.get("totalPages", 0):
                return {"status": "OBSERVED", "counts": counts}
            if page >= 10000:
                return {"status": "PENDING", "error": "pagination limit reached"}
    except (httpx.HTTPError, KeyError, TypeError, ValueError) as exc:
        return {"status": "PENDING", "error": str(exc)}


def kafka_group_lags() -> dict:
    """Broker-side lag is read-only and remains PENDING when the group has no committed offsets."""
    result = {}
    for group in GROUPS:
        try:
            p = subprocess.run([*exec_prefix("kafka"), "/opt/kafka/bin/kafka-consumer-groups.sh",
                                "--bootstrap-server", "kafka:19092", "--describe", "--group", group],
                               capture_output=True, text=True, timeout=30)
            if p.returncode:
                result[group] = {"status": "PENDING", "error": p.stderr.strip()}
                continue
            totals: dict[str, int] = {}
            for line in p.stdout.splitlines():
                fields = line.split()
                if len(fields) >= 6 and fields[0] == group and fields[5].isdigit():
                    totals[fields[1]] = totals.get(fields[1], 0) + int(fields[5])
            result[group] = {"status": "OBSERVED", "total": sum(totals.values()), "topics": totals} if totals else {"status": "PENDING", "error": "no numeric lag available"}
        except (OSError, subprocess.TimeoutExpired) as exc:
            result[group] = {"status": "PENDING", "error": str(exc)}
    return result


def sample(client: httpx.Client, prom: str, elapsed: float, session_url: str = "http://127.0.0.1:8085") -> dict:
    values, errors = {}, {}
    for name, query in PROM_QUERIES.items():
        observed, error = prometheus_values(client, prom, query)
        values.update({name + suffix: value for suffix, value in observed.items()})
        if error:
            errors[name] = error
    groups = kafka_group_lags()
    for group, lag in groups.items():
        if lag["status"] == "OBSERVED":
            values[f"brokerConsumerLag{{group={group}}}"] = lag["total"]
        else:
            errors[f"brokerConsumerLag{{group={group}}}"] = lag["error"]
    return {"at": stamp(), "elapsedSec": round(elapsed, 3), "values": values, "missing": errors,
            "dockerStats": docker_stats(), "databaseSizes": database_sizes(), "sessionCounts": session_counts(client, session_url),
            "brokerConsumerLag": groups}


def check_invariants(real_p1: bool) -> dict:
    command = [sys.executable, str(ROOT / "tests/consistency/recovery/checks.py")]
    if real_p1:
        command.append("--real-p1")
    try:
        p = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, timeout=120)
        return {"exitCode": p.returncode, "output": p.stdout, "error": p.stderr}
    except (OSError, subprocess.TimeoutExpired) as exc:
        return {"exitCode": None, "error": str(exc)}


def reconciliation(client: httpx.Client, incident: str) -> dict:
    """Request a dry run, then poll it; do not silently repair state during measurement."""
    try:
        base = incident.rstrip("/") + "/api/v1/reconciliation/runs"
        r = client.post(base, json={"dryRun": True})
        r.raise_for_status()
        run_id = r.json()["runId"]
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            r = client.get(f"{base}/{run_id}")
            r.raise_for_status()
            body = r.json()
            if body.get("status") != "RUNNING":
                return body
            time.sleep(2)
        return {"status": "PENDING", "runId": run_id, "error": "poll timed out"}
    except (httpx.HTTPError, KeyError, ValueError) as exc:
        return {"status": "PENDING", "error": str(exc)}


def write_json(path: Path, value: object) -> None:
    path.write_text(json.dumps(value, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--scenario", type=Path, default=ROOT / "simulator/scenarios/soak.json")
    p.add_argument("--out", type=Path, help="new output directory; default under tests/performance/results/raw")
    p.add_argument("--sample-sec", type=float, default=900)
    p.add_argument("--check-sec", type=float, default=3600)
    p.add_argument("--prometheus", default="http://127.0.0.1:9090")
    p.add_argument("--incident", default="http://127.0.0.1:8087")
    p.add_argument("--session-url", default="http://127.0.0.1:8085", help="owner API used only to count sessions")
    p.add_argument("--metrics-port", type=int, default=9108)
    p.add_argument("--duration-hours", type=float, help="derive a scenario duration in wall-clock hours; preserve its speed and seed")
    p.add_argument("--real-p1", action="store_true", help="label cross-service checks real only when real owner services are running")
    a = p.parse_args(argv)
    if a.sample_sec <= 0 or a.check_sec <= 0 or not 1 <= a.metrics_port <= 65535 or (a.duration_hours is not None and a.duration_hours <= 0):
        p.error("intervals and duration must be positive and metrics port must be 1..65535")
    scenario = a.scenario.resolve(strict=True)
    out = (a.out or DEFAULT_OUT / datetime.now(timezone.utc).strftime("soak-%Y%m%dT%H%M%SZ")).resolve()
    out.mkdir(parents=True, exist_ok=False)
    free = shutil.disk_usage(out).free
    scenario_data = json.loads(scenario.read_text(encoding="utf-8"))
    effective_scenario = scenario
    if a.duration_hours is not None:
        scenario_data["durationSimSec"] = round(a.duration_hours * 3600 * scenario_data["speed"])
        effective_scenario = out / "effective-scenario.json"
        write_json(effective_scenario, scenario_data)
    command = [sys.executable, "-m", "gridpulse_sim", "run", str(effective_scenario), "--out", str(out / "simulator"), "--metrics-port", str(a.metrics_port)]
    meta = {"startedAt": stamp(), "scenario": str(scenario), "scenarioContents": scenario_data,
            "command": command, "environment": "real Person 1 services" if a.real_p1 else "Person 1 stubs or unverified",
            "platform": platform.platform(), "python": sys.version, "diskFreeBytes": free,
            "preconditions": {"tenGiBFree": free >= 10 * 1024**3, "baselineAndFullStack": "PENDING: operator must verify"},
            "limitations": ["GC logs, after-full-GC heap and Grafana screenshots require separate collection when unavailable",
                            "The simulator p95 is cumulative, not a per-window latency histogram; it cannot alone prove first-hour versus last-hour p95.",
                            "Database-size sampling uses a read-only SELECT through the local postgres role; provision a dedicated read-only role for shared environments.",
                            "The tool reports observations, not experiment success; real integration and full-duration prerequisites must be verified."]}
    write_json(out / "metadata.json", meta)
    samples, checks = [], []
    started = time.monotonic()
    exit_code = None
    with (out / "simulator.log").open("w", encoding="utf-8") as log, httpx.Client(auth=GatewayAuth(), timeout=10) as client:
        proc = subprocess.Popen(command, cwd=ROOT / "simulator", stdout=log, stderr=subprocess.STDOUT)
        try:
            next_sample = next_check = started
            while proc.poll() is None:
                now = time.monotonic()
                if now >= next_sample:
                    samples.append(sample(client, a.prometheus, now - started, a.session_url))
                    write_json(out / "samples.json", samples)
                    next_sample = time.monotonic() + a.sample_sec
                if now >= next_check:
                    checks.append({"at": stamp(), "phase": "periodic", "invariants": check_invariants(a.real_p1), "reconciliation": reconciliation(client, a.incident)})
                    write_json(out / "checks.json", checks)
                    next_check = time.monotonic() + a.check_sec
                time.sleep(min(1.0, max(0.05, min(next_sample, next_check) - time.monotonic())))
            exit_code = proc.returncode
        except KeyboardInterrupt:
            proc.terminate()
            try:
                proc.wait(timeout=30)
            except subprocess.TimeoutExpired:
                # Only the simulator process launched by this runner is targeted.
                proc.kill()
                proc.wait()
            exit_code = 130
        finally:
            samples.append(sample(client, a.prometheus, time.monotonic() - started, a.session_url))
            checks.append({"at": stamp(), "phase": "final", "invariants": check_invariants(a.real_p1), "reconciliation": reconciliation(client, a.incident)})
            write_json(out / "samples.json", samples)
            write_json(out / "checks.json", checks)
            write_json(out / "trend-analysis.json", analyze(samples))
            meta.update(finishedAt=stamp(), simulatorExitCode=exit_code, status="COMPLETED" if exit_code == 0 else "FAILED",
                        experimentVerdict="PENDING: inspect prerequisites, findings, full-duration evidence and integration")
            write_json(out / "metadata.json", meta)
    print(f"{meta['status']}: simulator exit {exit_code}; evidence in {out}; experiment verdict remains PENDING")
    return 0 if exit_code == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
