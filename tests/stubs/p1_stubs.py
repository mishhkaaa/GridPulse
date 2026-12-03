#!/usr/bin/env python3
"""STUBS of Person 1's services (Grid Capacity :8083, Charging Session :8085, plus the allocation step) for STANDALONE Person 2 work.

NOT the real services. They implement just enough of the public contracts (docs/contracts/openapi, docs/contracts/events) to let
Vehicle/Station/Metering/Incident & Recovery and the simulator run end to end. Every event they publish is validated against the
authoritative JSON Schema before sending, so the stubs cannot drift from the contract. There is no capacity algorithm here:
a fixed grant is given (default 7.2 kW) and sessions are not capacity-limited except by simple proportional curtailment.

    python tests/stubs/p1_stubs.py --kafka localhost:9092 --station-url http://127.0.0.1:8082
"""
from __future__ import annotations

import argparse
import json
import re
import threading
import time
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import httpx
from confluent_kafka import Consumer, Producer
from jsonschema import Draft202012Validator

ROOT = Path(__file__).resolve().parents[2]
SCHEMAS = ROOT / "docs" / "contracts" / "events" / "schemas"
T_SESSION, T_GRID = "gridpulse.session.events.v1", "gridpulse.grid.events.v1"
T_STATION, T_PROGRESS = "gridpulse.station.events.v1", "gridpulse.metering.progress.v1"
TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}


def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


class Stubs:
    def __init__(self, kafka: str, station_url: str, grant_kw: float):
        self.lock = threading.RLock()
        self.feeders: dict[str, dict] = {}
        self.sessions: dict[str, dict] = {}
        self.idem: dict[str, tuple[int, dict]] = {}
        self.grant_kw = grant_kw
        self.station_url = station_url.rstrip("/")
        self.http = httpx.Client(timeout=3.0)
        self.producer = Producer({"bootstrap.servers": kafka, "acks": "all", "enable.idempotence": True})
        self.kafka = kafka
        self.validators: dict[str, Draft202012Validator] = {}
        self.stop = threading.Event()

    # ------------------------------------------------------------ events (schema-validated)
    def emit(self, topic: str, key: str, etype: str, producer: str, agg_type: str, agg_id: str, payload: dict) -> None:
        ev = {"eventId": str(uuid.uuid4()), "eventType": etype, "schemaVersion": 1, "occurredAt": now(), "producer": producer, "aggregateType": agg_type,
              "aggregateId": agg_id, "correlationId": str(uuid.uuid4()), "causationId": None, "payload": payload}
        v = self.validators.setdefault(etype, Draft202012Validator(json.loads((SCHEMAS / f"{etype}.v1.schema.json").read_text(encoding="utf-8"))))
        errs = [e.message for e in v.iter_errors(ev)]
        if errs:
            raise AssertionError(f"stub produced a contract-violating {etype}: {errs}")
        self.producer.produce(topic, key=key.encode(), value=json.dumps(ev).encode())
        self.producer.poll(0)

    def session_event(self, etype: str, s: dict, **extra) -> None:
        base = {"sessionId": s["sessionId"]}
        if etype in ("charging.completed", "charging.cancelled", "charging.failed"):
            base.update(vehicleId=s["vehicleId"], stationId=s.get("stationId"), chargerId=s.get("chargerId"), feederId=s.get("feederId"), reservationId=s.get("reservationId"))
        self.emit(T_SESSION, s["sessionId"], etype, "Charging Session Service", "Session", s["sessionId"], {**base, **extra})

    # ------------------------------------------------------------ the "allocation + session" behaviour of the real P1 services
    def allocate(self, s: dict) -> None:
        """Pick an available charger through the REAL Station API (claim), grant a fixed power, start charging. No capacity algorithm."""
        try:
            stations = self.http.get(f"{self.station_url}/api/v1/stations", params={"size": 200, "status": "ONLINE"}).json()["items"]
        except Exception:
            self._wait(s, "station service unavailable"); return
        pref = s.get("_prefStation")
        stations.sort(key=lambda st: (st["stationId"] != pref, st["stationId"]))
        for st in stations:
            for c in st["chargers"]:
                if c["status"] != "AVAILABLE":
                    continue
                r = self.http.post(f"{self.station_url}/api/v1/chargers/{c['chargerId']}/claims", json={"sessionId": s["sessionId"], "ttlSec": 60})
                if r.status_code in (200, 201):
                    self._start(s, st, c)
                    return
        self._wait(s, "no charger available")

    def _wait(self, s: dict, why: str) -> None:
        with self.lock:
            if s["status"] in ("REQUESTED",):
                s["status"], s["statusReason"] = "WAITING", why
            s["updatedAt"] = now()

    def _start(self, s: dict, st: dict, c: dict) -> None:
        with self.lock:
            if s["status"] in TERMINAL:
                return
            s.update(status="CHARGING", stationId=st["stationId"], chargerId=c["chargerId"], feederId=st["feederId"], reservationId=str(uuid.uuid4()),
                     allocatedPowerKw=self.grant_kw, energyRequestedKwh=round(60.0 * (s["targetSocPercent"] - s["initialSocPercent"]) / 100.0, 3),
                     startedAt=now(), updatedAt=now(), version=s["version"] + 1)
            s["_grant"] = self.grant_kw
            self.session_event("charging.started", s, vehicleId=s["vehicleId"], stationId=s["stationId"], chargerId=s["chargerId"], feederId=s["feederId"],
                               reservationId=s["reservationId"], allocatedPowerKw=s["allocatedPowerKw"], energyRequestedKwh=s["energyRequestedKwh"], startedAt=s["startedAt"])

    def retry_waiting(self) -> None:
        with self.lock:
            waiting = [s for s in self.sessions.values() if s["status"] == "WAITING"]
        for s in waiting:
            with self.lock:
                s["status"] = "REQUESTED"
            self.allocate(s)

    def committed_kw(self, feeder_id: str) -> float:
        return sum(s["allocatedPowerKw"] or 0 for s in self.sessions.values() if s["status"] in ("CHARGING", "PAUSED") and s.get("feederId") == feeder_id)

    # ------------------------------------------------------------ Kafka consumers: station + progress events
    def consume(self) -> None:
        c = Consumer({"bootstrap.servers": self.kafka, "group.id": "p1-stubs-" + uuid.uuid4().hex[:6], "auto.offset.reset": "latest", "enable.auto.commit": True})
        c.subscribe([T_STATION, T_PROGRESS])
        while not self.stop.is_set():
            m = c.poll(0.5)
            if m is None or m.error():
                continue
            try:
                ev = json.loads(m.value())
                p = ev["payload"]
                if ev["eventType"] == "station.offline":
                    self.on_station(p["stationId"], offline=True)
                elif ev["eventType"] == "station.online":
                    self.on_station(p["stationId"], offline=False)
                    self.retry_waiting()
                elif ev["eventType"] == "meter.progress.updated":
                    self.on_progress(p)
            except Exception as e:  # noqa: BLE001
                print("stub consumer error:", e, flush=True)
        c.close()

    def on_station(self, station_id: str, offline: bool) -> None:
        with self.lock:
            for s in self.sessions.values():
                if s.get("stationId") != station_id:
                    continue
                if offline and s["status"] == "CHARGING":
                    s["status"], s["updatedAt"] = "PAUSED", now()
                    self.session_event("charging.paused", s, reason="STATION_OFFLINE", pausedAt=now(), reservationRetained=True)
                elif not offline and s["status"] == "PAUSED":
                    s["status"], s["updatedAt"] = "CHARGING", now()
                    self.session_event("charging.resumed", s, allocatedPowerKw=s["allocatedPowerKw"], resumedAt=now())

    def on_progress(self, p: dict) -> None:
        with self.lock:
            s = self.sessions.get(p["sessionId"])
            if not s or s["status"] != "CHARGING":
                return
            s["deliveredEnergyKwh"], s["currentSocPercent"] = p["deliveredEnergyKwh"], p["socPercent"]
            if p["deliveredEnergyKwh"] >= (s["energyRequestedKwh"] or 1e9):
                s.update(status="COMPLETED", endedAt=now(), updatedAt=now())
                self.session_event("charging.completed", s, deliveredEnergyKwh=p["deliveredEnergyKwh"], finalSocPercent=p["socPercent"], completedAt=now())

    # ------------------------------------------------------------ HTTP (public contract subset)
    def public(self, s: dict) -> dict:
        return {k: v for k, v in s.items() if not k.startswith("_")}

    def feeder_view(self, f: dict) -> dict:
        c = round(self.committed_kw(f["feederId"]), 3)
        return {**f, "committedKw": c, "availableKw": round(f["capacityKw"] - c, 3)}


def page(items: list, q: dict) -> dict:
    p, size = int(q.get("page", ["0"])[0]), min(200, int(q.get("size", ["20"])[0]))
    return {"items": items[p * size:(p + 1) * size], "page": p, "size": size, "totalItems": len(items), "totalPages": max(1, -(-len(items) // size)) if items else 0}


def make_handler(st: Stubs):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        def log_message(self, *a): pass

        def _send(self, status: int, body=None):
            data = json.dumps(body).encode() if body is not None else b""
            self.send_response(status)
            self.send_header("Content-Type", "application/json" if status < 400 else "application/problem+json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _problem(self, status, code, detail):
            self._send(status, {"type": f"urn:gridpulse:error:{code.lower().replace('_', '-')}", "title": code, "status": status, "detail": detail, "code": code,
                                "correlationId": str(uuid.uuid4()), "timestamp": now()})

        def _body(self):
            n = int(self.headers.get("Content-Length", 0))
            return json.loads(self.rfile.read(n)) if n else {}

        def do_GET(self): self._route("GET")
        def do_POST(self): self._route("POST")
        def do_PUT(self): self._route("PUT")
        def do_DELETE(self): self._route("DELETE")

        def _route(self, method):
            u = urlparse(self.path)
            q, path = parse_qs(u.query), u.path
            try:
                body = self._body() if method in ("POST", "PUT") else {}
                with st.lock:
                    self._handle(method, path, q, body)
            except Exception as e:  # noqa: BLE001
                self._problem(500, "INTERNAL_ERROR", str(e))

        def _idem(self, key_scope, fn):
            key = self.headers.get("Idempotency-Key")
            if key and (key_scope, key) in st.idem:
                status, b = st.idem[(key_scope, key)]
                return self._send(200 if status == 201 else 200, b)
            status, b = fn()
            if key:
                st.idem[(key_scope, key)] = (status, b)
            self._send(status, b)

        def _handle(self, m, path, q, body):
            # ---------------- Grid Capacity (stub)
            if path == "/api/v1/feeders" and m == "POST":
                def create():
                    fid = str(uuid.uuid4())
                    f = {"feederId": fid, "name": body["name"], "capacityKw": float(body["capacityKw"]), "version": 0, "updatedAt": now()}
                    st.feeders[fid] = f
                    return 201, st.feeder_view(f)
                return self._idem("feeder", create)
            if path == "/api/v1/feeders" and m == "GET":
                return self._send(200, page([st.feeder_view(f) for f in st.feeders.values()], q))
            mm = re.fullmatch(r"/api/v1/feeders/([^/]+)(/capacity|/audit)?", path)
            if mm:
                f = st.feeders.get(mm.group(1))
                if not f:
                    return self._problem(404, "NOT_FOUND", "feeder")
                if mm.group(2) == "/audit":
                    c = round(st.committed_kw(f["feederId"]), 3)
                    return self._send(200, {"feederId": f["feederId"], "capacityKw": f["capacityKw"], "storedCommittedKw": c, "recomputedCommittedKw": c, "consistent": c <= f["capacityKw"]})
                if mm.group(2) == "/capacity" and m == "PUT":
                    prev, new = f["capacityKw"], float(body["capacityKw"])
                    committed = st.committed_kw(f["feederId"])
                    curtailed = new < committed
                    if curtailed:  # proportional curtailment: the real service curtails by priority; the stub only needs a visible effect
                        ratio = new / committed
                        for s in st.sessions.values():
                            if s["status"] in ("CHARGING", "PAUSED") and s.get("feederId") == f["feederId"]:
                                old = s["allocatedPowerKw"]
                                s["allocatedPowerKw"] = round(old * ratio, 3)
                                st.emit(T_GRID, f["feederId"], "grid.reservation.adjusted", "Grid Capacity Service", "Feeder", f["feederId"],
                                        {"reservationId": s["reservationId"], "sessionId": s["sessionId"], "feederId": f["feederId"], "previousKw": old, "newKw": s["allocatedPowerKw"], "reason": "CAPACITY_CURTAILMENT"})
                    f.update(capacityKw=new, version=f["version"] + 1, updatedAt=now())
                    c2 = round(st.committed_kw(f["feederId"]), 3)
                    st.emit(T_GRID, f["feederId"], "grid.capacity.changed", "Grid Capacity Service", "Feeder", f["feederId"],
                            {"feederId": f["feederId"], "feederVersion": f["version"], "previousCapacityKw": prev, "newCapacityKw": new, "committedKw": c2,
                             "availableKw": round(max(0.0, new - c2), 3), "reason": body.get("reason", "CONFIGURED"), "curtailmentApplied": curtailed})
                    return self._send(200, {"feeder": st.feeder_view(f), "curtailmentApplied": curtailed, "adjustedReservations": 0, "releasedReservations": 0})
                return self._send(200, st.feeder_view(f))
            if path == "/api/v1/reservations" and m == "GET":
                want = q.get("status", ["CONFIRMED"])[0]
                items = [{"reservationId": s["reservationId"], "requestId": s["reservationId"], "sessionId": s["sessionId"], "feederId": s["feederId"], "grantedKw": s["allocatedPowerKw"],
                          "minKw": 1.0, "priority": 30, "status": "CONFIRMED", "createdAt": s["startedAt"]}
                         for s in st.sessions.values() if s["status"] in ("CHARGING", "PAUSED")] if want == "CONFIRMED" else []
                return self._send(200, page(items, q))
            mm = re.fullmatch(r"/api/v1/reservations/([^/]+)", path)
            if mm and m == "GET":
                s = next((x for x in st.sessions.values() if x.get("reservationId") == mm.group(1)), None)
                if not s:
                    return self._problem(404, "NOT_FOUND", "reservation")
                active = s["status"] in ("CHARGING", "PAUSED")
                return self._send(200, {"reservationId": mm.group(1), "requestId": mm.group(1), "sessionId": s["sessionId"], "feederId": s["feederId"], "grantedKw": s["allocatedPowerKw"],
                                        "minKw": 1.0, "priority": 30, "status": "CONFIRMED" if active else "RELEASED", "createdAt": s["startedAt"]})
            if mm and m == "DELETE":
                return self._send(204)
            # ---------------- Charging Session (stub)
            if path == "/api/v1/sessions" and m == "POST":
                def create():
                    sid = str(uuid.uuid4())
                    s = {"sessionId": sid, "vehicleId": body["vehicleId"], "status": "REQUESTED", "statusReason": None, "stationId": None, "chargerId": None, "feederId": None,
                         "reservationId": None, "allocatedPowerKw": None, "energyRequestedKwh": None, "deliveredEnergyKwh": 0, "currentSocPercent": body["initialSocPercent"],
                         "initialSocPercent": body["initialSocPercent"], "targetSocPercent": body["targetSocPercent"], "departureAt": body["departureAt"], "attempt": 1,
                         "version": 0, "createdAt": now(), "updatedAt": now(), "startedAt": None, "endedAt": None, "_prefStation": body.get("stationId")}
                    st.sessions[sid] = s
                    st.emit(T_SESSION, sid, "charging.requested", "Charging Session Service", "Session", sid,
                            {"sessionId": sid, "vehicleId": s["vehicleId"], "stationId": body.get("stationId"), "initialSocPercent": s["initialSocPercent"],
                             "targetSocPercent": s["targetSocPercent"], "departureAt": s["departureAt"], "attempt": 1, "requestedAt": now()})
                    threading.Thread(target=st.allocate, args=(s,), daemon=True).start()   # "Allocation" works asynchronously, like the real flow
                    return 202, st.public(s)
                return self._idem("session", create)
            if path == "/api/v1/sessions" and m == "GET":
                items = list(st.sessions.values())
                if q.get("activeOnly", ["false"])[0] == "true":
                    items = [s for s in items if s["status"] not in TERMINAL]
                if "status" in q:
                    items = [s for s in items if s["status"] == q["status"][0]]
                return self._send(200, page([st.public(s) for s in items], q))
            mm = re.fullmatch(r"/api/v1/sessions/([^/]+)(/cancel)?", path)
            if mm:
                s = st.sessions.get(mm.group(1))
                if not s:
                    return self._problem(404, "NOT_FOUND", "session")
                if mm.group(2) == "/cancel" and m == "POST":
                    if s["status"] == "CANCELLED":
                        return self._send(200, st.public(s))
                    if s["status"] in TERMINAL:
                        return self._problem(409, "INVALID_STATE_TRANSITION", f"session is {s['status']}")
                    prev = s["status"]
                    s.update(status="CANCELLED", endedAt=now(), updatedAt=now())
                    st.session_event("charging.cancelled", s, reason=body.get("reason", "USER_CANCELLED"), previousStatus=prev, cancelledAt=now())
                    return self._send(200, st.public(s))
                return self._send(200, st.public(s))
            return self._problem(404, "NOT_FOUND", "no such endpoint in the stub")
    return H


class ExclusiveServer(ThreadingHTTPServer):
    # On Windows SO_REUSEADDR lets a SECOND process bind the same port and silently split traffic between two stubs with separate state.
    allow_reuse_address = False


def serve(port: int, handler):
    srv = ExclusiveServer(("0.0.0.0", port), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--kafka", default="127.0.0.1:9092")
    ap.add_argument("--station-url", default="http://127.0.0.1:8082")
    ap.add_argument("--grid-port", type=int, default=8083)
    ap.add_argument("--session-port", type=int, default=8085)
    ap.add_argument("--grant-kw", type=float, default=7.2)
    a = ap.parse_args()
    st = Stubs(a.kafka, a.station_url, a.grant_kw)
    h = make_handler(st)
    serve(a.grid_port, h)
    serve(a.session_port, h)
    threading.Thread(target=st.consume, daemon=True).start()
    print(f"P1 STUBS (not the real services) listening: grid :{a.grid_port}, session :{a.session_port}; kafka {a.kafka}; station {a.station_url}", flush=True)
    try:
        while True:
            time.sleep(5)
            st.retry_waiting()
            st.producer.flush(0)
    except KeyboardInterrupt:
        st.stop.set()
        st.producer.flush(5)
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
