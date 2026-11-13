import json
import random
import time

import numpy as np
import pytest

from conftest import SCENARIO_FILES
from gridpulse_sim import scenario
from gridpulse_sim.plan import SETUP_T, build_plan


# ------------------------------------------------------------------ scenario validation
def test_every_shipped_scenario_file_is_valid_and_plans():
    assert len(SCENARIO_FILES) >= 9
    for f in SCENARIO_FILES:
        plan = build_plan(scenario.load(f))
        assert plan.actions, f


def test_invalid_scenarios_are_rejected_with_all_problems_listed(make):
    bad = make(seed="x", **{"topology.stationsPerFeeder": 0, "arrivals.profile": "teleport"})
    problems = scenario.validate(bad)
    assert len(problems) >= 3
    no_seed = make()
    del no_seed["seed"]
    assert any("seed" in p for p in scenario.validate(no_seed))


@pytest.mark.parametrize("override,fragment", [
    ({"faults": {"transformerDerate": [{"atSimSec": 10, "feederIndex": 5, "newCapacityFraction": 0.5}]}}, "feederIndex out of range"),
    ({"faults": {"stationOutage": [{"atSimSec": 10, "stationIndex": 99, "durationSimSec": 5}]}}, "stationIndex out of range"),
    ({"arrivals": {"profile": "spike", "meanPerSimHour": 5}}, "requires arrivals.spike"),
    ({"arrivals": {"profile": "peaks", "meanPerSimHour": 5}}, "requires arrivals.peaks"),
    ({"fleet": {"vehicles": 3, "batteryCapacityKwh": {"kind": "uniform", "min": 90, "max": 10}, "initialSocPercent": {"kind": "fixed", "value": 20},
                "maxChargePowerKw": {"kind": "fixed", "value": 11}}}, "min > max"),
    ({"faults": {"chargerDisconnectProbability": 1.5}}, "maximum"),
])
def test_semantic_validation(make, override, fragment):
    s = make()
    s.update(override)
    assert any(fragment in p for p in scenario.validate(s)), scenario.validate(s)


# ------------------------------------------------------------------ determinism
def test_same_seed_same_plan_hash_and_identical_actions(scn):
    a, b = build_plan(scn), build_plan(scn)
    assert a.sha256 == b.sha256
    assert [x.line() for x in a.actions] == [x.line() for x in b.actions]


def test_different_seed_different_plan(make):
    assert build_plan(make(seed=1)).sha256 != build_plan(make(seed=2)).sha256


def test_plan_is_pure_it_never_reads_clock_global_random_or_network(scn, monkeypatch):
    def boom(*a, **k):
        raise AssertionError("plan generation must not touch time/global randomness")
    reference = build_plan(scn).sha256
    monkeypatch.setattr(time, "time", boom)
    monkeypatch.setattr(time, "monotonic", boom)
    monkeypatch.setattr(random, "random", boom)
    monkeypatch.setattr(np.random, "random", boom)
    assert build_plan(scn).sha256 == reference


def test_speed_does_not_change_the_plan(make):
    assert build_plan(make(speed=1)).sha256 == build_plan(make(speed=600)).sha256


def test_component_streams_are_independent(make):
    """Changing the fleet size must not reshuffle the arrival times (separate seeded streams)."""
    a = [x.sim_t for x in build_plan(make(**{"fleet.vehicles": 30})).of_kind("request_session")][:5]
    b = [x.sim_t for x in build_plan(make(**{"fleet.vehicles": 90})).of_kind("request_session")][:5]
    assert a == b


# ------------------------------------------------------------------ structure and validity
def test_sorted_in_range_and_setup_first(scn):
    plan = build_plan(scn)
    times = [a.sim_t for a in plan.actions]
    assert times == sorted(times)
    setup = [a for a in plan.actions if a.sim_t == SETUP_T]
    assert {a.kind for a in setup} == {"create_feeder", "create_station", "register_vehicle"}
    assert all(0 <= a.sim_t for a in plan.actions if a.sim_t != SETUP_T)
    assert len(plan.of_kind("create_feeder")) == 2 and len(plan.of_kind("create_station")) == 4 and len(plan.of_kind("register_vehicle")) == 20


def test_references_are_valid(scn):
    plan = build_plan(scn)
    n_v, n_s = scn["fleet"]["vehicles"], plan.n_stations
    for a in plan.of_kind("create_station"):
        assert 0 <= a.params["feederIndex"] < plan.n_feeders
    for a in plan.of_kind("request_session"):
        assert 0 <= a.params["vehicle"] < n_v
        assert a.params["stationPreference"] is None or 0 <= a.params["stationPreference"] < n_s
    requested = {a.entity for a in plan.of_kind("request_session")}
    for kind in ("depart", "disconnect", "fault_charger", "recover_charger"):
        assert all(a.entity in requested for a in plan.of_kind(kind)), kind


def test_values_are_realistic_and_units_consistent(scn):
    plan = build_plan(scn)
    for a in plan.of_kind("register_vehicle"):
        assert 10 <= a.params["batteryCapacityKwh"] <= 250
        assert 3.7 <= a.params["maxChargePowerKw"] <= 350
        assert a.params["connectorType"] in {"CCS2", "TYPE2", "CHADEMO"}
        assert a.params["priorityClass"] in {"STANDARD", "PRIORITY", "EMERGENCY"}
    for a in plan.of_kind("request_session"):
        assert 1 <= a.params["initialSocPercent"] <= 90
        assert a.params["initialSocPercent"] + 10 <= a.params["targetSocPercent"] <= 100 or a.params["targetSocPercent"] == 100
        assert a.params["dwellSimSec"] >= 60
    for a in plan.of_kind("create_station"):
        assert all(0 < c["maxPowerKw"] <= 350 for c in a.params["chargers"])


def test_a_vehicle_never_has_two_overlapping_sessions(make):
    plan = build_plan(make(**{"fleet.vehicles": 5, "arrivals.meanPerSimHour": 60}))
    windows: dict[int, list[tuple[float, float]]] = {}
    for a in plan.of_kind("request_session"):
        windows.setdefault(a.params["vehicle"], []).append((a.sim_t, a.sim_t + a.params["dwellSimSec"]))
    assert windows
    for v, ws in windows.items():
        ws.sort()
        for (s1, e1), (s2, e2) in zip(ws, ws[1:]):
            assert s2 > e1, f"vehicle {v} overlaps"
    assert plan.skipped_no_vehicle > 0, "saturated fleet must drop arrivals instead of double-booking"


# ------------------------------------------------------------------ scenario behaviours
def test_peaks_concentrate_arrivals_around_the_configured_hours(make):
    s = make(**{"arrivals.profile": "peaks", "arrivals.meanPerSimHour": 20, "durationSimSec": 18 * 3600, "fleet.vehicles": 2000, "startSimTimeOfDay": "00:00"})
    s["arrivals"]["peaks"] = [{"centerHour": 8.0, "widthHours": 2.0, "multiplier": 6.0}, {"centerHour": 18.0, "widthHours": 2.0, "multiplier": 6.0}]
    hours = [a.sim_t / 3600 for a in build_plan(s).of_kind("request_session")]
    near = sum(1 for h in hours if 7 <= h <= 9)
    off = sum(1 for h in hours if 12 <= h <= 14)
    assert near > 2.0 * off, (near, off)


def test_spike_adds_exactly_the_configured_burst_in_the_window(make):
    base = build_plan(make(**{"fleet.vehicles": 500}))
    spiked = build_plan(make(**{"fleet.vehicles": 500, "arrivals.profile": "spike", "arrivals.spike": {"atSimSec": 3000, "count": 50, "withinSimSec": 60}}))
    in_window = lambda p: sum(1 for a in p.of_kind("request_session") if 3000 <= a.sim_t <= 3060)
    assert in_window(spiked) - in_window(base) >= 45  # allow a few dropped for busy vehicles / base-process randomness differences


def test_station_outage_and_derate_are_scheduled_as_configured(make):
    s = make(faults={"stationOutage": [{"atSimSec": 1000, "stationIndex": 1, "durationSimSec": 500, "mode": "api-offline"}],
                     "transformerDerate": [{"atSimSec": 2000, "feederIndex": 0, "newCapacityFraction": 0.4, "restoreAfterSimSec": 600}]})
    plan = build_plan(s)
    start, end = plan.of_kind("outage_start")[0], plan.of_kind("outage_end")[0]
    assert (start.sim_t, start.entity, start.params["mode"]) == (1000.0, "station:1", "api-offline")
    assert end.sim_t == 1500.0
    d, r = plan.of_kind("derate_feeder")[0], plan.of_kind("restore_feeder")[0]
    assert (d.sim_t, d.entity, d.params["fraction"], r.sim_t) == (2000.0, "feeder:0", 0.4, 2600.0)


def test_disconnect_and_fault_probabilities_are_respected(make):
    s = make(**{"fleet.vehicles": 3000, "arrivals.meanPerSimHour": 400, "durationSimSec": 14400,
                "faults": {"chargerDisconnectProbability": 0.3, "chargerFaultProbability": 0.2, "chargerFaultDurationSimSec": 300}})
    plan = build_plan(s)
    n = len(plan.of_kind("request_session"))
    assert n > 1000
    assert abs(len(plan.of_kind("disconnect")) / n - 0.3) < 0.05
    assert abs(len(plan.of_kind("fault_charger")) / n - 0.2) < 0.05
    by_ent = {a.entity: a.sim_t for a in plan.of_kind("fault_charger")}
    assert all(abs(r.sim_t - by_ent[r.entity] - 300) < 1e-6 for r in plan.of_kind("recover_charger"))
    req = {a.entity: a for a in plan.of_kind("request_session")}
    for a in plan.of_kind("disconnect") + plan.of_kind("fault_charger"):
        r = req[a.entity]
        assert r.sim_t < a.sim_t < r.sim_t + r.params["dwellSimSec"], "mid-session by construction"


def test_no_faults_means_no_fault_actions(scn):
    plan = build_plan(scn)
    assert not plan.of_kind("fault_charger") and not plan.of_kind("derate_feeder") and not plan.of_kind("outage_start")


def test_plan_hash_is_a_documented_function_of_the_action_lines(scn):
    import hashlib
    plan = build_plan(scn)
    h = hashlib.sha256()
    for a in plan.actions:
        h.update((a.line() + "\n").encode())
    assert plan.sha256 == h.hexdigest()
    json.loads(plan.actions[0].line().split("|", 3)[3])  # params are canonical JSON
