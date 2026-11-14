import httpx

import p2_smoke


def test_get_pages_reads_all_pages_and_preserves_filters(monkeypatch):
    calls = []
    def respond(request):
        calls.append(dict(request.url.params))
        page = int(request.url.params["page"])
        return httpx.Response(200, json={"items": [{"id": page}], "totalPages": 2})
    with httpx.Client(transport=httpx.MockTransport(respond)) as client:
        monkeypatch.setattr(p2_smoke, "http", client)
        assert p2_smoke.get_pages("station", "/api/v1/claims", sessionId="test") == [{"id": 0}, {"id": 1}]
    assert [c["page"] for c in calls] == ["0", "1"]
    assert all(c["sessionId"] == "test" for c in calls)
