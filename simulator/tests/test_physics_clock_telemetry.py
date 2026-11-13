import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator

from gridpulse_sim.clock import SimClock, iso
from gridpulse_sim.load import synthetic_sessions, telemetry_burst
from gridpulse_sim.physics import TAPER_FROM_SOC, advance, charging_power_kw
from gridpulse_sim.telemetry import build_reading

SCHEMAS = Path(__file__).resolve().parents[2] / "docs" / "contracts" / "events" / "schemas"


# ------------------------------------------------------------------ physics
def test_power_is_the_minimum_of_grant_vehicle_and_charger():
    assert charging_power_kw(30, 50, 11, 22) == 11
    assert charging_power_kw(30, 7.2, 11, 22) == 7.2
    assert charging_power_kw(30, 50, 50, 22) == 22


def test_no_power_without_grant_or_when_full():
    assert charging_power_kw(30, 0, 11, 22) == 0
    assert charging_power_kw(100, 11, 11, 22) == 0


def test_taper_is_monotonic_and_bounded():
    prev = charging_power_kw(TAPER_FROM_SOC, 11, 11, 22)
    assert prev == 11
    for soc in range(81, 100):
        p = charging_power_kw(float(soc), 11, 11, 22)
        assert 0 < p <= prev and p >= 1.1 - 1e-9
        prev = p


def test_energy_is_conserved_between_power_time_and_soc():
    soc0, battery, power, dt = 20.0, 60.0, 11.0, 1800.0
    soc1, e = advance(soc0, power, dt, battery)
    assert e == pytest.approx(power * dt / 3600)
    assert (soc1 - soc0) / 100 * battery == pytest.approx(e)


def test_soc_never_exceeds_100_and_energy_is_capped_by_remaining_capacity():
    soc, e = advance(99.0, 50.0, 3600.0, 60.0)
    assert soc == 100.0
    assert e == pytest.approx(0.6)


def test_zero_power_or_zero_time_changes_nothing():
    assert advance(50, 0, 100, 60) == (50, 0.0)
    assert advance(50, 11, 0, 60) == (50, 0.0)


def test_integration_over_many_steps_matches_the_total():
    soc, total = 10.0, 0.0
    for _ in range(200):
        p = charging_power_kw(soc, 22, 22, 22)
        soc, e = advance(soc, p, 30.0, 60.0)
        total += e
    assert total == pytest.approx((soc - 10.0) / 100 * 60.0)
    assert total > 0


# ------------------------------------------------------------------ clock
class FakeTime:
    def __init__(self):
        self.t = 0.0
        self.base = datetime(2026, 11, 13, 9, 0, tzinfo=timezone.utc)
    def time(self): return self.t
    def sleep(self, s): self.t += s
    def utc(self): return self.base + timedelta(seconds=self.t)


def test_clock_maps_simulated_to_wall_time():
    ft = FakeTime()
    c = SimClock(60, ft.time, ft.sleep, ft.utc)
    assert c.sim_now() == 0
    ft.t = 10
    assert c.sim_now() == 600
    assert c.wall_seconds(3600) == 60
    c.sleep_until_sim(1200)
    assert ft.t == pytest.approx(20)
    c.sleep_until_sim(10)  # already past: no sleep
    assert ft.t == pytest.approx(20)


def test_departure_deadlines_are_consistent_with_wall_clock_timers():
    ft = FakeTime()
    c = SimClock(60, ft.time, ft.sleep, ft.utc)
    # a two-simulated-hour dwell at speed 60 is a departure two WALL minutes from now
    assert c.utc_at_sim(7200) - c.utc_at_sim(0) == timedelta(minutes=2)
    assert iso(c.utc_at_sim(0)) == "2026-11-13T09:00:00.000Z"


def test_invalid_speed_is_rejected():
    with pytest.raises(ValueError):
        SimClock(0)


# ------------------------------------------------------------------ telemetry contract
def test_reading_envelope_validates_against_the_contract_schema():
    schema = json.loads((SCHEMAS / "meter.reading.recorded.v1.schema.json").read_text(encoding="utf-8"))
    r = build_reading("00003001-0000-4000-8000-000000003001", "00002101-0000-4000-8000-000000002101", 7, "2026-11-13T09:05:00.000Z", 7.2, 3.4, 26.5)
    errors = list(Draft202012Validator(schema).iter_errors(r))
    assert not errors, [e.message for e in errors]
    assert r["payload"]["seq"] == 7 and r["eventType"] == "meter.reading.recorded"


def test_reading_values_are_clamped_and_rounded():
    r = build_reading("s", "c", 1, "2026-11-13T09:05:00.000Z", 7.123456, 1.234567, 120.0)
    assert r["payload"]["socPercent"] == 100.0
    assert r["payload"]["powerKw"] == 7.123 and r["payload"]["cumulativeEnergyKwh"] == 1.2346


# ------------------------------------------------------------------ high-load mode
class FakeProducer:
    def __init__(self): self.sent_readings, self.errors = [], 0
    def send(self, r): self.sent_readings.append(r)
    def flush(self, *a): return 0


def test_telemetry_burst_hits_the_target_rate_with_monotonic_seq_per_session():
    ft = FakeTime()
    p = FakeProducer()
    res = telemetry_burst(p, synthetic_sessions(5), rate_per_sec=1000, duration_sec=2, time_fn=ft.time, sleep_fn=lambda s: ft.sleep(0.01))
    assert 1900 <= res.sent <= 2100
    by: dict[str, list[int]] = {}
    for r in p.sent_readings:
        by.setdefault(r["payload"]["sessionId"], []).append(r["payload"]["seq"])
    assert len(by) == 5
    for seqs in by.values():
        assert seqs == list(range(1, len(seqs) + 1))


def test_telemetry_burst_rejects_nonsense():
    with pytest.raises(ValueError):
        telemetry_burst(FakeProducer(), [], 10, 1)
