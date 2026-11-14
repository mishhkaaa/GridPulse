"""Safety checks for cleanup: never publish or resolve without all guards."""
import json
import uuid

import pytest

import chaos


class Response:
    status_code = 404


class FakeEnv:
    def __init__(self):
        self.charger = str(uuid.uuid4())

    def get(self, *_args, **_kwargs):
        return Response()

    def pages(self, service, _path, **_params):
        if service == "metering":
            return [{"chargerId": self.charger}] * 120
        return []


@pytest.fixture
def evidence(tmp_path, monkeypatch):
    monkeypatch.setattr(chaos, "RESULTS", tmp_path)
    monkeypatch.setattr(chaos, "_matching_pids", lambda _: {7: "test stub"})
    monkeypatch.setattr(chaos, "_listening_pids", lambda _: {7})
    monkeypatch.setattr(chaos.C, "Env", FakeEnv)
    path = tmp_path / "known-out-of-order.json"
    path.write_text(json.dumps({"scenario": "out-of-order", "environment": "isolated STUB", "checks": [
        {"name": "all 120 shuffled readings stored", "status": "PASS", "detail": repr({"sessionId": str(uuid.uuid4())})}
    ]}))
    return path


def test_preview_and_missing_confirmation_do_not_mutate(evidence, monkeypatch):
    from confluent_kafka import Producer
    # If either guarded path constructs a producer, the test fails immediately.
    monkeypatch.setattr("confluent_kafka.Producer", lambda *_a, **_kw: pytest.fail("unexpected publish"))
    assert chaos.cleanup_synthetic(str(evidence), False, True) == 0
    assert chaos.cleanup_synthetic(str(evidence), False, False) == 3


def test_rejects_wrong_evidence_and_non_stub(evidence, monkeypatch):
    monkeypatch.setattr(chaos, "_listening_pids", lambda _: {8})
    with pytest.raises(RuntimeError, match="stub"):
        chaos.cleanup_synthetic(str(evidence), True, False)
    outside = evidence.parent.parent / "outside-out-of-order.json"
    outside.write_text("{}")
    with pytest.raises(ValueError, match="under tests/chaos/results"):
        chaos.cleanup_synthetic(str(outside), True, False)


def test_out_of_order_failure_still_ends_synthetic_session(monkeypatch):
    sent = []
    class Producer:
        def __init__(self, *_args, **_kwargs):
            pass
        def produce(self, topic, **kwargs):
            sent.append((topic, json.loads(kwargs["value"])))
        def flush(self, *_args):
            return 0
    monkeypatch.setattr("confluent_kafka.Producer", Producer)
    def fail(*_args):
        raise RuntimeError("simulated assertion failure")
    monkeypatch.setattr(chaos, "_out_of_order_work", fail)
    ctx = type("Context", (), {"notes": []})()
    with pytest.raises(RuntimeError, match="simulated assertion failure"):
        chaos.s_out_of_order(ctx, 0)
    assert ctx.notes[0].startswith("syntheticSession=")
    assert [event["eventType"] for _, event in sent] == ["charging.started", "charging.completed"]
    assert sent[0][1]["aggregateId"] == sent[1][1]["aggregateId"]


def test_out_of_order_producer_thread_failure_is_not_silenced(monkeypatch):
    class Producer:
        def __init__(self, *_args, **_kwargs):
            pass
        def produce(self, *_args, **_kwargs):
            raise RuntimeError("broker unavailable")
    monkeypatch.setattr("confluent_kafka.Producer", Producer)
    with pytest.raises(RuntimeError, match="telemetry producer failed"):
        chaos._out_of_order_work(None, None, str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4()))


def test_failed_fixture_cleanup_requires_finalized_state_and_confirmation(tmp_path, monkeypatch):
    from types import SimpleNamespace
    session, charger = str(uuid.uuid4()), str(uuid.uuid4())
    path = tmp_path / "failed-out-of-order.json"
    path.write_text(json.dumps({"scenario": "out-of-order", "passed": False, "environment": "isolated STUB",
                                "startedAt": "2026-11-14T05:00:00Z", "finishedAt": "2026-11-14T05:02:00Z"}))
    class Env:
        def get(self, *_a, **_kw): return Response()
        def pages(self, service, _path, **_kw):
            return [] if service == "metering" else [{"incidentId": "test", "status": "OPEN", "openedAt": "2026-11-14T05:01:00Z"}]
    monkeypatch.setattr(chaos, "RESULTS", tmp_path)
    monkeypatch.setattr(chaos, "_matching_pids", lambda _: {7: "stub"})
    monkeypatch.setattr(chaos, "_listening_pids", lambda _: {7})
    monkeypatch.setattr(chaos.C, "Env", Env)
    monkeypatch.setattr(chaos, "run", lambda *_a, **_kw: SimpleNamespace(returncode=0, stdout="FINALIZED|500.0000|2026-11-14 05:02:00+00\n"))
    assert chaos.cleanup_failed_synthetic(str(path), session, charger, False, True) == 0
    assert chaos.cleanup_failed_synthetic(str(path), session, charger, False, False) == 3
    monkeypatch.setattr(chaos, "run", lambda *_a, **_kw: SimpleNamespace(returncode=0, stdout="ACTIVE|500.0000|2026-11-14 05:02:00+00\n"))
    with pytest.raises(RuntimeError, match="finalized"):
        chaos.cleanup_failed_synthetic(str(path), session, charger, True, False)
