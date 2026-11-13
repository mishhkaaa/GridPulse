"""Simulated time vs wall-clock time.

*Simulated time* (sim seconds since scenario start) drives DOMAIN behaviour: arrivals, dwell times, SoC growth, spacing of readings.
*Wall time* drives everything the services measure in real seconds: heartbeats, reservation TTLs, API latency, and the ``measuredAt``
of readings. ``speed`` = simulated seconds per wall second (60 => one wall minute is one simulated hour).
"""
from __future__ import annotations

import time
from datetime import datetime, timedelta, timezone
from typing import Callable


class SimClock:
    def __init__(self, speed: float, time_fn: Callable[[], float] = time.monotonic, sleep_fn: Callable[[float], None] = time.sleep,
                 utc_now_fn: Callable[[], datetime] = lambda: datetime.now(timezone.utc)):
        if speed <= 0:
            raise ValueError("speed must be > 0")
        self.speed = speed
        self._time, self._sleep, self._utc_now = time_fn, sleep_fn, utc_now_fn
        self._t0 = self._time()
        self._utc0 = self._utc_now()

    def restart(self) -> None:
        self._t0 = self._time()
        self._utc0 = self._utc_now()

    def sim_now(self) -> float:
        return (self._time() - self._t0) * self.speed

    def wall_seconds(self, sim_seconds: float) -> float:
        """Wall duration of a simulated duration."""
        return sim_seconds / self.speed

    def sleep_until_sim(self, sim_t: float) -> None:
        remaining = (sim_t - self.sim_now()) / self.speed
        if remaining > 0:
            self._sleep(remaining)

    def utc_at_sim(self, sim_t: float) -> datetime:
        """The wall-clock UTC instant corresponding to a simulated instant. Used for departureAt, so a deadline is consistent with the
        services' wall-clock timers (e.g. dwell of 2 sim hours at speed 60 is a departure 2 wall minutes from now)."""
        return self._utc0 + timedelta(seconds=sim_t / self.speed)

    def utc_now(self) -> datetime:
        return self._utc_now()


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
