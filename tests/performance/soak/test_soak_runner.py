import httpx

import runner
from runner import kafka_group_lags, prometheus_values, session_counts


def test_prometheus_series_keep_service_identity():
    def respond(_request):
        return httpx.Response(200, json={"status": "success", "data": {"result": [
            {"metric": {"service": "station"}, "value": [1, "3"]},
            {"metric": {"service": "metering"}, "value": [1, "4"]},
        ]}})
    with httpx.Client(transport=httpx.MockTransport(respond)) as client:
        values, error = prometheus_values(client, "http://prom", "query")
    assert error is None
    assert values == {"{service=station}": 3, "{service=metering}": 4}


def test_missing_and_nonfinite_values_are_not_counted_as_zero():
    def response(result):
        return httpx.MockTransport(lambda _request: httpx.Response(200, json={"status": "success", "data": {"result": result}}))
    with httpx.Client(transport=response([])) as client:
        assert prometheus_values(client, "http://prom", "q") == ({}, "series absent")
    with httpx.Client(transport=response([{"metric": {}, "value": [1, "NaN"]}])) as client:
        assert prometheus_values(client, "http://prom", "q") == ({}, "non-finite value")


def test_session_counts_paginate_and_preserve_statuses():
    def respond(request):
        page = int(request.url.params["page"])
        return httpx.Response(200, json={"items": [{"status": "CHARGING" if page == 0 else "COMPLETED"}], "totalPages": 2})
    with httpx.Client(transport=httpx.MockTransport(respond)) as client:
        assert session_counts(client, "http://session") == {"status": "OBSERVED", "counts": {"CHARGING": 1, "COMPLETED": 1}}


def test_broker_lag_keeps_unknown_groups_pending(monkeypatch):
    class Result:
        returncode = 0
        stderr = ""
        stdout = "station-service gridpulse.session.events.v1 0 10 15 5 consumer host client\n"
    monkeypatch.setattr(runner.subprocess, "run", lambda *_args, **_kwargs: Result())
    result = kafka_group_lags()
    assert result["station-service"]["total"] == 5
    assert result["metering-service"]["status"] == "PENDING"
