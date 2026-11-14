"""Small, dependency-free trend summaries; missing data is never treated as zero."""
from __future__ import annotations

import math
from typing import Iterable


def _beta_fraction(a: float, b: float, x: float) -> float:
    """Continued fraction for the regularized incomplete beta function."""
    tiny = 1e-300
    qab, qap, qam = a + b, a + 1, a - 1
    c, d = 1.0, 1.0 - qab * x / qap
    d = 1 / (d if abs(d) > tiny else tiny)
    h = d
    for m in range(1, 201):
        m2 = 2 * m
        aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1 + aa * d
        d = 1 / (d if abs(d) > tiny else tiny)
        c = 1 + aa / c
        c = c if abs(c) > tiny else tiny
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1 + aa * d
        d = 1 / (d if abs(d) > tiny else tiny)
        c = 1 + aa / c
        c = c if abs(c) > tiny else tiny
        change = d * c
        h *= change
        if abs(change - 1) < 3e-14:
            return h
    raise ArithmeticError("incomplete beta did not converge")


def _student_two_sided_p(t: float, degrees: int) -> float:
    if not math.isfinite(t) or abs(t) > 1e150:
        return 0.0
    x = degrees / (degrees + t * t)
    if x == 0:
        return 0.0
    if x == 1:
        return 1.0
    a, b = degrees / 2, 0.5
    factor = math.exp(math.lgamma(a + b) - math.lgamma(a) - math.lgamma(b) + a * math.log(x) + b * math.log1p(-x))
    value = factor * _beta_fraction(a, b, x) / a if x < (a + 1) / (a + b + 2) else 1 - factor * _beta_fraction(b, a, 1 - x) / b
    return max(0.0, min(1.0, value))


def summarize_series(points: Iterable[tuple[float, float]], window_sec: float = 3600) -> dict:
    points = sorted((float(t), float(v)) for t, v in points if math.isfinite(float(t)) and math.isfinite(float(v)))
    if len(points) < 2 or points[-1][0] <= points[0][0]:
        return {"status": "PENDING", "reason": "at least two samples at distinct times are required", "samples": len(points)}
    start, end = points[0][0], points[-1][0]
    x = [(t - start) / 3600 for t, _ in points]
    y = [v for _, v in points]
    xbar, ybar = sum(x) / len(x), sum(y) / len(y)
    sxx = sum((v - xbar) ** 2 for v in x)
    slope = sum((a - xbar) * (b - ybar) for a, b in zip(x, y)) / sxx
    residual = sum((b - (ybar + slope * (a - xbar))) ** 2 for a, b in zip(x, y))
    stderr = math.sqrt(residual / (len(x) - 2) / sxx) if len(x) > 2 else None
    p_value = None if stderr is None else (1.0 if slope == 0 else 0.0) if stderr == 0 else _student_two_sided_p(slope / stderr, len(x) - 2)
    # Windows must not overlap: otherwise a short smoke run masquerades as a soak comparison.
    first = [v for t, v in points if t < start + window_sec]
    last = [v for t, v in points if t > end - window_sec]
    enough = end - start >= 2 * window_sec and first and last
    first_mean = sum(first) / len(first) if enough else None
    last_mean = sum(last) / len(last) if enough else None
    drift = (last_mean - first_mean) / abs(first_mean) * 100 if enough and first_mean != 0 else None
    return {"status": "OBSERVED", "samples": len(points), "durationSec": end - start,
            "slopePerHour": slope, "slopeStdError": stderr, "slopePValueTwoSided": p_value,
            "significanceNote": "OLS p-value assumes independent, normally distributed residuals; sampled time series may violate this",
            "firstWindowMean": first_mean, "lastWindowMean": last_mean, "driftPercent": drift,
            "windowComparison": "available" if enough else "PENDING: need two non-overlapping full windows"}


def analyze(samples: list[dict], window_sec: float = 3600) -> dict:
    series: dict[str, list[tuple[float, float]]] = {}
    for sample in samples:
        for name, value in sample.get("values", {}).items():
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                series.setdefault(name, []).append((sample["elapsedSec"], value))
    return {name: summarize_series(points, window_sec) for name, points in sorted(series.items())}
