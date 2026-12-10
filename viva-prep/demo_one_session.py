"""Run ONE charging session by hand through the API gateway, narrating every step (for the evaluation demo).

    cd <repo root>; set -a; . ./.env; set +a; python viva-prep/demo_one_session.py

Needs: the gateway port-forward on 127.0.0.1:8080 and GRIDPULSE_ADMIN_PASSWORD in the environment. It prints no secrets.
It creates its own feeder, station, charger and vehicle (clearly named DEMO-...), so it never touches existing data,
and it cancels the session at the end so the power and the charger are released.
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone

GW = os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080")


def call(method, path, body=None, token=None):
    headers = {"Content-Type": "application/json", "Idempotency-Key": str(uuid.uuid4())}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(GW + path, method=method, headers=headers, data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, None


def step(n, text):
    print(f"\n=== STEP {n}: {text}")


def show(label, value):
    print(f"    {label}: {value}")


def main():
    pw = os.environ.get("GRIDPULSE_ADMIN_PASSWORD")
    if not pw:
        sys.exit("GRIDPULSE_ADMIN_PASSWORD is not set (run: set -a; . ./.env; set +a)")
    tag = uuid.uuid4().hex[:5].upper()

    step(1, "Without a token the gateway refuses us (authentication is checked at the gateway)")
    s, _ = call("GET", "/api/v1/vehicles")
    show("GET /api/v1/vehicles, no token -> HTTP", s)

    step(2, "Log in and get a JWT")
    s, d = call("POST", "/api/v1/auth/login", {"username": "admin", "password": pw})
    show("POST /api/v1/auth/login -> HTTP", s)
    tok = d["accessToken"]
    show("token received (first 20 chars only)", tok[:20] + "...")

    step(3, "Create a power feeder (Grid Capacity service, database grid_db) - 50 kW")
    s, feeder = call("POST", "/api/v1/feeders", {"name": f"DEMO-feeder-{tag}", "capacityKw": 50}, tok)
    show("HTTP", s)
    show("feederId", feeder["feederId"])

    step(4, "Create a station with one 22 kW charger (Station service, database station_db)")
    s, st = call("POST", "/api/v1/stations", {"name": f"DEMO-station-{tag}", "feederId": feeder["feederId"],
                                              "chargers": [{"maxPowerKw": 22, "connectorType": "CCS2"}]}, tok)
    show("HTTP", s)
    station_id = st["stationId"]
    show("stationId", station_id)
    call("POST", f"/api/v1/stations/{station_id}/heartbeat", None, tok)

    step(5, "Register a vehicle (Vehicle service, database vehicle_db)")
    s, v = call("POST", "/api/v1/vehicles", {"registrationNumber": f"DEMO-{tag}", "batteryCapacityKwh": 60, "maxChargePowerKw": 22,
                                             "connectorType": "CCS2", "priorityClass": "STANDARD"}, tok)
    show("HTTP", s)
    vid = v["vehicleId"]
    show("vehicleId", vid)

    step(6, "Request a charging session (Charging Session service, database session_db)")
    dep = (datetime.now(timezone.utc) + timedelta(hours=4)).strftime("%Y-%m-%dT%H:%M:%SZ")
    s, sess = call("POST", "/api/v1/sessions", {"vehicleId": vid, "stationId": station_id, "initialSocPercent": 20, "targetSocPercent": 80, "departureAt": dep}, tok)
    show("HTTP", s)
    sid = sess["sessionId"]
    show("sessionId", sid)
    show("first status", sess.get("status"))
    print("    From here the work happens by itself: Kafka event -> Allocation -> (sync calls to Grid + Station) -> Kafka event -> Session")

    step(7, "Watch the session state change (poll every 2 s, up to 60 s)")
    last, end = None, time.time() + 60
    while time.time() < end:
        s, cur = call("GET", f"/api/v1/sessions/{sid}", None, tok)
        status = cur.get("status") if cur else f"HTTP {s}"
        if status != last:
            show(time.strftime("%H:%M:%S"), status)
            last = status
        if status in ("CHARGING", "COMPLETED", "FAILED", "CANCELLED"):
            break
        time.sleep(2)

    step(8, "Evidence from each service that took part")
    s, tr = call("GET", f"/api/v1/sessions/{sid}/transitions", None, tok)
    show("session transitions (Session service)", " -> ".join(t.get("toStatus", "?") for t in (tr or {}).get("items", tr or [])) if tr else s)
    s, al = call("GET", f"/api/v1/allocations?sessionId={sid}", None, tok)
    for a in (al or {}).get("items", []):
        show("allocation (Allocation service)", f"{a.get('outcome')} proposed {a.get('proposedPowerKw')} kW, granted {a.get('grantedPowerKw')} kW")
    s, rs = call("GET", f"/api/v1/reservations?sessionId={sid}", None, tok)
    for r in (rs or {}).get("items", []):
        show("reservation (Grid service)", f"{r.get('status')} {r.get('grantedKw')} kW")
    s, cl = call("GET", f"/api/v1/claims?sessionId={sid}", None, tok)
    for c in (cl or {}).get("items", []):
        show("charger claim (Station service)", c.get("status"))
    s, fe = call("GET", f"/api/v1/feeders/{feeder['feederId']}", None, tok)
    show("feeder committedKw / capacityKw (must never exceed)", f"{fe.get('committedKw')} / {fe.get('capacityKw')}")

    step(9, "Clean up: cancel the session so the power and charger are released")
    s, _ = call("POST", f"/api/v1/sessions/{sid}/cancel", {"reason": "demo finished"}, tok)
    show("cancel -> HTTP", s)
    time.sleep(6)
    s, fe = call("GET", f"/api/v1/feeders/{feeder['feederId']}", None, tok)
    show("committedKw after cancel", fe.get("committedKw"))
    print(f"\nIDs to use in the database demo:\n  sessionId={sid}\n  vehicleId={vid}\n  feederId={feeder['feederId']}\n  stationId={station_id}")


if __name__ == "__main__":
    main()
