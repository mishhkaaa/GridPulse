"""Demo helpers: the resilience control may only ever scale allocation-service, and the keep-alive only heartbeats stations that are not OFFLINE."""
import json
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import pytest

from gridpulse_sim import control, demo_ops


def deploy_json(desired, ready, replicas=None):
    return json.dumps({"spec": {"replicas": desired}, "status": {"replicas": desired if replicas is None else replicas, "readyReplicas": ready}})


def test_scale_commands_are_fixed_and_target_only_allocation():
    calls = []

    def fake(args):
        calls.append(args)
        return deploy_json(0, 0) if "get" in args else ""
    assert demo_ops.resilience_set("down", fake)["state"] == "DOWN"
    assert calls[0] == ["-n", "gridpulse", "scale", "deploy/allocation-service", "--replicas=0"]
    demo_ops.resilience_set("restore", fake)
    assert calls[2] == ["-n", "gridpulse", "scale", "deploy/allocation-service", "--replicas=1"]


@pytest.mark.parametrize("bad", ["", "DOWN", "scale", "down; rm -rf /", "../x", "None"])
def test_other_actions_are_rejected_without_running_kubectl(bad):
    def boom(args):
        raise AssertionError("kubectl must not run")
    with pytest.raises(ValueError):
        demo_ops.resilience_set(bad, boom)


@pytest.mark.parametrize("desired,ready,replicas,state", [(1, 1, 1, "UP"), (1, 0, 1, "STARTING"), (0, 0, 0, "DOWN"), (0, 0, 1, "STOPPING")])
def test_state_mapping(desired, ready, replicas, state):
    assert demo_ops.resilience_status(lambda a: deploy_json(desired, ready, replicas))["state"] == state


def test_keepalive_heartbeats_only_stations_that_are_not_offline():
    beats = []

    def http(method, url, body, token):
        if url.endswith("/auth/login"):
            return 200, {"accessToken": "t"}
        if "/stations?" in url:
            return 200, {"stations": [{"stationId": "a", "status": "ONLINE"}, {"stationId": "b", "status": "OFFLINE"}, {"stationId": "c", "status": "DEGRADED"}]}
        if url.endswith("/heartbeat"):
            beats.append(url.split("/")[-2])
            return 204, None
        raise AssertionError(url)
    ka = demo_ops.KeepAlive("http://gw", "admin", "pw", http)
    assert ka.tick() == 2
    assert beats == ["a", "c"]                       # the OFFLINE station is never revived
    assert ka.view()["stationsKeptOnline"] == 2 and ka.view()["lastError"] == ""


def test_keepalive_relogs_in_after_401_and_reports_login_failure():
    state = {"logins": 0}

    def http(method, url, body, token):
        if url.endswith("/auth/login"):
            state["logins"] += 1
            return (200, {"accessToken": f"t{state['logins']}"})
        return 401, None
    ka = demo_ops.KeepAlive("http://gw", "admin", "pw", http)
    assert ka.tick() == 0 and ka._token is None       # token dropped, next tick logs in again
    bad = demo_ops.KeepAlive("http://gw", "admin", "pw", lambda *a: (401, None))
    assert bad.tick() == 0 and "login failed" in bad.view()["lastError"]


def test_keepalive_cannot_be_enabled_without_credentials():
    ka = demo_ops.KeepAlive("http://gw", "admin", None)
    with pytest.raises(demo_ops.OpsError):
        ka.set_enabled(True)


@pytest.fixture()
def secured_server(monkeypatch):
    monkeypatch.setattr(control.Handler, "require_admin", True)
    monkeypatch.setattr(control, "verify_admin", lambda auth: auth == "Bearer good")
    monkeypatch.setattr(demo_ops, "resilience_set", lambda action: {"service": "allocation-service", "state": "DOWN", "action": action})
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), control.Handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{httpd.server_address[1]}"
    httpd.shutdown()


def post(base, path, body, token=None):
    req = urllib.request.Request(base + path, method="POST", data=json.dumps(body).encode(), headers={"Content-Type": "application/json", **({"Authorization": token} if token else {})})
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def test_every_post_needs_an_admin_token_when_served(secured_server):
    for path, body in [("/demo/resilience", {"action": "down"}), ("/demo/keepalive", {"enabled": False}), ("/runs", {"scenario": "real-flow"})]:
        assert post(secured_server, path, body)[0] == 403                    # no token
        assert post(secured_server, path, body, "Bearer operator")[0] == 403  # not an admin token
    code, body = post(secured_server, "/demo/resilience", {"action": "down"}, "Bearer good")
    assert code == 200 and body["service"] == "allocation-service"


def test_demo_telemetry_publishes_one_monotonic_reading_per_charging_session_and_stops_at_the_requested_energy():
    sent = []
    sess = {"items": [{"sessionId": "11111111-1111-1111-1111-111111111111", "chargerId": "22222222-2222-2222-2222-222222222222", "allocatedPowerKw": 20.0,
                       "energyRequestedKwh": 36.0, "deliveredEnergyKwh": 0.0, "initialSocPercent": 20, "targetSocPercent": 80},
                      {"sessionId": "33333333-3333-3333-3333-333333333333", "chargerId": None, "allocatedPowerKw": 5.0, "energyRequestedKwh": 10.0}]}

    def http(method, url, body, token):
        return (200, {"accessToken": "t"}) if url.endswith("/auth/login") else (200, sess)
    dt = demo_ops.DemoTelemetry("http://gw", "admin", "pw", sent.append, http, interval_sec=3.0, speed=60.0)
    assert dt.tick(now=1000) == 1                      # the session without a charger gets nothing
    p = sent[0]["payload"]
    assert sent[0]["eventType"] == "meter.reading.recorded" and p["powerKw"] == 20.0
    assert p["cumulativeEnergyKwh"] == 1.0              # 20 kW for 3 s x 60 = 3 simulated minutes
    assert p["socPercent"] == 21.67                  # 1 kWh of 36 kWh across the 20 -> 80 % span
    dt.tick(now=1003)
    assert sent[1]["payload"]["seq"] > p["seq"] and sent[1]["payload"]["cumulativeEnergyKwh"] > 1.0
    for i in range(200):
        dt.tick(now=1010 + i * 3)
    last = sent[-1]["payload"]
    assert last["cumulativeEnergyKwh"] == 36.0 and last["socPercent"] == 80.0     # never beyond the requested energy / target


def test_demo_telemetry_cannot_be_enabled_without_credentials():
    with pytest.raises(demo_ops.OpsError):
        demo_ops.DemoTelemetry("http://gw", "admin", None).set_enabled(True)
