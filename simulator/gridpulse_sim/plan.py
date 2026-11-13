"""Deterministic action plan generation.

The plan is a PURE function of the scenario: no clock, no network, no global random state, no dependence on service responses.
Identical scenario + seed => byte-identical plan => identical ``plan_sha256`` (asserted by tests). Entities are logical
(``vehicle:17``, ``station:3``); real UUIDs are assigned by the services at run time and mapped by the runner.
"""
from __future__ import annotations

import hashlib
import json
import math
from dataclasses import dataclass, field
from typing import Any

import numpy as np

from .rng import sample, streams

SETUP_T = -1.0
CONNECTORS = ["CCS2", "TYPE2", "CCS2", "CHADEMO"]


@dataclass
class Action:
    sim_t: float
    kind: str
    entity: str
    params: dict[str, Any] = field(default_factory=dict)

    def line(self) -> str:
        return f"{self.sim_t:.3f}|{self.kind}|{self.entity}|{json.dumps(self.params, sort_keys=True, separators=(',', ':'))}"


@dataclass
class Plan:
    actions: list[Action]
    skipped_no_vehicle: int
    n_vehicles: int
    n_stations: int
    n_feeders: int

    @property
    def sha256(self) -> str:
        h = hashlib.sha256()
        for a in self.actions:
            h.update(a.line().encode("utf-8"))
            h.update(b"\n")
        return h.hexdigest()

    def of_kind(self, kind: str) -> list[Action]:
        return [a for a in self.actions if a.kind == kind]


def _r(x: float, n: int = 3) -> float:
    return round(float(x), n)


def _rate_multiplier(t_sim: float, start_hour: float, arrivals: dict) -> float:
    """1 + sum of gaussian bumps (width = full width at ~60 % height ~ 2 sigma) around each peak centre, in hours of day."""
    if arrivals["profile"] != "peaks":
        return 1.0
    hour = start_hour + t_sim / 3600.0
    m = 1.0
    for p in arrivals.get("peaks", []):
        sigma = max(p["widthHours"], 0.05) / 2.0
        d = min(abs(hour - p["centerHour"]), 24 - abs(hour - p["centerHour"]))  # wrap around midnight
        m += (p["multiplier"] - 1.0) * math.exp(-0.5 * (d / sigma) ** 2)
    return m


def _arrival_times(scn: dict, rng: np.random.Generator) -> list[float]:
    arr = scn["arrivals"]
    dur = scn["durationSimSec"]
    start_hour = int(scn.get("startSimTimeOfDay", "06:00")[:2]) + int(scn.get("startSimTimeOfDay", "06:00")[3:]) / 60.0
    base = arr["meanPerSimHour"] / 3600.0
    # Thinning of an inhomogeneous Poisson process: candidates at the maximum rate, accepted with probability rate(t)/rate_max.
    grid = np.linspace(0, dur, 2001)
    lam_max = base * max(_rate_multiplier(float(t), start_hour, arr) for t in grid) * 1.001
    times: list[float] = []
    t = 0.0
    while True:
        t += float(rng.exponential(1.0 / lam_max))
        if t >= dur:
            break
        if rng.random() <= base * _rate_multiplier(t, start_hour, arr) / lam_max:
            times.append(t)
    if arr["profile"] == "spike":
        sp = arr["spike"]
        times.extend(float(x) for x in rng.uniform(sp["atSimSec"], sp["atSimSec"] + sp["withinSimSec"], size=sp["count"]))
    return sorted(times)


def build_plan(scn: dict[str, Any]) -> Plan:
    rngs = streams(scn["seed"])
    topo, fleet, arr, faults = scn["topology"], scn["fleet"], scn["arrivals"], scn.get("faults", {})
    dur = scn["durationSimSec"]
    actions: list[Action] = []

    # ---- topology (setup phase)
    for fi, f in enumerate(topo["feeders"]):
        actions.append(Action(SETUP_T, "create_feeder", f"feeder:{fi}", {"name": f["name"], "capacityKw": _r(f["capacityKw"])}))
    n_stations = len(topo["feeders"]) * topo["stationsPerFeeder"]
    powers = topo["chargerMaxPowerKw"]
    for si in range(n_stations):
        chargers = []
        for j in range(topo["chargersPerStation"]):
            chargers.append({"maxPowerKw": _r(powers[(si * topo["chargersPerStation"] + j) % len(powers)]), "connectorType": CONNECTORS[j % len(CONNECTORS)]})
        actions.append(Action(SETUP_T, "create_station", f"station:{si}", {"name": f"Station {si:03d}", "feederIndex": si // topo["stationsPerFeeder"], "chargers": chargers}))

    # ---- fleet (setup phase)
    mix = fleet.get("priorityClassMix", {"STANDARD": 0.9, "PRIORITY": 0.08, "EMERGENCY": 0.02})
    prio_names = sorted(mix)
    prio_p = np.array([mix[k] for k in prio_names], dtype=float)
    prio_p = prio_p / prio_p.sum()
    conn_p = np.array([0.6, 0.3, 0.1])
    rf = rngs["fleet"]
    for vi in range(fleet["vehicles"]):
        battery = _r(sample(fleet["batteryCapacityKwh"], rf), 1)
        max_kw = _r(max(3.7, sample(fleet["maxChargePowerKw"], rf)), 1)
        connector = ["CCS2", "TYPE2", "CHADEMO"][int(rf.choice(3, p=conn_p))]
        prio = prio_names[int(rf.choice(len(prio_names), p=prio_p))]
        actions.append(Action(SETUP_T, "register_vehicle", f"vehicle:{vi}",
                              {"batteryCapacityKwh": max(10.0, battery), "maxChargePowerKw": max_kw, "connectorType": connector, "priorityClass": prio}))

    # ---- arrivals and per-arrival behaviour
    rb = rngs["behaviour"]
    busy_until = [-1.0] * fleet["vehicles"]
    skipped = 0
    dwell_dist = arr.get("dwellSimSec", {"kind": "uniform", "min": 3600, "max": 14400})
    p_disc = faults.get("chargerDisconnectProbability", 0.0)
    p_fault = faults.get("chargerFaultProbability", 0.0)
    fault_dur = faults.get("chargerFaultDurationSimSec", 600)
    k = 0
    for t in _arrival_times(scn, rngs["arrivals"]):
        # Fixed draw order per arrival keeps the stream aligned regardless of which branch is taken.
        dwell = max(60.0, sample(dwell_dist, rb))
        initial = sample(fleet["initialSocPercent"], rb)
        target = sample(fleet.get("targetSocPercent", {"kind": "fixed", "value": 80}), rb)
        pick = float(rb.random())
        pref_roll, pref_station = float(rb.random()), int(rb.integers(0, max(1, n_stations)))
        u_disc, u_fault, roll_disc, roll_fault = (float(x) for x in rb.random(4))
        free = [v for v in range(fleet["vehicles"]) if busy_until[v] <= t]
        if not free:
            skipped += 1
            continue
        vi = free[int(pick * len(free)) % len(free)]
        busy_until[vi] = t + dwell + 30.0
        initial = min(max(1.0, initial), 90.0)
        target = min(100.0, max(target, initial + 2.0))  # keep target > initial (schema requires it); no artificial minimum charge
        ent = f"arrival:{k}"
        actions.append(Action(_r(t), "request_session", ent, {"vehicle": vi, "stationPreference": pref_station if pref_roll < 0.5 else None,
                                                              "initialSocPercent": _r(initial, 1), "targetSocPercent": _r(target, 1), "dwellSimSec": _r(dwell, 0)}))
        if roll_disc < p_disc:
            actions.append(Action(_r(t + dwell * (0.2 + 0.6 * u_disc)), "disconnect", ent, {"reason": "VEHICLE_DISCONNECTED"}))
        if roll_fault < p_fault:
            tf = t + dwell * (0.2 + 0.6 * u_fault)
            actions.append(Action(_r(tf), "fault_charger", ent, {"reason": "HARDWARE_FAULT"}))
            actions.append(Action(_r(tf + fault_dur), "recover_charger", ent, {}))
        actions.append(Action(_r(t + dwell), "depart", ent, {}))
        k += 1

    # ---- scheduled faults
    for i, d in enumerate(faults.get("transformerDerate", [])):
        actions.append(Action(_r(d["atSimSec"]), "derate_feeder", f"feeder:{d['feederIndex']}", {"fraction": _r(d["newCapacityFraction"], 4)}))
        if "restoreAfterSimSec" in d:
            actions.append(Action(_r(d["atSimSec"] + d["restoreAfterSimSec"]), "restore_feeder", f"feeder:{d['feederIndex']}", {}))
    for d in faults.get("stationOutage", []):
        actions.append(Action(_r(d["atSimSec"]), "outage_start", f"station:{d['stationIndex']}", {"mode": d.get("mode", "stop-heartbeats")}))
        actions.append(Action(_r(d["atSimSec"] + d["durationSimSec"]), "outage_end", f"station:{d['stationIndex']}", {"mode": d.get("mode", "stop-heartbeats")}))

    order = {a_id: i for i, a_id in enumerate(map(id, actions))}  # stable tie-break = generation order
    actions.sort(key=lambda a: (a.sim_t, order[id(a)]))
    return Plan(actions=actions, skipped_no_vehicle=skipped, n_vehicles=fleet["vehicles"], n_stations=n_stations, n_feeders=len(topo["feeders"]))
