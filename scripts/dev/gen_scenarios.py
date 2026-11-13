import json, os, sys
OUT = os.path.join(sys.argv[1], "simulator", "scenarios")
os.makedirs(OUT, exist_ok=True)

def base(name, desc, **over):
    s = {
        "name": name, "description": desc, "seed": 42, "speed": 60, "durationSimSec": 14400, "startSimTimeOfDay": "06:00",
        "targets": {"gatewayUrl": "http://localhost:8080", "kafkaBootstrap": "localhost:9092"},
        "topology": {"feeders": [{"name": "Feeder North", "capacityKw": 150}, {"name": "Feeder South", "capacityKw": 100}],
                     "stationsPerFeeder": 2, "chargersPerStation": 4, "chargerMaxPowerKw": [22, 11, 11, 50]},
        "fleet": {"vehicles": 30, "batteryCapacityKwh": {"kind": "normal", "mean": 60, "stddev": 15, "min": 30, "max": 100},
                  "initialSocPercent": {"kind": "uniform", "min": 10, "max": 60}, "targetSocPercent": {"kind": "fixed", "value": 80},
                  "maxChargePowerKw": {"kind": "uniform", "min": 7, "max": 50}},
        "arrivals": {"profile": "constant", "meanPerSimHour": 15, "dwellSimSec": {"kind": "uniform", "min": 3600, "max": 14400}},
        "telemetry": {"readingIntervalSimSec": 30, "loadMultiplier": 1, "heartbeatIntervalWallSec": 5},
        "faults": {},
    }
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(s.get(k), dict):
            s[k].update(v)
        else:
            s[k] = v
    return s

S = {
 "normal": base("normal-demand", "1) Normal operation: constant arrivals, small chance of early disconnect.", faults={"chargerDisconnectProbability": 0.02}),
 "peaks": base("morning-evening-peaks", "2) Morning (08:00) and evening (18:00) demand peaks over a 16-hour simulated day.", durationSimSec=57600,
               fleet={"vehicles": 120}, arrivals={"profile": "peaks", "meanPerSimHour": 8,
               "peaks": [{"centerHour": 8.0, "widthHours": 2.0, "multiplier": 5.0}, {"centerHour": 18.0, "widthHours": 2.5, "multiplier": 6.0}]}),
 "spike": base("sudden-arrival-spike", "3) 80 EVs arrive within two simulated minutes on top of the baseline.", durationSimSec=7200, fleet={"vehicles": 120},
               arrivals={"profile": "spike", "meanPerSimHour": 10, "spike": {"atSimSec": 1800, "count": 80, "withinSimSec": 120}}),
 "station-outage": base("station-outage", "4) Station 1 stops heartbeating (hardware outage) for 30 simulated minutes; station 3 is taken offline via the API.",
               faults={"chargerDisconnectProbability": 0.0, "stationOutage": [
                   {"atSimSec": 3600, "stationIndex": 1, "durationSimSec": 1800, "mode": "stop-heartbeats"},
                   {"atSimSec": 7200, "stationIndex": 3, "durationSimSec": 900, "mode": "api-offline"}]}),
 "charger-disconnect": base("charger-disconnect", "5) Vehicles disconnect early and chargers fault mid-session.",
               faults={"chargerDisconnectProbability": 0.15, "chargerFaultProbability": 0.10, "chargerFaultDurationSimSec": 600}),
 "grid-derate": base("grid-capacity-reduction", "6) Transformer of feeder 0 derated to 40 % after one simulated hour, restored an hour later.",
               fleet={"vehicles": 60}, arrivals={"profile": "constant", "meanPerSimHour": 25},
               faults={"transformerDerate": [{"atSimSec": 3600, "feederIndex": 0, "newCapacityFraction": 0.4, "restoreAfterSimSec": 3600}]}),
 "telemetry-burst": base("telemetry-burst", "7) High telemetry volume: 5 readings per interval per session at high speed.", speed=600, durationSimSec=36000,
               fleet={"vehicles": 600}, arrivals={"profile": "constant", "meanPerSimHour": 120},
               telemetry={"readingIntervalSimSec": 10, "loadMultiplier": 5, "heartbeatIntervalWallSec": 5}),
 "recovery": base("recovery-after-failure", "8) Long steady scenario to run while tests/chaos kills and restarts services; compare behaviour before/during/after.",
               durationSimSec=28800, fleet={"vehicles": 40}, faults={"chargerDisconnectProbability": 0.02}),
 "soak": base("soak", "Experiment 4: two simulated days (a day lasts ~1 wall hour at speed 24) with two demand peaks per day and low-rate faults.",
               speed=24, durationSimSec=172800, fleet={"vehicles": 80},
               arrivals={"profile": "peaks", "meanPerSimHour": 10, "peaks": [{"centerHour": 8.0, "widthHours": 2.0, "multiplier": 3.0}, {"centerHour": 18.0, "widthHours": 2.5, "multiplier": 3.5}]},
               faults={"chargerDisconnectProbability": 0.02, "stationOutage": [{"atSimSec": 50000, "stationIndex": 2, "durationSimSec": 900, "mode": "stop-heartbeats"}]}),
}
for k, v in S.items():
    with open(os.path.join(OUT, f"{k}.json"), "w", encoding="utf-8", newline="\n") as f:
        json.dump(v, f, indent=2)
        f.write("\n")
print(len(S), "scenarios")
