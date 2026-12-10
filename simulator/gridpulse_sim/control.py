"""Minimal, safe simulation-control API for the React control center (final-completion phase 7).

    python -m gridpulse_sim.control [--port 8099]        # run from the simulator/ directory (or with it on PYTHONPATH)

Why it exists: a browser must never execute commands. This process is the ONLY thing the UI can reach to start a simulation, and it can do exactly one
thing: spawn ``python -m gridpulse_sim run <scenario> ...`` for a scenario from an allow-list, with a handful of numeric overrides that are validated
and clamped. No shell, no user-supplied paths or arguments, bound to 127.0.0.1, one run at a time.

    GET  /scenarios                    -> allow-listed scenarios (files simulator/scenarios/real-*.json)
    GET  /runs                         -> all runs of this process
    GET  /runs/{id}                    -> one run (status, params, summary.json when finished, log tail)
    POST /runs   {scenario, vehicles?, speed?, arrivalsPerSimHour?}  -> start (409 while another run is RUNNING)
    POST /runs/{id}/stop               -> terminate the run's process

Demo tools (evaluation support, see demo_ops.py):
    GET  /demo/resilience              -> state of the allocation-service Deployment (UP | DOWN | STARTING | STOPPING)
    POST /demo/resilience {action}     -> "down" scales allocation-service to 0, "restore" back to 1 (the only Deployment this API can touch)
    GET  /demo/keepalive               -> station heartbeat keeper state
    POST /demo/keepalive {enabled}     -> switch the keeper on/off (keeps every non-OFFLINE station alive with a heartbeat)
    GET/POST /demo/telemetry {enabled} -> simulated charger meter readings for every CHARGING session (time-compressed 60x)

When served (not in unit tests) every POST must carry a valid ADMIN bearer token; it is verified against the API gateway (GET /api/v1/auth/verify-admin).
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import threading
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib import error as urlerror, request as urlrequest

from gridpulse_sim import demo_ops

SIM_DIR = Path(__file__).resolve().parents[1]
SCENARIOS = SIM_DIR / "scenarios"
RUNS_DIR = SIM_DIR.parent / ".run" / "sim-control"
NAME_RE = re.compile(r"^real-[a-z0-9-]{1,40}$")
LIMITS = {"vehicles": (1, 100), "speed": (1.0, 60.0), "arrivalsPerSimHour": (1.0, 3600.0)}


class BadRequest(ValueError):
    pass


def list_scenarios() -> list[dict]:
    out = []
    for f in sorted(SCENARIOS.glob("real-*.json")):
        if not NAME_RE.match(f.stem):
            continue
        d = json.loads(f.read_text(encoding="utf-8"))
        out.append({"name": f.stem, "description": d.get("description", ""), "vehicles": d["fleet"]["vehicles"], "speed": d["speed"], "durationSimSec": d["durationSimSec"]})
    return out


def validate(body: dict) -> dict:
    """Allow-list + clamp. Raises BadRequest; returns {scenario, vehicles, speed, arrivalsPerSimHour} with only validated values."""
    name = body.get("scenario")
    if not isinstance(name, str) or not NAME_RE.match(name) or not (SCENARIOS / f"{name}.json").is_file():
        raise BadRequest("unknown scenario (allowed: " + ", ".join(s["name"] for s in list_scenarios()) + ")")
    base = json.loads((SCENARIOS / f"{name}.json").read_text(encoding="utf-8"))
    out: dict = {"scenario": name, "vehicles": base["fleet"]["vehicles"], "speed": base["speed"], "arrivalsPerSimHour": None}
    for key, (lo, hi) in LIMITS.items():
        if body.get(key) is None:
            continue
        v = body[key]
        if isinstance(v, bool) or not isinstance(v, (int, float)):
            raise BadRequest(f"{key} must be a number")
        if not (lo <= v <= hi):
            raise BadRequest(f"{key} must be between {lo} and {hi}")
        out[key] = int(v) if key == "vehicles" else float(v)
    return out


class Run:
    def __init__(self, params: dict):
        self.run_id = uuid.uuid4().hex[:12]
        self.params = params
        self.started_at = datetime.now(timezone.utc)
        self.finished_at: datetime | None = None
        self.dir = RUNS_DIR / self.run_id
        self.proc: subprocess.Popen | None = None
        self.stopped = False

    def status(self) -> str:
        if self.proc is None:
            return "FAILED"
        rc = self.proc.poll()
        if rc is None:
            return "RUNNING"
        if self.finished_at is None:
            self.finished_at = datetime.now(timezone.utc)
        return "STOPPED" if self.stopped else ("FINISHED" if rc == 0 else "FAILED")

    def view(self) -> dict:
        summary = None
        s = self.dir / "sim" / "summary.json"
        if s.exists():
            try:
                summary = json.loads(s.read_text(encoding="utf-8"))
            except ValueError:
                summary = None
        log = self.dir / "run.log"
        tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-15:] if log.exists() else []
        st = self.status()
        return {"runId": self.run_id, "scenario": self.params["scenario"], "status": st, "startedAt": self.started_at.isoformat(),
                "finishedAt": self.finished_at.isoformat() if self.finished_at else None,
                "params": {k: self.params[k] for k in ("vehicles", "speed", "arrivalsPerSimHour")}, "summary": summary, "logTail": tail}


RUNS: dict[str, Run] = {}
LOCK = threading.Lock()
KEEPALIVE = demo_ops.default_keepalive()
TELEMETRY = demo_ops.default_telemetry()
GATEWAY = os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080").rstrip("/")


def verify_admin(authorization: str | None) -> bool:
    """True only if the API gateway itself accepts this bearer token on its ADMIN-only endpoint (the gateway is the single place that checks tokens)."""
    if not authorization or not authorization.startswith("Bearer "):
        return False
    req = urlrequest.Request(GATEWAY + "/api/v1/auth/verify-admin", headers={"Authorization": authorization})
    try:
        with urlrequest.urlopen(req, timeout=5) as r:
            return r.status == 204
    except (urlerror.URLError, OSError):
        return False


def spawn(run: Run) -> subprocess.Popen:
    """The ONLY process this module starts. Arguments are fixed except the generated scenario path (a file this module just wrote)."""
    run.dir.mkdir(parents=True, exist_ok=True)
    base = json.loads((SCENARIOS / f"{run.params['scenario']}.json").read_text(encoding="utf-8"))
    base["fleet"]["vehicles"] = run.params["vehicles"]
    base["speed"] = run.params["speed"]
    if run.params["arrivalsPerSimHour"] is not None:
        base["arrivals"]["meanPerSimHour"] = run.params["arrivalsPerSimHour"]
    scenario_file = run.dir / "scenario.json"
    scenario_file.write_text(json.dumps(base, indent=2), encoding="utf-8")
    log = open(run.dir / "run.log", "w", encoding="utf-8")  # noqa: SIM115 - handle lives as long as the process
    return subprocess.Popen([sys.executable, "-m", "gridpulse_sim", "run", str(scenario_file), "--out", str(run.dir / "sim"), "--drain-sec", "120"],
                            cwd=SIM_DIR, stdout=log, stderr=subprocess.STDOUT, text=True)


def start(body: dict, spawner=spawn) -> dict:
    params = validate(body)
    with LOCK:
        if any(r.status() == "RUNNING" for r in RUNS.values()):
            raise RuntimeError("another simulation is still running; stop it first")
        run = Run(params)
        RUNS[run.run_id] = run
        run.proc = spawner(run)
    return run.view()


def stop(run_id: str) -> dict:
    run = RUNS.get(run_id)
    if run is None:
        raise KeyError(run_id)
    if run.proc is not None and run.proc.poll() is None:
        run.stopped = True
        run.proc.terminate()
        try:
            run.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            run.proc.kill()
    return run.view()


class Handler(BaseHTTPRequestHandler):
    server_version = "gridpulse-sim-control"
    require_admin = False   # serve() switches this on; unit tests drive the handler directly

    def _send(self, code: int, obj) -> None:
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json" if code < 400 else "application/problem+json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _problem(self, code: int, title: str, detail: str, kind: str) -> None:
        self._send(code, {"type": f"urn:gridpulse:error:{kind.lower().replace('_', '-')}", "title": title, "status": code, "code": kind, "detail": detail})

    def log_message(self, fmt, *args):  # quiet
        pass

    def do_GET(self):  # noqa: N802
        path = self.path.split("?")[0].rstrip("/")
        if path == "/scenarios":
            return self._send(200, list_scenarios())
        if path == "/runs":
            return self._send(200, [r.view() for r in sorted(RUNS.values(), key=lambda r: r.started_at, reverse=True)])
        m = re.fullmatch(r"/runs/([0-9a-f]{12})", path)
        if m and m.group(1) in RUNS:
            return self._send(200, RUNS[m.group(1)].view())
        if path == "/demo/resilience":
            try:
                return self._send(200, demo_ops.resilience_status())
            except demo_ops.OpsError as e:
                return self._problem(503, "Cluster not reachable", str(e), "CLUSTER_UNAVAILABLE")
        if path == "/demo/keepalive":
            return self._send(200, KEEPALIVE.view())
        if path == "/demo/telemetry":
            return self._send(200, TELEMETRY.view())
        self._problem(404, "Not found", f"no such resource {path}", "NOT_FOUND")

    def do_POST(self):  # noqa: N802
        path = self.path.split("?")[0].rstrip("/")
        if self.require_admin and not verify_admin(self.headers.get("Authorization")):
            return self._problem(403, "Forbidden", "an ADMIN token verified by the gateway is required", "FORBIDDEN")
        n = int(self.headers.get("Content-Length") or 0)
        try:
            body = json.loads(self.rfile.read(min(n, 4096)) or b"{}")
            if not isinstance(body, dict):
                raise BadRequest("body must be a JSON object")
        except (ValueError, BadRequest) as e:
            return self._problem(400, "Malformed request", str(e), "MALFORMED_REQUEST")
        if path == "/runs":
            try:
                return self._send(202, start(body))
            except BadRequest as e:
                return self._problem(400, "Validation failed", str(e), "VALIDATION_FAILED")
            except RuntimeError as e:
                return self._problem(409, "Conflict", str(e), "CONFLICT")
        if path == "/demo/resilience":
            try:
                return self._send(200, demo_ops.resilience_set(str(body.get("action"))))
            except ValueError as e:
                return self._problem(400, "Validation failed", str(e), "VALIDATION_FAILED")
            except demo_ops.OpsError as e:
                return self._problem(503, "Cluster not reachable", str(e), "CLUSTER_UNAVAILABLE")
        if path == "/demo/keepalive":
            if not isinstance(body.get("enabled"), bool):
                return self._problem(400, "Validation failed", "enabled must be true or false", "VALIDATION_FAILED")
            try:
                return self._send(200, KEEPALIVE.set_enabled(body["enabled"]))
            except demo_ops.OpsError as e:
                return self._problem(409, "Conflict", str(e), "CONFLICT")
        if path == "/demo/telemetry":
            if not isinstance(body.get("enabled"), bool):
                return self._problem(400, "Validation failed", "enabled must be true or false", "VALIDATION_FAILED")
            try:
                return self._send(200, TELEMETRY.set_enabled(body["enabled"]))
            except demo_ops.OpsError as e:
                return self._problem(409, "Conflict", str(e), "CONFLICT")
        m = re.fullmatch(r"/runs/([0-9a-f]{12})/stop", path)
        if m:
            try:
                return self._send(200, stop(m.group(1)))
            except KeyError:
                return self._problem(404, "Not found", "no such run", "NOT_FOUND")
        self._problem(404, "Not found", f"no such resource {path}", "NOT_FOUND")


def serve(port: int, host: str = "127.0.0.1") -> None:
    Handler.require_admin = True
    if KEEPALIVE.available():
        TELEMETRY.set_enabled(True)   # simulated charger meters: a CHARGING session progresses to COMPLETED instead of pausing as TELEMETRY_SILENT
        KEEPALIVE.set_enabled(True)   # stations the operator brings online stay online; switch off in the UI to show the real 15 s timeout
    httpd = ThreadingHTTPServer((host, port), Handler)   # loopback by default; --host 0.0.0.0 only for the Minikube frontend pod (reached via host.minikube.internal)
    print(f"simulation control on http://{host}:{port}  (scenarios: {', '.join(s['name'] for s in list_scenarios())})", flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        for r in RUNS.values():
            if r.proc is not None and r.proc.poll() is None:
                r.proc.terminate()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8099)
    ap.add_argument("--host", default="127.0.0.1", help="bind address; the default is loopback. Use 0.0.0.0 for Kubernetes (the UI proxy is admin-token gated, this port is not)")
    a = ap.parse_args()
    serve(a.port, a.host)
