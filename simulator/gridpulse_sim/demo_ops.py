"""Demo helpers for the simulation-control API (viva/evaluation support; NOT part of the platform).

1. Resilience demo: stop / restore ONE allow-listed Deployment (allocation-service) with ``kubectl scale``. The service and the namespace are constants,
   the argument lists are fixed, there is no shell and no user input reaches the command line except the validated action "down" | "restore".
2. Station keep-alive: a background thread that sends a heartbeat for every station that is ONLINE, so a station the operator brings online in the
   dashboard stays online (the Station service marks a station OFFLINE after HEARTBEAT_TIMEOUT_SEC = 15 s without a heartbeat).
   It never revives an OFFLINE station and never touches a station an operator took offline, and it can be switched off in the UI so the real
   heartbeat-timeout behaviour can still be shown.

3. Demo telemetry: stands in for the charger hardware. The Station service declares a charger FAULTED (TELEMETRY_SILENT) when a CHARGING session's charger sends no
   meter readings, which would pause the session after ~30 s. This publishes simulated meter.reading.recorded events (the same envelope the simulator uses) for every
   CHARGING session, time-compressed (default 60x: one real second = one simulated minute) so a session visibly progresses and completes during a demo.

All of them are reached only through control.py, which (when served) requires an ADMIN token verified by the API gateway.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.request
from typing import Callable

NAMESPACE = "gridpulse"
RESILIENCE_TARGET = "allocation-service"   # the only Deployment this module may scale
ACTIONS = {"down": 0, "restore": 1}
_FALLBACK_KUBECTL = os.path.expandvars(r"%LOCALAPPDATA%\Programs\DockerDesktop\resources\bin\kubectl.exe")


class OpsError(RuntimeError):
    pass


def _kubectl_path() -> str:
    path = shutil.which("kubectl") or (_FALLBACK_KUBECTL if os.path.exists(_FALLBACK_KUBECTL) else None)
    if not path:
        raise OpsError("kubectl was not found on PATH")
    return path


def run_kubectl(args: list[str]) -> str:
    """Runs kubectl with a fixed argument list (no shell). Raises OpsError with kubectl's message on failure."""
    try:
        p = subprocess.run([_kubectl_path(), *args], capture_output=True, text=True, timeout=25)
    except subprocess.TimeoutExpired as e:
        raise OpsError("kubectl timed out") from e
    if p.returncode != 0:
        raise OpsError((p.stderr or p.stdout).strip()[:300] or "kubectl failed")
    return p.stdout


def resilience_status(kubectl: Callable[[list[str]], str] = run_kubectl) -> dict:
    d = json.loads(kubectl(["-n", NAMESPACE, "get", "deploy", RESILIENCE_TARGET, "-o", "json"]))
    desired = int(d.get("spec", {}).get("replicas", 0))
    ready = int(d.get("status", {}).get("readyReplicas", 0) or 0)
    if desired == 0:
        state = "DOWN" if int(d.get("status", {}).get("replicas", 0) or 0) == 0 else "STOPPING"
    else:
        state = "UP" if ready >= desired else "STARTING"
    return {"service": RESILIENCE_TARGET, "desiredReplicas": desired, "readyReplicas": ready, "state": state}


def resilience_set(action: str, kubectl: Callable[[list[str]], str] = run_kubectl) -> dict:
    if action not in ACTIONS:
        raise ValueError('action must be "down" or "restore"')
    kubectl(["-n", NAMESPACE, "scale", f"deploy/{RESILIENCE_TARGET}", f"--replicas={ACTIONS[action]}"])
    return resilience_status(kubectl)


# ---------------------------------------------------------------- station keep-alive
HTTP = Callable[[str, str, "dict | None", "str | None"], "tuple[int, object]"]


def http_json(method: str, url: str, body: dict | None = None, token: str | None = None) -> tuple[int, object]:
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, method=method, headers=headers, data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None
    except (OSError, ValueError):
        return 0, None


class KeepAlive:
    def __init__(self, gateway: str, username: str, password: str | None, http: HTTP = http_json, interval_sec: float = 5.0):
        self.gateway, self.username, self.password = gateway.rstrip("/"), username, password
        self.http, self.interval = http, interval_sec
        self.enabled = False
        self.last_beat_at: float | None = None
        self.last_count = 0
        self.last_error = ""
        self._token: str | None = None
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None

    def available(self) -> bool:
        return bool(self.password)

    def _login(self) -> bool:
        s, d = self.http("POST", f"{self.gateway}/api/v1/auth/login", {"username": self.username, "password": self.password}, None)
        self._token = d.get("accessToken") if s == 200 and isinstance(d, dict) else None
        if not self._token:
            self.last_error = f"gateway login failed (HTTP {s})"
        return bool(self._token)

    def tick(self) -> int:
        """One pass: heartbeat every station that is currently not OFFLINE. Returns how many heartbeats were accepted."""
        if not self._token and not self._login():
            return 0
        s, d = self.http("GET", f"{self.gateway}/api/v1/stations?size=200", None, self._token)
        if s == 401:
            self._token = None
            return 0
        if s != 200 or not isinstance(d, dict):
            self.last_error = f"station list failed (HTTP {s})"
            return 0
        beats = 0
        for st in d.get("stations") or d.get("items") or []:
            if st.get("status") == "OFFLINE":
                continue
            c, _ = self.http("POST", f"{self.gateway}/api/v1/stations/{st['stationId']}/heartbeat", {}, self._token)
            beats += 1 if c in (200, 204) else 0
        self.last_beat_at, self.last_count, self.last_error = time.time(), beats, ""
        return beats

    def _loop(self) -> None:
        while True:
            time.sleep(self.interval)
            with self._lock:
                if not self.enabled:
                    continue
            try:
                self.tick()
            except Exception as e:  # noqa: BLE001 - a demo helper must never die
                self.last_error = str(e)[:120]

    def set_enabled(self, enabled: bool) -> dict:
        if enabled and not self.available():
            raise OpsError("GRIDPULSE_ADMIN_PASSWORD is not set in the environment of the control API")
        with self._lock:
            self.enabled = enabled
            if self._thread is None:
                self._thread = threading.Thread(target=self._loop, daemon=True, name="station-keepalive")
                self._thread.start()
        return self.view()

    def view(self) -> dict:
        return {"enabled": self.enabled, "available": self.available(), "intervalSec": self.interval, "stationsKeptOnline": self.last_count,
                "lastBeatAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.last_beat_at)) if self.last_beat_at else None, "lastError": self.last_error}


def default_keepalive() -> KeepAlive:
    return KeepAlive(os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080"), os.environ.get("GRIDPULSE_ADMIN_USERNAME", "admin"),
                     os.environ.get("GRIDPULSE_ADMIN_PASSWORD"))


# ---------------------------------------------------------------- demo telemetry (simulated charger meters)
class DemoTelemetry:
    def __init__(self, gateway: str, username: str, password: str | None, send: Callable[[dict], None] | None = None, http: HTTP = http_json,
                 interval_sec: float = 3.0, speed: float = 60.0, bootstrap: str | None = None):
        self.gateway, self.username, self.password = gateway.rstrip("/"), username, password
        self.http, self.interval, self.speed = http, interval_sec, speed
        self.bootstrap = bootstrap or os.environ.get("GRIDPULSE_KAFKA", "127.0.0.1:9092")
        self._send, self._producer = send, None
        self.enabled = False
        self.last_at: float | None = None
        self.last_count = 0
        self.last_error = ""
        self._token: str | None = None
        self._energy: dict[str, float] = {}
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None

    def available(self) -> bool:
        return bool(self.password)

    def _publish(self, reading: dict) -> None:
        if self._send is not None:
            return self._send(reading)
        if self._producer is None:
            from gridpulse_sim.telemetry import TelemetryProducer   # lazy: unit tests and the REST-only parts need no Kafka client
            self._producer = TelemetryProducer(self.bootstrap)
        self._producer.send(reading)
        self._producer._p.poll(0)

    def tick(self, now: float | None = None) -> int:
        """One pass: one reading for every CHARGING session that has a charger. Returns how many readings were published."""
        from gridpulse_sim.telemetry import build_reading, now_iso
        if not self._token:
            s, d = self.http("POST", f"{self.gateway}/api/v1/auth/login", {"username": self.username, "password": self.password}, None)
            self._token = d.get("accessToken") if s == 200 and isinstance(d, dict) else None
            if not self._token:
                self.last_error = f"gateway login failed (HTTP {s})"
                return 0
        s, d = self.http("GET", f"{self.gateway}/api/v1/sessions?status=CHARGING&size=200", None, self._token)
        if s == 401:
            self._token = None
            return 0
        if s != 200 or not isinstance(d, dict):
            self.last_error = f"session list failed (HTTP {s})"
            return 0
        t = time.time() if now is None else now
        sent, live = 0, set()
        for x in d.get("items") or []:
            sid, cid = x.get("sessionId"), x.get("chargerId")
            if not sid or not cid:
                continue
            live.add(sid)
            requested = float(x.get("energyRequestedKwh") or 0.0)
            power = float(x.get("allocatedPowerKw") or 0.0)
            done = self._energy.get(sid, float(x.get("deliveredEnergyKwh") or 0.0))
            done = min(requested, done + power * (self.interval * self.speed) / 3600.0)
            self._energy[sid] = done
            lo, hi = float(x.get("initialSocPercent") or 0.0), float(x.get("targetSocPercent") or 100.0)
            soc = lo + (hi - lo) * (done / requested if requested > 0 else 1.0)
            # seq only has to be monotonic per session; wall-clock seconds stay monotonic across restarts of this process
            self._publish(build_reading(sid, cid, int(t), now_iso(), power, done, soc))
            sent += 1
        for gone in set(self._energy) - live:
            del self._energy[gone]
        self.last_at, self.last_count, self.last_error = t, sent, ""
        return sent

    def _loop(self) -> None:
        while True:
            time.sleep(self.interval)
            with self._lock:
                if not self.enabled:
                    continue
            try:
                self.tick()
            except Exception as e:  # noqa: BLE001 - a demo helper must never die
                self.last_error = str(e)[:120]

    def set_enabled(self, enabled: bool) -> dict:
        if enabled and not self.available():
            raise OpsError("GRIDPULSE_ADMIN_PASSWORD is not set in the environment of the control API")
        with self._lock:
            self.enabled = enabled
            if self._thread is None:
                self._thread = threading.Thread(target=self._loop, daemon=True, name="demo-telemetry")
                self._thread.start()
        return self.view()

    def view(self) -> dict:
        return {"enabled": self.enabled, "available": self.available(), "speed": self.speed, "intervalSec": self.interval, "sessionsMetered": self.last_count,
                "lastReadingAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.last_at)) if self.last_at else None, "lastError": self.last_error}


def default_telemetry() -> DemoTelemetry:
    return DemoTelemetry(os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080"), os.environ.get("GRIDPULSE_ADMIN_USERNAME", "admin"),
                         os.environ.get("GRIDPULSE_ADMIN_PASSWORD"))
