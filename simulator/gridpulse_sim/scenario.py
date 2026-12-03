"""Scenario loading and validation against docs/contracts/simulator/scenario.schema.json (+ semantic checks)."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator


class ScenarioError(ValueError):
    """The scenario file is invalid. The message lists every problem found."""


def _repo_root() -> Path:
    p = Path(__file__).resolve()
    for parent in p.parents:
        if (parent / "docs" / "contracts" / "simulator").is_dir():
            return parent
    raise ScenarioError("cannot locate docs/contracts/simulator (run from inside the repository or set GRIDPULSE_CONTRACTS)")


def contracts_dir() -> Path:
    env = os.environ.get("GRIDPULSE_CONTRACTS")
    return Path(env) if env else _repo_root() / "docs" / "contracts"


def scenario_schema() -> dict:
    return json.loads((contracts_dir() / "simulator" / "scenario.schema.json").read_text(encoding="utf-8"))


def _dist_problems(name: str, d: dict | None) -> list[str]:
    if d is None:
        return []
    k = d["kind"]
    if k == "uniform" and d["min"] > d["max"]:
        return [f"{name}: min > max"]
    if k == "normal" and (d["min"] > d["max"] or d["stddev"] < 0):
        return [f"{name}: invalid normal distribution"]
    return []


def validate(scn: dict[str, Any]) -> list[str]:
    """Returns all problems (empty list = valid). Schema first, then cross-field rules the schema cannot express."""
    problems = [f"{'/'.join(map(str, e.absolute_path)) or '<root>'}: {e.message}" for e in Draft202012Validator(scenario_schema()).iter_errors(scn)]
    if problems:
        return problems
    topo = scn["topology"]
    n_feeders = len(topo["feeders"])
    n_stations = n_feeders * topo["stationsPerFeeder"]
    dur = scn["durationSimSec"]
    fleet = scn["fleet"]
    for name in ("batteryCapacityKwh", "initialSocPercent", "targetSocPercent", "maxChargePowerKw"):
        problems += _dist_problems(f"fleet.{name}", fleet.get(name))
    problems += _dist_problems("arrivals.dwellSimSec", scn["arrivals"].get("dwellSimSec"))
    arr = scn["arrivals"]
    if arr["profile"] == "spike" and "spike" not in arr:
        problems.append("arrivals.profile=spike requires arrivals.spike")
    if arr["profile"] == "peaks" and not arr.get("peaks"):
        problems.append("arrivals.profile=peaks requires arrivals.peaks")
    if "spike" in arr and arr["spike"]["atSimSec"] + arr["spike"]["withinSimSec"] > dur:
        problems.append("arrivals.spike extends beyond durationSimSec")
    faults = scn.get("faults", {})
    for i, d in enumerate(faults.get("transformerDerate", [])):
        if not 0 <= d["feederIndex"] < n_feeders:
            problems.append(f"faults.transformerDerate[{i}].feederIndex out of range 0..{n_feeders - 1}")
        if d["atSimSec"] >= dur:
            problems.append(f"faults.transformerDerate[{i}].atSimSec is after the end of the scenario")
    for i, d in enumerate(faults.get("stationOutage", [])):
        if not 0 <= d["stationIndex"] < n_stations:
            problems.append(f"faults.stationOutage[{i}].stationIndex out of range 0..{n_stations - 1}")
        if d["atSimSec"] >= dur:
            problems.append(f"faults.stationOutage[{i}].atSimSec is after the end of the scenario")
    return problems


def load(path: str | Path) -> dict[str, Any]:
    p = Path(path)
    try:
        scn = json.loads(p.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as e:
        raise ScenarioError(f"cannot read scenario {p}: {e}") from e
    problems = validate(scn)
    if problems:
        raise ScenarioError(f"invalid scenario {p}:\n  - " + "\n  - ".join(problems))
    return scn


def canonical_sha256(scn: dict[str, Any]) -> str:
    return hashlib.sha256(json.dumps(scn, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()


def target_url(scn: dict[str, Any], service: str) -> str:
    """service in {vehicle, station, grid, session}; per-service override, else the gateway."""
    t = scn.get("targets", {})
    return (t.get(f"{service}Url") or t.get("gatewayUrl") or "http://127.0.0.1:8080").rstrip("/")
