import copy
import glob
import json
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
SCENARIO_FILES = sorted(glob.glob(str(ROOT / "scenarios" / "*.json")))
EXAMPLE = ROOT.parent / "docs" / "contracts" / "simulator" / "scenario.example.json"


@pytest.fixture
def scn() -> dict:
    return json.loads(EXAMPLE.read_text(encoding="utf-8"))


@pytest.fixture
def make(scn):
    """Factory: deep copy of the example scenario with dotted-path overrides, e.g. make(**{'arrivals.profile': 'spike'})."""
    def _make(**over):
        s = copy.deepcopy(scn)
        for path, value in over.items():
            d = s
            keys = path.split(".")
            for k in keys[:-1]:
                d = d.setdefault(k, {})
            d[keys[-1]] = value
        return s
    return _make
