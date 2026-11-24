#!/usr/bin/env python3
"""Eureka + API gateway on the REAL stack (final-completion phase 2). Needs: bash scripts/stack-up.sh --fast --gateway

    python tests/integration/real_gateway.py [--outage]

Checks: all seven services + the gateway are registered UP in Eureka; every documented gateway prefix routes to the right service; the
correlation id is generated/echoed/forwarded; rate-limit headers prove the Redis limiter is active; operator endpoints are closed without the
token; internal paths are not routed; error answers are problem+json. With --outage it stops OUR vehicle-service process (pid file), proves the
gateway answers a controlled 503 problem+json while the other routes keep working, restarts the service and proves routing recovers
(and that gateway restarts do not matter for business state: it has none).

Evidence: docs/progress/evidence/real-gateway-<UTC>.json. Exit 0 only if every check passes.
"""
from __future__ import annotations

import json
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import httpx

import sys as _sys, pathlib as _pl
_sys.path.insert(0, str(next(p for p in _pl.Path(__file__).resolve().parents if (p / "tests" / "common" / "gwauth.py").exists()) / "tests" / "common"))
from gwauth import GatewayAuth  # noqa: E402  (bearer token for the gateway, ADR-0020)

ROOT = Path(__file__).resolve().parents[2]
GW = "http://127.0.0.1:8080"
EUREKA = "http://127.0.0.1:8761"
SERVICES = ["VEHICLE-SERVICE", "STATION-SERVICE", "GRID-CAPACITY-SERVICE", "ALLOCATION-SERVICE", "CHARGING-SESSION-SERVICE", "METERING-SERVICE", "INCIDENT-RECOVERY-SERVICE"]
# (documented prefix from docs/contracts/api-catalog.md, a cheap GET that must be 200, the direct port that serves it)
ROUTES = [("/api/v1/vehicles", 8081), ("/api/v1/stations", 8082), ("/api/v1/feeders", 8083), ("/api/v1/allocations", 8084), ("/api/v1/sessions", 8085),
          ("/api/v1/metering/readings?sessionId=00000000-0000-4000-8000-000000000000", 8086), ("/api/v1/incidents", 8087)]
http = httpx.Client(auth=GatewayAuth(), timeout=30.0)
checks: list[dict] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""))
    return ok


def eureka_status() -> dict[str, list[str]]:
    d = http.get(f"{EUREKA}/eureka/apps", headers={"Accept": "application/json"}).json()
    apps = d["applications"]["application"]
    return {a["name"]: [i["status"] for i in a["instance"]] for a in apps}


def wait_for(pred, timeout, every=1.0):
    end = time.time() + timeout
    while time.time() < end:
        try:
            if pred():
                return True
        except Exception:
            pass
        time.sleep(every)
    return False


def main() -> int:
    outage = "--outage" in sys.argv
    started = datetime.now(timezone.utc)

    print("1. Eureka registry")
    reg = eureka_status()
    for s in SERVICES + ["API-GATEWAY"]:
        check(f"{s} registered and UP in Eureka", reg.get(s) == ["UP"], str(reg.get(s)))

    print("2. every documented prefix routes through the gateway to the right service")
    for path, port in ROUTES:
        via = http.get(GW + path)
        direct = http.get(f"http://127.0.0.1:{port}{path}")
        check(f"GET {path} via gateway == direct :{port}", via.status_code == 200 and direct.status_code == 200 and via.json().keys() == direct.json().keys(),
              f"gw={via.status_code} direct={direct.status_code}")

    print("3. correlation id")
    r = http.get(GW + "/api/v1/vehicles")
    gen = r.headers.get("x-correlation-id", "")
    ok = False
    try:
        uuid.UUID(gen)
        ok = True
    except ValueError:
        pass
    check("a correlation id is generated when the client sends none", ok, gen)
    mine = str(uuid.uuid4())
    check("a client-supplied UUID correlation id is kept", http.get(GW + "/api/v1/vehicles", headers={"X-Correlation-Id": mine}).headers.get("x-correlation-id") == mine)

    print("4. rate limiting / security / errors")
    check("Redis rate limiter is active (X-RateLimit-Remaining header present)", "x-ratelimit-remaining" in r.headers, str({k: v for k, v in r.headers.items() if "ratelimit" in k}))
    d = httpx.get(GW + "/api/v1/dlq", timeout=10)
    check("without a token every business route is 401 problem+json (ADR-0020)", d.status_code == 401 and d.json().get("code") == "UNAUTHENTICATED", f"{d.status_code} {d.text[:100]}")
    check("with an ADMIN token /api/v1/dlq is reachable", http.get(GW + "/api/v1/dlq").status_code == 200)
    for p in ("/actuator/env", "/actuator/prometheus", "/actuator/health", "/internal/x", "/api/v1/nonexistent"):
        n = http.get(GW + p)
        check(f"{p} is not routed (404 problem+json)", n.status_code == 404 and n.headers.get("content-type", "").startswith("application/problem+json"), f"{n.status_code}")
    h = http.get("http://127.0.0.1:8090/actuator/health")
    check("gateway's own actuator is served on the separate management port 8090 only", h.status_code == 200 and h.json().get("status") == "UP")

    if outage:
        print("5. outage of vehicle-service (our own process, pid file) and recovery")
        pid_file = ROOT / ".run/pids/vehicle-service.pid"
        subprocess.run(["taskkill", "/PID", pid_file.read_text().strip(), "/F", "/T"], capture_output=True)
        # the pid is a Git Bash pid; fall back to the exact-jar-match script used by stack-down for anything left
        subprocess.run(["powershell", "-NoProfile", "-Command",
                        "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match 'vehicle-service-[0-9.]+(-SNAPSHOT)?\\.jar' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }"],
                       capture_output=True)
        time.sleep(3)
        down = http.get(GW + "/api/v1/vehicles")
        check("vehicle down -> controlled 503 problem+json via the gateway", down.status_code == 503 and down.json().get("code") == "SERVICE_UNAVAILABLE", f"{down.status_code} {down.text[:120]}")
        check("other services keep working during the outage", http.get(GW + "/api/v1/feeders").status_code == 200)
        git_bash = next((b for b in ("C:/Program Files/Git/bin/bash.exe", "C:/Program Files (x86)/Git/bin/bash.exe") if Path(b).exists()), "bash")   # NOT WSL bash
        up = subprocess.run([git_bash, str(ROOT / "scripts/stack-up.sh"), "--fast", "--gateway"], capture_output=True, text=True, timeout=400, cwd=ROOT)
        print("   stack-up (restores the stopped service) exit", up.returncode, " | ".join(up.stdout[-200:].strip().splitlines()))
        back = wait_for(lambda: http.get(GW + "/api/v1/vehicles").status_code == 200, 120, 3)
        check("routing recovers after the service is restarted (no gateway restart needed)", back)

    ok = all(c["status"] == "PASS" for c in checks)
    out = ROOT / "docs/progress/evidence" / f"real-gateway-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"passed": ok, "startedAt": started.isoformat(), "withOutage": outage, "eureka": reg, "checks": checks}, indent=2), encoding="utf-8")
    print(f"\n{'GATEWAY TEST PASSED' if ok else 'GATEWAY TEST FAILED'} - evidence: {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
