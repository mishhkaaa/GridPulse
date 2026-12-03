"""Simulation-control API: allow-list, validation, single-run rule, HTTP behaviour (no real simulator process is started)."""
import json
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import pytest

from gridpulse_sim import control


class FakeProc:
    def __init__(self):
        self.rc = None
        self.terminated = False

    def poll(self):
        return self.rc

    def terminate(self):
        self.terminated = True
        self.rc = -15

    def wait(self, timeout=None):
        return self.rc

    def kill(self):
        self.rc = -9


@pytest.fixture(autouse=True)
def clean(monkeypatch, tmp_path):
    control.RUNS.clear()
    monkeypatch.setattr(control, "RUNS_DIR", tmp_path)
    monkeypatch.setattr(control, "spawn", lambda run: FakeProc())
    yield
    control.RUNS.clear()


@pytest.fixture
def server():
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), control.Handler)
    t = threading.Thread(target=httpd.serve_forever, daemon=True)
    t.start()
    yield f"http://127.0.0.1:{httpd.server_address[1]}"
    httpd.shutdown()


def call(base, method, path, body=None):
    req = urllib.request.Request(base + path, method=method, data=None if body is None else json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def test_only_real_scenarios_are_offered():
    names = {s["name"] for s in control.list_scenarios()}
    assert {"real-flow", "real-flow-gateway", "real-chaos", "real-burst"} <= names
    assert all(n.startswith("real-") for n in names)


@pytest.mark.parametrize("body", [
    {"scenario": "../../etc/passwd"}, {"scenario": "chaos"}, {"scenario": "real-nope"}, {"scenario": 5}, {},
    {"scenario": "real-flow", "vehicles": 0}, {"scenario": "real-flow", "vehicles": 101}, {"scenario": "real-flow", "vehicles": "9"},
    {"scenario": "real-flow", "speed": 61}, {"scenario": "real-flow", "speed": True}, {"scenario": "real-flow", "arrivalsPerSimHour": 0},
])
def test_invalid_requests_are_rejected(body):
    with pytest.raises(control.BadRequest):
        control.validate(body)


def test_valid_request_keeps_only_validated_values():
    p = control.validate({"scenario": "real-flow", "vehicles": 5, "speed": 4, "arrivalsPerSimHour": 30, "command": "rm -rf /"})
    assert p == {"scenario": "real-flow", "vehicles": 5, "speed": 4.0, "arrivalsPerSimHour": 30.0}


def test_http_flow_start_conflict_stop(server):
    code, body = call(server, "POST", "/runs", {"scenario": "real-flow", "vehicles": 3})
    assert code == 202 and body["status"] == "RUNNING" and body["params"]["vehicles"] == 3
    rid = body["runId"]
    code, body = call(server, "POST", "/runs", {"scenario": "real-flow"})
    assert code == 409 and body["code"] == "CONFLICT"                       # one run at a time
    code, body = call(server, "GET", f"/runs/{rid}")
    assert code == 200 and body["status"] == "RUNNING"
    code, body = call(server, "POST", f"/runs/{rid}/stop")
    assert code == 200 and body["status"] == "STOPPED"
    code, body = call(server, "POST", "/runs", {"scenario": "real-flow"})
    assert code == 202                                                      # allowed again once the first ended


def test_http_errors_are_problem_json(server):
    code, body = call(server, "POST", "/runs", {"scenario": "rm -rf"})
    assert code == 400 and body["code"] == "VALIDATION_FAILED"
    code, body = call(server, "GET", "/runs/deadbeefdead")
    assert code == 404 and body["code"] == "NOT_FOUND"
    code, body = call(server, "GET", "/scenarios")
    assert code == 200 and isinstance(body, list) and body
