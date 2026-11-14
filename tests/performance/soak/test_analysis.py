from analysis import analyze, summarize_series


def test_trend_and_non_overlapping_window_comparison():
    result = summarize_series([(0, 10), (3600, 12), (7200, 14), (10800, 16)], 3600)
    assert result["slopePerHour"] == 2
    assert result["firstWindowMean"] == 10
    assert result["lastWindowMean"] == 16
    assert result["driftPercent"] == 60
    assert result["slopePValueTwoSided"] == 0


def test_student_t_probability_matches_known_reference():
    from analysis import _student_two_sided_p
    assert abs(_student_two_sided_p(2.228, 10) - 0.05) < 0.0001


def test_short_and_missing_series_remain_pending():
    assert summarize_series([(0, 1)])["status"] == "PENDING"
    result = summarize_series([(0, 0), (10, 1)], 3600)
    assert result["driftPercent"] is None
    assert result["windowComparison"].startswith("PENDING")
    assert "missing" not in analyze([{"elapsedSec": 0, "values": {"missing": None}}])
