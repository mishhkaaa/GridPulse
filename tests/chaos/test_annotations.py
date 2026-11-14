from types import SimpleNamespace

import chaos


def test_annotation_records_failure_without_leaking_credentials(tmp_path, monkeypatch):
    class Client:
        def post(self, url, **kwargs):
            assert url == "http://localhost:3000/api/annotations"
            assert kwargs["json"]["tags"] == ["gridpulse-chaos", "sample"]
            return SimpleNamespace(status_code=403)
    monkeypatch.setattr(chaos, "RESULTS", tmp_path)
    monkeypatch.setattr(chaos.C, "Env", lambda **_kwargs: SimpleNamespace(http=Client()))
    monkeypatch.setenv("GRAFANA_ADMIN_PASSWORD", "test-secret")
    ctx = chaos.Ctx("sample", SimpleNamespace(p1_real=False, grafana_annotations=True))
    ctx.mark("started")
    assert ctx.notes == ["Grafana annotation started: PENDING (HTTP 403)"]
    assert "test-secret" not in str(ctx.notes)
