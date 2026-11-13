"""Charging physics. Consistent units: power kW, energy kWh, SoC percent 0-100, time seconds (SIMULATED seconds).

The simulator never decides how much power a session gets - the services do (granted kW). Physics only decides what the
vehicle can actually draw below that grant, and integrates it into energy and SoC.
"""
from __future__ import annotations

TAPER_FROM_SOC = 80.0     # constant-power region ends here
TAPER_MIN_FRACTION = 0.10  # at 100 % SoC the vehicle still accepts this fraction of its limit


def charging_power_kw(soc: float, granted_kw: float, vehicle_max_kw: float, charger_max_kw: float) -> float:
    """min(grant, vehicle, charger), tapering linearly above 80 % SoC down to 10 % of the limit at 100 %. 0 when full or nothing granted."""
    if soc >= 100.0 or granted_kw <= 0:
        return 0.0
    limit = min(granted_kw, vehicle_max_kw, charger_max_kw)
    if soc <= TAPER_FROM_SOC:
        return limit
    frac = 1.0 - (soc - TAPER_FROM_SOC) / (100.0 - TAPER_FROM_SOC) * (1.0 - TAPER_MIN_FRACTION)
    return limit * frac


def advance(soc: float, power_kw: float, dt_sim_sec: float, battery_kwh: float) -> tuple[float, float]:
    """Integrates one step. Returns (new_soc, energy_delivered_kwh). Energy is never created: dE = P * dt, and SoC rises by dE / capacity."""
    if power_kw <= 0 or dt_sim_sec <= 0:
        return soc, 0.0
    room_kwh = (100.0 - soc) / 100.0 * battery_kwh
    energy = min(power_kw * dt_sim_sec / 3600.0, room_kwh)
    return min(100.0, soc + energy / battery_kwh * 100.0), energy
