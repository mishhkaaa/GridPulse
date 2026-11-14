from checks import CheckResult, event_accounting, incident_events_once, pending, summarize


def test_event_accounting_includes_duplicates_and_invalid():
    assert event_accounting(10, 7, 2, 1).status == "PASS"
    assert event_accounting(10, 6, 2, 1).status == "FAIL"
    assert event_accounting(10, 6, 2, 1, tolerance=1).status == "PASS"


def test_incident_events_once_detects_duplicate_for_subject_only():
    def event(kind, incident, subject):
        return {"eventType": kind, "payload": {"incidentId": incident, "subjectId": subject}}
    events = [event("incident.created", "i", "s"), event("incident.resolved", "i", "s"),
              event("incident.created", "other", "elsewhere"), event("incident.created", "other", "elsewhere")]
    assert incident_events_once(events, "s").status == "PASS"
    events.append(event("incident.resolved", "i", "s"))
    assert incident_events_once(events, "s").status == "FAIL"


def test_summarize_keeps_pending_separate():
    result = summarize([CheckResult("a", "PASS", verified_against="stub"), CheckResult("b", "FAIL"), pending("c", "missing")])
    assert result["counts"] == {"passed": 1, "failed": 1, "pending": 1}
    assert result["checks"][0]["verified_against"] == "stub"
