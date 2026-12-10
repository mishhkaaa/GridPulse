"""Keep ONE station ONLINE while you demo in the dashboard (stations go OFFLINE after 15 s without a heartbeat).

    cd <repo root>; set -a; . ./.env; set +a; python viva-prep/keep_station_online.py [stationId]

Without an argument it uses the station named DEMO-station-... that demo_one_session.py created most recently.
Leave it running in its own terminal; press Ctrl+C to stop (the station then goes offline by itself after 15 s).
Needs the gateway port-forward on 127.0.0.1:8080 and GRIDPULSE_ADMIN_PASSWORD. Prints no secrets.
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

GW = os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080")


def call(method, path, body=None, token=None):
    h = {"Content-Type": "application/json"}
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(GW + path, method=method, headers=h, data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None
    except OSError:
        return 0, None


def login():
    s, d = call("POST", "/api/v1/auth/login", {"username": "admin", "password": os.environ["GRIDPULSE_ADMIN_PASSWORD"]})
    if s != 200:
        sys.exit(f"login failed (HTTP {s}); is the gateway port-forward running and .env loaded?")
    return d["accessToken"]


def main():
    if "GRIDPULSE_ADMIN_PASSWORD" not in os.environ:
        sys.exit("run first: set -a; . ./.env; set +a")
    tok = login()
    sid = sys.argv[1] if len(sys.argv) > 1 else None
    if not sid:
        s, d = call("GET", "/api/v1/stations?size=200", token=tok)
        demo = [x for x in (d or {}).get("stations") or (d or {}).get("items") or [] if x["name"].startswith("DEMO-station-")]
        if not demo:
            sys.exit("no DEMO-station found; run viva-prep/demo_one_session.py first, or pass a stationId")
        demo.sort(key=lambda x: x.get("createdAt", ""))
        sid = demo[-1]["stationId"]
    print(f"keeping station {sid} online (heartbeat every 5 s). Ctrl+C to stop.")
    call("POST", f"/api/v1/stations/{sid}/online", token=tok)
    while True:
        s, _ = call("POST", f"/api/v1/stations/{sid}/heartbeat", token=tok)
        if s == 401:
            tok = login()
        print(time.strftime("%H:%M:%S"), "heartbeat ->", s, flush=True)
        time.sleep(5)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("stopped")
