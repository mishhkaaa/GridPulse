"""Deterministic randomness: one independent stream per component, all derived from the single scenario seed."""
from __future__ import annotations

import numpy as np

STREAMS = ("fleet", "arrivals", "behaviour", "faults")


def streams(seed: int) -> dict[str, np.random.Generator]:
    """SeedSequence.spawn gives statistically independent children, so adding draws to one component never shifts another's sequence."""
    children = np.random.SeedSequence(seed).spawn(len(STREAMS))
    return {name: np.random.Generator(np.random.PCG64(c)) for name, c in zip(STREAMS, children)}


def sample(dist: dict, rng: np.random.Generator) -> float:
    """Draws from a schema 'distribution' object (fixed | uniform | normal); normal is clipped into [min, max]."""
    k = dist["kind"]
    if k == "fixed":
        return float(dist["value"])
    if k == "uniform":
        return float(rng.uniform(dist["min"], dist["max"]))
    if k == "normal":
        return float(min(dist["max"], max(dist["min"], rng.normal(dist["mean"], dist["stddev"]))))
    raise ValueError(f"unknown distribution kind {k!r}")
