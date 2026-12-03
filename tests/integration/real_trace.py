#!/usr/bin/env python3
"""One complete DISTRIBUTED TRACE across several services and Kafka, read back from Tempo (final-completion phase 3).

Needs: stack with --gateway AND the obs profile (scripts/infra-up.sh obs). Creates a feeder, station, vehicle through the API gateway, then starts a
charging session with a W3C `traceparent` of OUR choosing. The trace id must then appear in spans of the gateway, the Session service
(HTTP + outbox write), Allocation (Kafka consumer, after the hop Session -> Kafka -> Allocation) and further services; Tempo is asked for that trace id.

    python tests/integration/real_trace.py

Evidence: docs/progress/evidence/real-trace-<UTC>.json (span list per service). Exit 0 only if >= 4 distinct services have spans in ONE trace and
at least one Kafka hop is in it.
"""
from __future__ import annotations

import json
import sys
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

ROOT = Path(__file__).resolve().parents[2]
GW, TEMPO = "http://127.0.0.1:8080", "http://127.0.0.1:3200"
http = httpx.Client(auth=GatewayAuth(), timeout=60.0)


def post(path, body, headers=None):
    h = {"Idempotency-Key": str(uuid.uuid4())}
    h.update(headers or {})
    r = http.post(GW + path, json=body, headers=h)
    r.raise_for_status()
    return r.json()


def main() -> int:
    run = uuid.uuid4().hex[:6]
    feeder = post("/api/v1/feeders", {"name": f"Trace Feeder {run}", "capacityKw": 50})
    station = post("/api/v1/stations", {"name": f"Trace Station {run}", "feederId": feeder["feederId"],
                                         "chargers": [{"maxPowerKw": 22, "connectorType": "CCS2"}]})
    vehicle = post("/api/v1/vehicles", {"registrationNumber": f"TR-{run}", "batteryCapacityKwh": 60, "maxChargePowerKw": 11, "connectorType": "CCS2", "priorityClass": "STANDARD"})
    time.sleep(8)   # read models (Allocation) learn vehicle/station/feeder from events
    trace_id = uuid.uuid4().hex
    parent = f"00-{trace_id}-{uuid.uuid4().hex[:16]}-01"
    dep = (datetime.now(timezone.utc) + timedelta(hours=2)).strftime("%Y-%m-%dT%H:%M:%SZ")
    sess = post("/api/v1/sessions", {"vehicleId": vehicle["vehicleId"], "stationId": station["stationId"], "initialSocPercent": 78, "targetSocPercent": 80, "departureAt": dep},
                {"traceparent": parent})
    sid = sess["sessionId"]
    print("trace id", trace_id, "session", sid)

    # wait until the session reached CHARGING (the whole chain ran), then give exporters time to flush
    for _ in range(60):
        st = http.get(f"{GW}/api/v1/sessions/{sid}").json()["status"]
        if st in ("CHARGING", "COMPLETED", "FAILED"):
            break
        time.sleep(2)
    time.sleep(15)

    spans = []
    for _ in range(20):
        r = http.get(f"{TEMPO}/api/traces/{trace_id}")
        if r.status_code == 200:
            spans = []
            for b in r.json().get("batches", []):
                svc = next((a["value"].get("stringValue") for a in b["resource"]["attributes"] if a["key"] == "service.name"), "?")
                for ss in b.get("scopeSpans", []):
                    for sp in ss.get("spans", []):
                        spans.append({"service": svc, "name": sp["name"], "kind": sp.get("kind"), "spanId": sp["spanId"], "parentSpanId": sp.get("parentSpanId", "")})
            if len({s["service"] for s in spans}) >= 4:
                break
        time.sleep(3)

    services = sorted({s["service"] for s in spans})
    kafka = [s for s in spans if "kafka" in s["name"].lower() or "process" in s["name"].lower() and s["kind"] in ("SPAN_KIND_CONSUMER", 5)]
    consumer_spans = [s for s in spans if s["kind"] in ("SPAN_KIND_CONSUMER", 5)]
    print("services in the trace:", services)
    print("span count:", len(spans), " consumer (Kafka) spans:", len(consumer_spans))
    for sv in services:
        print(f"  {sv}: {sorted({s['name'] for s in spans if s['service'] == sv})[:6]}")
    checks = [
        {"check": "trace id supplied at the gateway is found in Tempo", "status": "PASS" if spans else "FAIL", "detail": f"{len(spans)} spans"},
        {"check": ">= 4 distinct services contributed spans to ONE trace", "status": "PASS" if len(services) >= 4 else "FAIL", "detail": str(services)},
        {"check": "the trace contains a Kafka consumer span (context crossed a Kafka hop)", "status": "PASS" if consumer_spans else "FAIL", "detail": str(sorted({s['service'] for s in consumer_spans}))},
    ]
    ok = all(c["status"] == "PASS" for c in checks)
    for c in checks:
        print(f"  [{c['status']}] {c['check']} - {c['detail']}")
    http.post(f"{GW}/api/v1/sessions/{sid}/cancel", json={"reason": "test cleanup"})   # the test station sends no heartbeat, the session would wait for a charger forever
    out = ROOT / "docs/progress/evidence" / f"real-trace-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "traceId": trace_id, "sessionId": sid, "services": services, "checks": checks, "spans": spans}, indent=2), encoding="utf-8")
    print(f"\n{'TRACE TEST PASSED' if ok else 'TRACE TEST FAILED'} - evidence: {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
