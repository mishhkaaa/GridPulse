"""Domain-simulation runner: executes a deterministic plan against the real public APIs and plays the role of the hardware.

Principles
* The simulator never decides outcomes. It requests sessions and then LEARNS (GET /sessions/{id}) whether and where charging starts and
  how much power was granted; it emits telemetry only while the authoritative service says CHARGING, bounded by the granted kW.
* Completion is decided by the services (Metering progress -> Session), never by the simulator.
* Faults are injected only through public fault/ops endpoints; "hardware" failures (outage, faulted charger) also silence the simulated devices.
"""
from __future__ import annotations

import json
import threading
import time
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from . import scenario as scn_mod
from .api import Api
from .clock import SimClock, iso
from .physics import advance, charging_power_kw
from .plan import SETUP_T, Action, Plan
from .telemetry import build_reading

TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}


class SetupError(RuntimeError):
    pass


@dataclass
class SimSession:
    entity: str
    vehicle_idx: int
    session_id: str
    soc: float
    battery_kwh: float
    vehicle_max_kw: float
    correlation_id: str
    status: str = "REQUESTED"
    charger_id: str | None = None
    station_id: str | None = None
    granted_kw: float = 0.0
    seq: int = 0
    cumulative_kwh: float = 0.0
    faulted_charger: str | None = None

    @property
    def terminal(self) -> bool:
        return self.status in TERMINAL


class ActionLog:
    """actions.ndjson - one JSON object per executed action (docs/contracts/simulator: output files)."""

    def __init__(self, path: Path | None):
        self._f = path.open("w", encoding="utf-8") if path else None
        self._lock = threading.Lock()

    def write(self, **row: Any) -> None:
        if self._f:
            with self._lock:
                self._f.write(json.dumps(row, separators=(",", ":")) + "\n")
                self._f.flush()

    def close(self) -> None:
        if self._f:
            self._f.close()


class Runner:
    def __init__(self, scn: dict, plan: Plan, api: Api, producer, clock: SimClock, out_dir: Path | None = None, run_tag: str | None = None):
        self.scn, self.plan, self.api, self.producer, self.clock = scn, plan, api, producer, clock
        self.run_id = str(uuid.uuid4())
        self.run_tag = run_tag or uuid.uuid4().hex[:4]
        self.out_dir = out_dir
        if out_dir:
            out_dir.mkdir(parents=True, exist_ok=True)
        self.log = ActionLog(out_dir / "actions.ndjson" if out_dir else None)
        tel = scn.get("telemetry", {})
        self.reading_interval = float(tel.get("readingIntervalSimSec", 30))
        self.load_multiplier = int(tel.get("loadMultiplier", 1))
        self.heartbeat_interval = float(tel.get("heartbeatIntervalWallSec", 5))
        self.feeders: dict[int, str] = {}
        self.feeder_nominal_kw: dict[int, float] = {}
        self.stations: dict[int, str] = {}
        self.charger_max_kw: dict[str, float] = {}
        self.station_chargers: dict[int, list[str]] = {}
        self.vehicles: dict[int, dict] = {}
        self.sessions: dict[str, SimSession] = {}
        self.stations_down: set[int] = set()
        self.faulted_chargers: set[str] = set()
        self.counts = {"vehiclesRegistered": 0, "stationsRegistered": 0, "feedersCreated": 0, "sessionsRequested": 0, "sessionsCancelled": 0,
                       "faultsInjected": 0, "telemetryReadingsSent": 0, "telemetrySendErrors": 0}
        self._lock = threading.RLock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._poll_cursor = 0
        self.wall_started: datetime | None = None
        self.wall_finished: datetime | None = None

    # ------------------------------------------------------------------ setup
    def setup(self) -> None:
        """Registers feeders, stations and vehicles through the public APIs. Any failure aborts: a run on a half-built topology is meaningless."""
        for a in [x for x in self.plan.actions if x.sim_t == SETUP_T]:
            self.execute(a)

    # ------------------------------------------------------------------ plan execution
    def execute(self, a: Action) -> None:
        t0 = time.perf_counter()
        status, err = None, None
        try:
            status = getattr(self, f"_do_{a.kind}")(a)
        except SetupError:
            raise
        except Exception as e:  # noqa: BLE001  one failing action must not stop the whole run
            err = f"{type(e).__name__}: {e}"
        self.log.write(simTime=a.sim_t, wallTime=iso(self.clock.utc_now()), kind=a.kind, entityId=a.entity, status=status,
                       latencyMs=round((time.perf_counter() - t0) * 1000, 3), **({"error": err} if err else {}))

    @staticmethod
    def _idx(entity: str) -> int:
        return int(entity.split(":")[1])

    def _need(self, r, what: str) -> dict:
        if not r.ok or not isinstance(r.body, dict):
            raise SetupError(f"setup failed: {what} -> HTTP {r.status} {r.body}")
        return r.body

    def _do_create_feeder(self, a: Action) -> int:
        r = self.api.create_feeder(a.params["name"] + f" [{self.run_tag}]", a.params["capacityKw"])
        i = self._idx(a.entity)
        self.feeders[i] = self._need(r, f"create feeder {i}")["feederId"]
        self.feeder_nominal_kw[i] = a.params["capacityKw"]
        self.counts["feedersCreated"] += 1
        return r.status

    def _do_create_station(self, a: Action) -> int:
        r = self.api.create_station(a.params["name"] + f" [{self.run_tag}]", self.feeders[a.params["feederIndex"]], a.params["chargers"])
        body = self._need(r, f"create station {a.entity}")
        self.stations[self._idx(a.entity)] = body["stationId"]
        self.station_chargers[self._idx(a.entity)] = [c["chargerId"] for c in body.get("chargers", [])]
        for c in body.get("chargers", []):
            self.charger_max_kw[c["chargerId"]] = float(c["maxPowerKw"])
        self.counts["stationsRegistered"] += 1
        return r.status

    def _do_register_vehicle(self, a: Action) -> int:
        i = self._idx(a.entity)
        r = self.api.register_vehicle(f"SM-{self.run_tag}-{i:04d}", a.params["batteryCapacityKwh"], a.params["maxChargePowerKw"], a.params["connectorType"], a.params["priorityClass"])
        body = self._need(r, f"register vehicle {i}")
        self.vehicles[i] = {"id": body["vehicleId"], "battery": a.params["batteryCapacityKwh"], "max_kw": a.params["maxChargePowerKw"]}
        self.counts["vehiclesRegistered"] += 1
        return r.status

    def _do_request_session(self, a: Action) -> int:
        v = self.vehicles[a.params["vehicle"]]
        pref = a.params.get("stationPreference")
        station_id = self.stations.get(pref) if pref is not None else None
        dep = iso(self.clock.utc_at_sim(a.sim_t + a.params["dwellSimSec"]))
        r = self.api.request_session(v["id"], station_id, a.params["initialSocPercent"], a.params["targetSocPercent"], dep)
        if r.ok and isinstance(r.body, dict):
            with self._lock:
                self.sessions[a.entity] = SimSession(a.entity, a.params["vehicle"], r.body["sessionId"], a.params["initialSocPercent"], v["battery"], v["max_kw"],
                                                     correlation_id=str(uuid.uuid4()), status=r.body.get("status", "REQUESTED"))
            self.counts["sessionsRequested"] += 1
        return r.status

    def _active(self, entity: str) -> SimSession | None:
        s = self.sessions.get(entity)
        return s if s and not s.terminal else None

    def _do_disconnect(self, a: Action) -> int | None:
        s = self._active(a.entity)
        if not s:
            return None
        r = self.api.cancel_session(s.session_id, a.params.get("reason", "VEHICLE_DISCONNECTED"))
        self.counts["sessionsCancelled"] += 1 if r.ok else 0
        return r.status

    def _do_depart(self, a: Action) -> int | None:
        s = self._active(a.entity)
        if not s:
            return None
        r = self.api.cancel_session(s.session_id, "VEHICLE_DISCONNECTED")  # the driver leaves before the session finished
        self.counts["sessionsCancelled"] += 1 if r.ok else 0
        return r.status

    def _do_fault_charger(self, a: Action) -> int | None:
        s = self._active(a.entity)
        if not s or not s.charger_id:
            return None  # not charging anywhere yet: nothing to fault
        r = self.api.fault_charger(s.charger_id, a.params.get("reason", "HARDWARE_FAULT"))
        if r.ok:
            s.faulted_charger = s.charger_id
            self.faulted_chargers.add(s.charger_id)
            self.counts["faultsInjected"] += 1
        return r.status

    def _do_recover_charger(self, a: Action) -> int | None:
        s = self.sessions.get(a.entity)
        if not s or not s.faulted_charger:
            return None
        r = self.api.recover_charger(s.faulted_charger)
        if r.ok:
            self.faulted_chargers.discard(s.faulted_charger)
            s.faulted_charger = None
        return r.status

    def _do_derate_feeder(self, a: Action) -> int:
        i = self._idx(a.entity)
        r = self.api.set_capacity(self.feeders[i], round(self.feeder_nominal_kw[i] * a.params["fraction"], 3), "TRANSFORMER_DERATE")
        self.counts["faultsInjected"] += 1 if r.ok else 0
        return r.status

    def _do_restore_feeder(self, a: Action) -> int:
        i = self._idx(a.entity)
        return self.api.set_capacity(self.feeders[i], self.feeder_nominal_kw[i], "RESTORED").status

    def _do_outage_start(self, a: Action) -> int | None:
        i = self._idx(a.entity)
        self.stations_down.add(i)  # the hardware stops talking: no heartbeats, no telemetry
        self.counts["faultsInjected"] += 1
        return self.api.station_offline(self.stations[i]).status if a.params.get("mode") == "api-offline" else None

    def _do_outage_end(self, a: Action) -> int | None:
        i = self._idx(a.entity)
        self.stations_down.discard(i)
        if a.params.get("mode") == "api-offline":
            return self.api.station_online(self.stations[i]).status
        return self.api.heartbeat(self.stations[i]).status  # first heartbeat after the outage revives the station

    # ------------------------------------------------------------------ periodic behaviour (callable synchronously in tests)
    def heartbeat_tick(self) -> int:
        n = 0
        for i, sid in list(self.stations.items()):
            if i not in self.stations_down:
                self.api.heartbeat(sid)
                n += 1
        return n

    def poll_tick(self, max_polls: int = 100) -> int:
        with self._lock:
            live = [s for s in self.sessions.values() if not s.terminal]
        if not live:
            return 0
        n = 0
        for k in range(min(max_polls, len(live))):
            s = live[(self._poll_cursor + k) % len(live)]
            r = self.api.get_session(s.session_id)
            n += 1
            if r.ok and isinstance(r.body, dict):
                b = r.body
                s.status = b.get("status", s.status)
                s.charger_id = b.get("chargerId") or s.charger_id
                s.station_id = b.get("stationId") or s.station_id
                s.granted_kw = float(b.get("allocatedPowerKw") or 0.0)
        self._poll_cursor = (self._poll_cursor + n) % max(1, len(live))
        return n

    def _suppressed(self, s: SimSession) -> bool:
        if s.charger_id in self.faulted_chargers:
            return True
        for i, sid in self.stations.items():
            if i in self.stations_down and sid == s.station_id:
                return True
        return False

    def telemetry_tick(self) -> int:
        """One reading interval of simulated time for every session that the authoritative service reports as CHARGING."""
        sent = 0
        with self._lock:
            charging = [s for s in self.sessions.values() if s.status == "CHARGING" and s.charger_id and not self._suppressed(s)]
        sub_dt = self.reading_interval / self.load_multiplier
        for s in charging:
            charger_kw = self.charger_max_kw.get(s.charger_id, 350.0)
            for _ in range(self.load_multiplier):
                power = charging_power_kw(s.soc, s.granted_kw, s.vehicle_max_kw, charger_kw)
                s.soc, energy = advance(s.soc, power, sub_dt, s.battery_kwh)
                s.cumulative_kwh += energy
                s.seq += 1
                self.producer.send(build_reading(s.session_id, s.charger_id, s.seq, iso(self.clock.utc_now()), power, s.cumulative_kwh, s.soc, s.correlation_id))
                sent += 1
        self.counts["telemetryReadingsSent"] += sent
        return sent

    def _wait_for(self, a: Action, slice_wall: float = 0.5) -> bool:
        """Sleeps until the action's simulated time in short slices; returns False if the action became moot while waiting."""
        while self.clock.sim_now() < a.sim_t:
            if self._moot(a):
                return False
            remaining_wall = (a.sim_t - self.clock.sim_now()) / self.clock.speed
            self.clock._sleep(min(slice_wall, max(0.0, remaining_wall)))
        return not self._moot(a)

    def _moot(self, a: Action) -> bool:
        """True for a scheduled driver action (depart/disconnect) on a session that is already terminal. Sessions end by the SERVICES' decision."""
        if a.kind not in ("depart", "disconnect"):
            return False
        s = self.sessions.get(a.entity)
        return s is not None and s.terminal

    # ------------------------------------------------------------------ run
    def _loop(self, fn, wall_interval: float) -> None:
        while not self._stop.wait(wall_interval):
            try:
                fn()
            except Exception:  # noqa: BLE001
                pass

    def run(self, drain_wall_sec: float = 30.0) -> dict:
        self.wall_started = datetime.now(timezone.utc)
        self.setup()
        self.write_topology()
        self.clock.restart()
        tick_wall = max(0.02, self.clock.wall_seconds(self.reading_interval) / max(1, 1))
        for fn, iv in ((self.heartbeat_tick, self.heartbeat_interval), (lambda: self.poll_tick(), 1.0), (self.telemetry_tick, tick_wall)):
            t = threading.Thread(target=self._loop, args=(fn, iv), daemon=True)
            t.start()
            self._threads.append(t)
        try:
            for a in [x for x in self.plan.actions if x.sim_t != SETUP_T]:
                if not self._wait_for(a):
                    continue  # the service ended this session while we waited: its scheduled departure would only hold the run open
                self.execute(a)
            self.clock.sleep_until_sim(self.scn["durationSimSec"])
            deadline = time.monotonic() + drain_wall_sec
            while time.monotonic() < deadline and any(not s.terminal for s in self.sessions.values()):
                time.sleep(0.5)
        finally:
            self._stop.set()
            for t in self._threads:
                t.join(timeout=5)
            self.counts["telemetrySendErrors"] = getattr(self.producer, "errors", 0)
            try:
                self.producer.flush()
            finally:
                self.wall_finished = datetime.now(timezone.utc)
                self.log.close()
        return self.write_summary()

    def summary(self) -> dict:
        started = self.wall_started or datetime.now(timezone.utc)
        finished = self.wall_finished or datetime.now(timezone.utc)
        self.counts["telemetrySendErrors"] = getattr(self.producer, "errors", self.counts["telemetrySendErrors"])
        return {"runId": self.run_id, "scenarioName": self.scn["name"], "scenarioSha256": scn_mod.canonical_sha256(self.scn),
                "actionPlanSha256": self.plan.sha256, "seed": self.scn["seed"], "speed": self.scn["speed"], "wallStartedAt": iso(started),
                "wallFinishedAt": iso(finished), "simDurationSec": float(self.scn["durationSimSec"]), "counts": dict(self.counts), "http": self.api.metrics.summary()}

    def write_summary(self) -> dict:
        s = self.summary()
        if self.out_dir:
            (self.out_dir / "summary.json").write_text(json.dumps(s, indent=2) + "\n", encoding="utf-8")
            self.write_topology()
        return s

    def write_topology(self) -> None:
        """Logical index -> real id, so tests and chaos tooling can address "station:0" of this run (e.g. the station a scenario takes down).
        Written right after setup (while the run is in progress) and again at the end."""
        if not self.out_dir:
            return
        topo = {"runId": self.run_id, "runTag": self.run_tag, "feeders": {str(k): v for k, v in self.feeders.items()},
                "stations": {str(k): {"stationId": v, "chargerIds": self.station_chargers.get(k, [])} for k, v in self.stations.items()},
                "vehicles": {str(k): v["id"] for k, v in self.vehicles.items()}}
        (self.out_dir / "topology.json").write_text(json.dumps(topo, indent=2) + "\n", encoding="utf-8")
