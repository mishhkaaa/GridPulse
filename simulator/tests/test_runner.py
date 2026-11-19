import json
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator

from gridpulse_sim.api import Metrics, Result
from gridpulse_sim.clock import SimClock
from gridpulse_sim.plan import Action, build_plan
from gridpulse_sim.runner import Runner, SetupError

CONTRACTS = Path(__file__).resolve().parents[2] / "docs" / "contracts"


class FakeApi:
    """Stands in for the public APIs. Session status is controlled by the test, like the authoritative Session Service would."""

    def __init__(self):
        self.metrics = Metrics()
        self.calls: list[tuple] = []
        self.sessions: dict[str, dict] = {}
        self.fail = set()

    def _r(self, name, body=None, status=200):
        self.calls.append((name,))
        return Result(0 if name in self.fail else status, None if name in self.fail else body, 1.0)

    def create_feeder(self, name, cap):
        self.calls.append(("create_feeder", name, cap)); return Result(0 if "create_feeder" in self.fail else 201, None if "create_feeder" in self.fail else {"feederId": str(uuid.uuid4())}, 1)

    def create_station(self, name, feeder_id, chargers):
        self.calls.append(("create_station", feeder_id))
        return Result(201, {"stationId": str(uuid.uuid4()), "chargers": [{"chargerId": str(uuid.uuid4()), **c} for c in chargers]}, 1)

    def register_vehicle(self, reg, bat, kw, conn, prio):
        self.calls.append(("register_vehicle", reg)); return Result(201, {"vehicleId": str(uuid.uuid4())}, 1)

    def request_session(self, vehicle_id, station_id, initial, target, departure_at):
        sid = str(uuid.uuid4())
        self.sessions[sid] = {"sessionId": sid, "status": "REQUESTED", "chargerId": None, "stationId": None, "allocatedPowerKw": None}
        self.calls.append(("request_session", vehicle_id, station_id, departure_at)); return Result(202, dict(self.sessions[sid]), 1)

    def get_session(self, sid):
        self.calls.append(("get_session", sid)); return Result(200, dict(self.sessions[sid]), 1)

    def cancel_session(self, sid, reason):
        self.calls.append(("cancel_session", sid, reason)); self.sessions[sid]["status"] = "CANCELLED"; return Result(200, {}, 1)

    def fault_charger(self, cid, reason): self.calls.append(("fault_charger", cid, reason)); return Result(200, {}, 1)
    def recover_charger(self, cid): self.calls.append(("recover_charger", cid)); return Result(200, {}, 1)
    def heartbeat(self, sid): self.calls.append(("heartbeat", sid)); return Result(204, None, 1)
    def station_offline(self, sid): self.calls.append(("station_offline", sid)); return Result(200, {}, 1)
    def station_online(self, sid): self.calls.append(("station_online", sid)); return Result(200, {}, 1)
    def set_capacity(self, fid, cap, reason, v=None): self.calls.append(("set_capacity", fid, cap, reason)); return Result(200, {}, 1)

    def names(self, n): return [c for c in self.calls if c[0] == n]


class FakeProducer:
    def __init__(self): self.readings, self.errors = [], 0
    def send(self, r): self.readings.append(r)
    def flush(self, *a): return 0


class FakeTime:
    def __init__(self):
        self.t = 0.0
        self.base = datetime(2026, 11, 13, 9, 0, tzinfo=timezone.utc)
    def time(self): return self.t
    def sleep(self, s): self.t += s
    def utc(self): return self.base + timedelta(seconds=self.t)


@pytest.fixture
def rig(make, tmp_path):
    def build(**over):
        scn = make(**{"fleet.vehicles": 6, "telemetry.readingIntervalSimSec": 30, **over})
        ft, api, prod = FakeTime(), FakeApi(), FakeProducer()
        runner = Runner(scn, build_plan(scn), api, prod, SimClock(scn["speed"], ft.time, ft.sleep, ft.utc), tmp_path / "out", run_tag="t001")
        runner.setup()
        return runner, api, prod, ft
    return build


def start_charging(runner, api, entity="arrival:0", charger=None, station=None, kw=7.0):
    """Drive one session to CHARGING the way the authoritative service would, then let the runner learn it by polling."""
    runner.execute(Action(10.0, "request_session", entity, {"vehicle": 0, "stationPreference": None, "initialSocPercent": 20.0, "targetSocPercent": 80.0, "dwellSimSec": 7200}))
    s = runner.sessions[entity]
    charger = charger or next(iter(runner.charger_max_kw))
    api.sessions[s.session_id].update(status="CHARGING", chargerId=charger, stationId=station or list(runner.stations.values())[0], allocatedPowerKw=kw)
    runner.poll_tick()
    return s


def test_setup_builds_the_topology_through_the_public_api_only(rig):
    runner, api, _, _ = rig()
    assert runner.counts["feedersCreated"] == 2 and runner.counts["stationsRegistered"] == 4 and runner.counts["vehiclesRegistered"] == 6
    regs = [c[1] for c in api.names("register_vehicle")]
    assert len(set(regs)) == 6 and all(r.startswith("SM-t001-") and len(r) <= 20 for r in regs)
    assert len(runner.charger_max_kw) == 16 and all(0 < v <= 350 for v in runner.charger_max_kw.values())


def test_setup_failure_aborts_instead_of_running_on_a_half_built_topology(make, tmp_path):
    scn = make()
    api = FakeApi(); api.fail.add("create_feeder")
    ft = FakeTime()
    with pytest.raises(SetupError):
        Runner(scn, build_plan(scn), api, FakeProducer(), SimClock(60, ft.time, ft.sleep, ft.utc), tmp_path).setup()


def test_departure_deadline_is_mapped_to_wall_clock(rig):
    runner, api, _, ft = rig(speed=60)
    runner.clock.restart()
    runner.execute(Action(600.0, "request_session", "arrival:0", {"vehicle": 0, "stationPreference": None, "initialSocPercent": 20.0, "targetSocPercent": 80.0, "dwellSimSec": 7200}))
    dep = api.names("request_session")[0][3]
    # arrival at sim 600 + dwell 7200 => sim 7800 => 130 wall seconds after start at speed 60
    assert dep == (ft.base + timedelta(seconds=130)).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def test_no_telemetry_until_the_service_reports_charging(rig):
    runner, api, prod, _ = rig()
    runner.execute(Action(10.0, "request_session", "arrival:0", {"vehicle": 0, "stationPreference": None, "initialSocPercent": 20.0, "targetSocPercent": 80.0, "dwellSimSec": 7200}))
    runner.poll_tick()
    assert runner.telemetry_tick() == 0 and not prod.readings
    sid = runner.sessions["arrival:0"].session_id
    for status in ("WAITING", "RESERVED", "PAUSED"):
        api.sessions[sid]["status"] = status
        runner.poll_tick()
        assert runner.telemetry_tick() == 0, status


def test_telemetry_is_bounded_by_the_grant_monotonic_and_energy_consistent(rig):
    runner, api, prod, _ = rig()
    s = start_charging(runner, api, kw=5.0)
    for _ in range(40):
        runner.telemetry_tick()
    ps = [r["payload"] for r in prod.readings]
    assert [p["seq"] for p in ps] == list(range(1, 41))
    assert all(p["powerKw"] <= 5.0 + 1e-9 for p in ps), "never above the granted power"
    cums = [p["cumulativeEnergyKwh"] for p in ps]
    assert cums == sorted(cums) and cums[-1] > 0
    socs = [p["socPercent"] for p in ps]
    assert socs == sorted(socs)
    expected = (s.soc - 20.0) / 100 * s.battery_kwh
    assert cums[-1] == pytest.approx(expected, abs=1e-3), "energy delivered = SoC gained x capacity"
    assert all(p["sessionId"] == s.session_id for p in ps)


def test_grant_changes_by_the_service_take_effect_after_the_next_poll(rig):
    runner, api, prod, _ = rig()
    s = start_charging(runner, api, kw=7.0)
    runner.telemetry_tick()
    api.sessions[s.session_id]["allocatedPowerKw"] = 3.0   # curtailed by Grid
    runner.poll_tick()
    runner.telemetry_tick()
    assert prod.readings[0]["payload"]["powerKw"] > 3.0 >= prod.readings[-1]["payload"]["powerKw"] - 1e-9


def test_telemetry_stops_when_the_service_marks_the_session_terminal_and_the_simulator_never_declares_completion(rig):
    runner, api, prod, _ = rig()
    s = start_charging(runner, api)
    for _ in range(5):
        runner.telemetry_tick()
    api.sessions[s.session_id]["status"] = "COMPLETED"
    runner.poll_tick()
    n = len(prod.readings)
    runner.telemetry_tick()
    assert len(prod.readings) == n
    assert not api.names("cancel_session"), "completion is the service's decision, not the simulator's"


def test_station_outage_silences_heartbeats_and_telemetry_then_resumes(rig):
    runner, api, prod, _ = rig()
    station_id = list(runner.stations.values())[0]
    start_charging(runner, api, station=station_id)
    assert runner.heartbeat_tick() == 4
    runner.execute(Action(100.0, "outage_start", "station:0", {"mode": "stop-heartbeats"}))
    assert runner.heartbeat_tick() == 3 and not api.names("station_offline")
    assert runner.telemetry_tick() == 0
    runner.execute(Action(200.0, "outage_end", "station:0", {"mode": "stop-heartbeats"}))
    assert runner.heartbeat_tick() == 4
    assert runner.telemetry_tick() == 1


def test_api_offline_outage_uses_the_public_endpoints(rig):
    runner, api, _, _ = rig()
    runner.execute(Action(100.0, "outage_start", "station:1", {"mode": "api-offline"}))
    runner.execute(Action(200.0, "outage_end", "station:1", {"mode": "api-offline"}))
    assert [c[0] for c in api.calls if c[0] in ("station_offline", "station_online")] == ["station_offline", "station_online"]


def test_charger_fault_silences_the_device_until_recovery(rig):
    runner, api, prod, _ = rig()
    s = start_charging(runner, api)
    runner.execute(Action(50.0, "fault_charger", "arrival:0", {"reason": "HARDWARE_FAULT"}))
    assert api.names("fault_charger")[0][1] == s.charger_id and runner.counts["faultsInjected"] == 1
    assert runner.telemetry_tick() == 0
    runner.execute(Action(500.0, "recover_charger", "arrival:0", {}))
    assert api.names("recover_charger")[0][1] == s.charger_id
    assert runner.telemetry_tick() == 1


def test_fault_before_the_session_has_a_charger_is_skipped(rig):
    runner, api, _, _ = rig()
    runner.execute(Action(10.0, "request_session", "arrival:0", {"vehicle": 0, "stationPreference": None, "initialSocPercent": 20.0, "targetSocPercent": 80.0, "dwellSimSec": 7200}))
    runner.execute(Action(50.0, "fault_charger", "arrival:0", {"reason": "HARDWARE_FAULT"}))
    assert not api.names("fault_charger") and runner.counts["faultsInjected"] == 0


def test_disconnect_and_depart_only_cancel_sessions_that_are_still_active(rig):
    runner, api, _, _ = rig()
    s = start_charging(runner, api)
    runner.execute(Action(60.0, "disconnect", "arrival:0", {"reason": "VEHICLE_DISCONNECTED"}))
    assert api.names("cancel_session")[0][1:] == (s.session_id, "VEHICLE_DISCONNECTED")
    runner.poll_tick()
    runner.execute(Action(70.0, "depart", "arrival:0", {}))
    runner.execute(Action(70.0, "disconnect", "arrival:99", {"reason": "VEHICLE_DISCONNECTED"}))  # unknown entity
    assert len(api.names("cancel_session")) == 1 and runner.counts["sessionsCancelled"] == 1


def test_loadmultiplier_emits_distinct_sequence_numbers_per_interval(rig):
    runner, api, prod, _ = rig(**{"telemetry.loadMultiplier": 4})
    start_charging(runner, api)
    assert runner.telemetry_tick() == 4
    assert [r["payload"]["seq"] for r in prod.readings] == [1, 2, 3, 4]


def test_derate_uses_the_nominal_capacity_and_restore_returns_to_it(rig):
    runner, api, _, _ = rig()
    runner.execute(Action(100.0, "derate_feeder", "feeder:0", {"fraction": 0.4}))
    runner.execute(Action(200.0, "restore_feeder", "feeder:0", {}))
    d, r = api.names("set_capacity")
    assert d[2] == pytest.approx(150 * 0.4) and d[3] == "TRANSFORMER_DERATE"
    assert r[2] == 150 and r[3] == "RESTORED"


def test_a_failing_action_is_logged_and_does_not_stop_the_run(rig, tmp_path):
    runner, api, _, _ = rig()
    runner.execute(Action(5.0, "request_session", "arrival:0", {"vehicle": 999, "stationPreference": None, "initialSocPercent": 20, "targetSocPercent": 80, "dwellSimSec": 100}))
    runner.log.close()
    rows = [json.loads(l) for l in (tmp_path / "out" / "actions.ndjson").read_text().splitlines()]
    assert any("error" in r for r in rows)


def test_summary_validates_against_the_run_summary_schema_and_records_the_plan_hash(rig):
    runner, api, prod, _ = rig()
    start_charging(runner, api)
    runner.telemetry_tick()
    runner.wall_started = runner.wall_finished = datetime.now(timezone.utc)
    s = runner.write_summary()
    schema = json.loads((CONTRACTS / "simulator" / "run-summary.schema.json").read_text(encoding="utf-8"))
    assert not list(Draft202012Validator(schema).iter_errors(s))
    assert s["actionPlanSha256"] == runner.plan.sha256 and s["counts"]["telemetryReadingsSent"] == 1
    assert json.loads((runner.out_dir / "summary.json").read_text())["runId"] == runner.run_id


def test_prometheus_exposition_reflects_live_counters(rig):
    from gridpulse_sim.metrics import render
    runner, api, prod, _ = rig()
    start_charging(runner, api)
    runner.telemetry_tick()
    api.metrics.record(200, 5.0)
    api.metrics.record(503, 9.0)
    text = render(runner)
    assert 'gridpulse_sim_http_requests_total{status="200"} 1' in text
    assert "gridpulse_sim_http_errors_total 1" in text
    assert "gridpulse_sim_telemetry_readings_total 1" in text and "gridpulse_sim_sessions_requested_total 1" in text
    assert "gridpulse_sim_active_sessions 1" in text


def test_scheduled_departure_of_a_session_the_service_already_completed_is_skipped(rig):
    runner, api, prod, _ = rig()
    s = start_charging(runner, api)
    api.sessions[s.session_id]["status"] = "COMPLETED"   # decided by the services
    runner.poll_tick()
    assert runner._moot(Action(7000.0, "depart", "arrival:0", {})) is True
    assert runner._moot(Action(7000.0, "disconnect", "arrival:0", {})) is True
    assert runner._moot(Action(7000.0, "fault_charger", "arrival:0", {})) is False   # other actions are never skipped
    assert runner._moot(Action(7000.0, "depart", "arrival:99", {})) is False         # unknown entity: not moot


def test_waiting_for_a_departure_is_interrupted_when_the_service_ends_the_session(rig):
    runner, api, prod, ft = rig()
    s = start_charging(runner, api)
    runner.clock.restart()
    calls = {"n": 0}
    real_sleep = runner.clock._sleep

    def sleep_and_complete(sec):          # the service completes the session while the simulator is waiting
        calls["n"] += 1
        if calls["n"] == 3:
            api.sessions[s.session_id]["status"] = "COMPLETED"
            runner.poll_tick()
        real_sleep(sec)
    runner.clock._sleep = sleep_and_complete
    waited = runner._wait_for(Action(7200.0, "depart", "arrival:0", {}), slice_wall=0.5)
    assert waited is False                 # skipped, did not sleep the full 120 simulated minutes
    assert ft.t < 30                       # fake clock advanced a few slices only (7200 sim s at speed 60 would be 120 s)


def test_waiting_for_a_normal_action_reaches_its_time(rig):
    runner, api, prod, ft = rig()
    runner.clock.restart()
    assert runner._wait_for(Action(600.0, "request_session", "arrival:5", {})) is True
    assert runner.clock.sim_now() >= 600.0
