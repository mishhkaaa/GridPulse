"""HIGH-LOAD mode: configurable traffic generation for performance experiments. NOT a domain simulation.

Unlike the domain runner this mode does not model vehicles, SoC or lifecycles; it pushes events/requests at a target rate and reports what
actually happened (achieved rate, errors, latencies). Use it to stress Kafka -> Metering ingestion. For HTTP throughput/latency use k6
(tests/performance); for realistic behaviour use the domain runner.
"""
from __future__ import annotations

import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone

from .clock import iso
from .telemetry import build_reading


@dataclass
class LoadResult:
    target_rate: float
    duration_sec: float
    sent: int
    errors: int
    achieved_rate: float
    wall_started_at: str
    wall_finished_at: str

    def as_dict(self) -> dict:
        return {"targetRatePerSec": self.target_rate, "durationSec": self.duration_sec, "sent": self.sent, "errors": self.errors,
                "achievedRatePerSec": round(self.achieved_rate, 2), "wallStartedAt": self.wall_started_at, "wallFinishedAt": self.wall_finished_at}


def synthetic_sessions(n: int) -> list[tuple[str, str]]:
    """(sessionId, chargerId) pairs. These sessions do not exist in Session Service: readings are parked by Metering (ingest-path load)."""
    return [(str(uuid.uuid4()), str(uuid.uuid4())) for _ in range(n)]


def telemetry_burst(producer, sessions: list[tuple[str, str]], rate_per_sec: float, duration_sec: float,
                    time_fn=time.monotonic, sleep_fn=time.sleep) -> LoadResult:
    """Emits readings round-robin over sessions at ``rate_per_sec`` (open loop, paced in 10 ms slices) for ``duration_sec``."""
    if rate_per_sec <= 0 or not sessions:
        raise ValueError("rate_per_sec must be > 0 and at least one session is required")
    seqs = [0] * len(sessions)
    energy = [0.0] * len(sessions)
    start = time_fn()
    started_iso = iso(datetime.now(timezone.utc))
    sent = 0
    i = 0
    slice_s = 0.01
    while True:
        elapsed = time_fn() - start
        if elapsed >= duration_sec:
            break
        due = int(elapsed * rate_per_sec) - sent  # catch up to the target rate (open loop: never slows down because the system is slow)
        for _ in range(min(due, int(rate_per_sec * 0.5) + 1)):
            k = i % len(sessions)
            i += 1
            seqs[k] += 1
            energy[k] += 0.001
            sid, cid = sessions[k]
            producer.send(build_reading(sid, cid, seqs[k], iso(datetime.now(timezone.utc)), 7.2, energy[k], min(100.0, 10 + energy[k])))
            sent += 1
        sleep_fn(slice_s)
    producer.flush()
    took = max(1e-9, time_fn() - start)
    return LoadResult(rate_per_sec, duration_sec, sent, getattr(producer, "errors", 0), sent / took, started_iso, iso(datetime.now(timezone.utc)))
