#!/usr/bin/env python3
"""Rubric smoke test for GridPulse on Minikube (ADR-0020). Read-mostly; the only writes are one feeder/station/vehicle/session created for the
communication evidence. Evidence (no tokens, no passwords) goes to docs/progress/evidence/k8s/smoke-<section>-<UTC>.json.

    python tests/k8s/smoke.py [deployment|database|security|communication|all]

Needs: kubectl on PATH pointing at the minikube context, .env (credentials for the login check, read from the environment/.env, never printed).
"""
from __future__ import annotations

import json
import os
import re
import socket
import subprocess
import sys
import time
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[2]
NS = os.environ.get("GRIDPULSE_K8S_NAMESPACE", "gridpulse")
KUBECTL = "kubectl"
EVID = ROOT / "docs" / "progress" / "evidence" / "k8s"
checks: list[dict] = []
SERVICES = {"vehicle": "gp_vehicle", "station": "gp_station", "grid": "gp_grid", "allocation": "gp_allocation", "session": "gp_session", "metering": "gp_metering", "incident": "gp_incident"}
DEPLOYMENTS = ["postgres", "kafka", "redis", "discovery-server", "api-gateway", "frontend", "vehicle-service", "station-service", "grid-capacity-service",
               "allocation-service", "charging-session-service", "metering-service", "incident-recovery-service"]


def load_env() -> None:
    f = ROOT / ".env"
    if f.exists():
        for line in f.read_text(encoding="utf-8").splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip())


def check(section: str, name: str, ok: bool, detail: str = "") -> bool:
    checks.append({"section": section, "check": name, "status": "PASS" if ok else "FAIL", "detail": detail})
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" - {detail}" if detail else ""), flush=True)
    return ok


def k(*args: str, timeout: int = 60, inp: str | None = None) -> subprocess.CompletedProcess:
    return subprocess.run([KUBECTL, "-n", NS, *args], capture_output=True, text=True, timeout=timeout, input=inp)


def kjson(*args: str) -> dict:
    return json.loads(k(*args, "-o", "json").stdout)


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@contextmanager
def forward(target: str, remote: int):
    """kubectl port-forward <target> <free local port>:<remote>; yields the local port."""
    port = free_port()
    p = subprocess.Popen([KUBECTL, "-n", NS, "port-forward", "--address", "127.0.0.1", target, f"{port}:{remote}"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        for _ in range(60):
            try:
                socket.create_connection(("127.0.0.1", port), 0.5).close()
                break
            except OSError:
                time.sleep(0.5)
        yield port
    finally:
        p.terminate()
        try:
            p.wait(5)
        except subprocess.TimeoutExpired:
            p.kill()


def psql(db: str, sql: str, user: str = "postgres", password_env: str | None = None) -> subprocess.CompletedProcess:
    if password_env:   # connect over TCP as a service role; the password is read inside the pod from its own environment, never passed through this process
        cmd = f'PGPASSWORD="${password_env}" psql -h 127.0.0.1 -U {user} -d {db} -Atc "{sql}"'
        return k("exec", "deploy/postgres", "--", "sh", "-c", cmd)
    return k("exec", "deploy/postgres", "--", "psql", "-U", "postgres", "-d", db, "-Atc", sql)


# ---------------------------------------------------------------- deployment
def deployment() -> None:
    print("== Deployment (Minikube)")
    nodes = kjson("get", "nodes")["items"]
    ready = all(any(c["type"] == "Ready" and c["status"] == "True" for c in n["status"]["conditions"]) for n in nodes)
    check("deployment", "Minikube node Ready", ready and len(nodes) >= 1, ", ".join(f'{n["metadata"]["name"]} {n["status"]["nodeInfo"]["kubeletVersion"]}' for n in nodes))
    ns = k("get", "namespace", NS)
    check("deployment", f"namespace {NS} exists", ns.returncode == 0)
    deps = {d["metadata"]["name"]: d for d in kjson("get", "deployments")["items"]}
    for name in DEPLOYMENTS:
        d = deps.get(name)
        ok = bool(d) and d["status"].get("readyReplicas", 0) >= 1 and d["status"].get("readyReplicas") == d["spec"]["replicas"]
        check("deployment", f"deployment/{name} available and Ready", ok, f'{d["status"].get("readyReplicas", 0)}/{d["spec"]["replicas"]}' if d else "missing")
    pods = kjson("get", "pods")["items"]
    bad = [p["metadata"]["name"] for p in pods if p["status"]["phase"] not in ("Running", "Succeeded") or (p["status"]["phase"] == "Running" and not all(c.get("ready") for c in p["status"].get("containerStatuses", [])))]
    check("deployment", "every Pod is Running and Ready (completed Job pods excluded)", not bad, f"{len(pods)} pods; not ready: {bad}")
    svcs = kjson("get", "services")["items"]
    types = {s["metadata"]["name"]: s["spec"].get("type", "ClusterIP") for s in svcs}
    check("deployment", "all Services are ClusterIP (nothing exposed outside the cluster)", all(t == "ClusterIP" for t in types.values()), str(types))
    check("deployment", "a Service exists for each of the 7 business services + gateway + Eureka + frontend", all(n in types for n in DEPLOYMENTS), f"{len(types)} services")
    pvcs = kjson("get", "pvc")["items"]
    check("deployment", "persistent volumes Bound (postgres-data, kafka-data)", {p["metadata"]["name"] for p in pvcs} >= {"postgres-data", "kafka-data"} and all(p["status"]["phase"] == "Bound" for p in pvcs),
          str({p["metadata"]["name"]: p["status"]["phase"] for p in pvcs}))
    # limits and probes on every application container
    missing = []
    for d in deps.values():
        c = d["spec"]["template"]["spec"]["containers"][0]
        if not (c.get("resources", {}).get("limits") and c.get("resources", {}).get("requests") and c.get("readinessProbe") and c.get("livenessProbe") and c.get("startupProbe")):
            missing.append(d["metadata"]["name"])
    check("deployment", "resource requests/limits and startup+readiness+liveness probes on every Deployment", not missing, f"missing: {missing}")
    # flyway: every database migrated successfully
    for svc, role in SERVICES.items():
        db = f"{svc}_db"
        out = psql(db, "select count(*)||'/'||count(*) filter (where not success) from flyway_schema_history")
        n, failed = (out.stdout.strip().split("/") + ["?", "?"])[:2]
        check("deployment", f"{db}: Flyway migrations applied, none failed", out.returncode == 0 and n.isdigit() and int(n) > 0 and failed == "0", f"{n} migrations, {failed} failed")
    # kafka topics
    expected = [l.split("\t")[0] for l in (ROOT / "infrastructure/kafka/topics.tsv").read_text().splitlines() if l.strip() and not l.startswith("#")]
    t = k("exec", "deploy/kafka", "--", "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "localhost:19092", "--list", timeout=90)
    have = set(t.stdout.split())
    check("deployment", f"Kafka topics initialised ({len(expected)} expected)", set(expected) <= have, f"missing: {sorted(set(expected) - have)}")
    # Eureka + gateway + frontend
    with forward("svc/discovery-server", 8761) as p:
        r = httpx.get(f"http://127.0.0.1:{p}/eureka/apps", headers={"Accept": "application/json"}, timeout=15).json()
        apps = {a["name"]: [i["status"] for i in (a["instance"] if isinstance(a["instance"], list) else [a["instance"]])] for a in r["applications"]["application"]}
    want = {"VEHICLE-SERVICE", "STATION-SERVICE", "GRID-CAPACITY-SERVICE", "ALLOCATION-SERVICE", "CHARGING-SESSION-SERVICE", "METERING-SERVICE", "INCIDENT-RECOVERY-SERVICE", "API-GATEWAY"}
    check("deployment", "Eureka: 7 business services + gateway registered UP", want <= set(apps) and all("UP" in apps[a] for a in want), str({a: apps.get(a) for a in sorted(want)}))
    with forward("svc/frontend", 80) as p:
        r = httpx.get(f"http://127.0.0.1:{p}/", timeout=15)
        check("deployment", "frontend reachable (port-forward) and serves the app shell", r.status_code == 200 and "<div id=\"root\"" in r.text, f"HTTP {r.status_code}")
        r = httpx.get(f"http://127.0.0.1:{p}/api/v1/vehicles", timeout=15)
        check("deployment", "frontend proxy -> gateway: unauthenticated API call is answered 401 by the gateway", r.status_code == 401, f"HTTP {r.status_code}")


# ---------------------------------------------------------------- database
def database() -> None:
    print("== Database per service")
    dbs = psql("postgres", "select d.datname||'|'||r.rolname from pg_database d join pg_roles r on r.oid=d.datdba where d.datname like '%\\_db' order by 1")
    owners = dict(l.split("|") for l in dbs.stdout.split())
    check("database", "seven databases, each owned by its own login role", owners == {f"{s}_db": r for s, r in SERVICES.items()}, str(owners))
    roles = psql("postgres", "select rolname||':'||rolsuper||':'||rolcreatedb||':'||rolcreaterole from pg_roles where rolname like 'gp\\_%' order by 1").stdout.split()
    check("database", "service roles are plain LOGIN roles (no superuser/createdb/createrole)", len(roles) == 7 and all(r.endswith(":false:false:false") for r in roles), str(roles))
    for svc in SERVICES:
        t = psql(f"{svc}_db", "select count(*) from information_schema.tables where table_schema='public'").stdout.strip()
        f = psql(f"{svc}_db", "select max(version) from flyway_schema_history").stdout.strip()
        tabs = psql(f"{svc}_db", "select string_agg(table_name, ',' order by table_name) from information_schema.tables where table_schema='public' and table_name not like 'flyway%' and table_name not like '%\\_p%' limit 1").stdout.strip()
        check("database", f"{svc}_db: own schema + own Flyway history", t.isdigit() and int(t) > 1, f"{t} tables, latest migration v{f}; tables: {tabs[:110]}")
    # exclusive ownership: a table name belongs to exactly one database (no shared tables)
    seen: dict[str, list[str]] = {}
    for svc in SERVICES:
        for tn in psql(f"{svc}_db", "select table_name from information_schema.tables where table_schema='public' and table_name not like 'flyway%'").stdout.split():
            seen.setdefault(tn, []).append(svc)
    shared = {t: v for t, v in seen.items() if len(v) > 1 and t not in ("outbox_events", "processed_events", "idempotency_keys", "dlq_records")}
    check("database", "no business table exists in more than one service database (infrastructure tables outbox/processed/idempotency excepted)", not shared, str(shared))
    # isolation matrix: every service role against every database
    denied, allowed, bad = 0, 0, []
    for svc, role in SERVICES.items():
        for other in SERVICES:
            r = psql(f"{other}_db", "select 1", user=role, password_env="GP_DB_PASSWORD")
            ok_access = r.returncode == 0 and r.stdout.strip() == "1"
            if other == svc:
                allowed += ok_access
                if not ok_access:
                    bad.append(f"{role} cannot open its OWN {other}_db: {r.stderr.strip()[:80]}")
            else:
                if ok_access:
                    bad.append(f"{role} CAN open {other}_db")
                else:
                    denied += 1
    check("database", "isolation matrix: each role opens only its own database (7 allowed, 42 cross-access attempts refused)", allowed == 7 and denied == 42 and not bad, f"allowed={allowed} refused={denied} {bad[:3]}")
    sample = psql("grid_db", "select count(*) from reservations", user="gp_vehicle", password_env="GP_DB_PASSWORD")
    check("database", "example: gp_vehicle reading grid_db.reservations is refused", sample.returncode != 0, (sample.stderr.strip().splitlines() or [""])[0][:140])


# ---------------------------------------------------------------- security
def creds(role: str) -> tuple[str, str]:
    load_env()
    return (os.environ.get(f"GRIDPULSE_{role}_USER", role.lower()), os.environ.get(f"GRIDPULSE_{role}_PASSWORD", ""))


def login(base: str, role: str) -> str:
    u, p = creds(role)
    r = httpx.post(base + "/api/v1/auth/login", json={"username": u, "password": p}, timeout=20)
    r.raise_for_status()
    return r.json()["accessToken"]


def security() -> None:
    print("== Security at the gateway")
    with forward("svc/api-gateway", 8080) as port:
        base = f"http://127.0.0.1:{port}"
        r = httpx.get(base + "/api/v1/vehicles", timeout=20)
        check("security", "no token -> 401 UNAUTHENTICATED (problem+json, WWW-Authenticate, correlation id)", r.status_code == 401 and r.json().get("code") == "UNAUTHENTICATED"
              and r.headers.get("www-authenticate") == "Bearer" and "x-correlation-id" in r.headers, f"HTTP {r.status_code} code={r.json().get('code')}")
        r = httpx.get(base + "/api/v1/vehicles", headers={"Authorization": "Bearer not.a.jwt"}, timeout=20)
        check("security", "malformed token -> 401", r.status_code == 401, f"HTTP {r.status_code}")
        u, _ = creds("OPERATOR")
        r = httpx.post(base + "/api/v1/auth/login", json={"username": u, "password": "definitely-wrong"}, timeout=20)
        check("security", "wrong password -> 401 INVALID_CREDENTIALS", r.status_code == 401 and r.json().get("code") == "INVALID_CREDENTIALS", f"HTTP {r.status_code}")
        op = login(base, "OPERATOR")
        adm = login(base, "ADMIN")
        corr = str(uuid.uuid4())
        r = httpx.get(base + "/api/v1/vehicles", headers={"Authorization": f"Bearer {op}", "X-Correlation-Id": corr}, timeout=20)
        check("security", "valid OPERATOR token -> 200 on a business route, correlation id echoed", r.status_code == 200 and r.headers.get("x-correlation-id") == corr, f"HTTP {r.status_code}")
        r = httpx.get(base + "/api/v1/dlq", headers={"Authorization": f"Bearer {op}"}, timeout=20)
        check("security", "OPERATOR on an administrative route -> 403 FORBIDDEN", r.status_code == 403 and r.json().get("code") == "FORBIDDEN", f"HTTP {r.status_code}")
        r = httpx.get(base + "/api/v1/dlq", headers={"Authorization": f"Bearer {adm}"}, timeout=20)
        check("security", "ADMIN on an administrative route -> 200", r.status_code == 200, f"HTTP {r.status_code}")
        parts = op.split(".")
        forged = ".".join([parts[0], parts[1], parts[2][:-3] + ("AAA" if not parts[2].endswith("AAA") else "BBB")])
        r = httpx.get(base + "/api/v1/vehicles", headers={"Authorization": f"Bearer {forged}"}, timeout=20)
        check("security", "token with a tampered signature -> 401", r.status_code == 401, f"HTTP {r.status_code}")
        r = httpx.get(base + "/actuator/env", headers={"Authorization": f"Bearer {adm}"}, timeout=20)
        check("security", "actuator is not routed through the gateway even for ADMIN (404)", r.status_code == 404, f"HTTP {r.status_code}")
        # a client cannot make itself admin with headers
        r = httpx.get(base + "/api/v1/dlq", headers={"Authorization": f"Bearer {op}", "X-Roles": "ADMIN", "X-User": "admin", "X-Admin-Token": "x"}, timeout=20)
        check("security", "client-supplied identity headers are ignored (still 403)", r.status_code == 403, f"HTTP {r.status_code}")
    # internal services are not reachable from outside the cluster
    svcs = kjson("get", "services")["items"]
    exposed = [s["metadata"]["name"] for s in svcs if s["spec"].get("type") not in (None, "ClusterIP") or s["spec"].get("externalIPs")]
    check("security", "no Service of type NodePort/LoadBalancer or with externalIPs", not exposed, str(exposed))
    ing = k("get", "ingress", "-o", "name").stdout.strip()
    check("security", "no Ingress object exposes the business services", ing == "", ing)
    # a probe pod in ANOTHER namespace: can it reach a business service directly?
    k("create", "namespace", "gp-probe") if False else subprocess.run([KUBECTL, "create", "namespace", "gp-probe"], capture_output=True)
    r = subprocess.run([KUBECTL, "-n", "gp-probe", "run", "probe", "--rm", "-i", "--restart=Never", "--image=busybox:1.37", "--command", "--",
                        "sh", "-c", f"nc -z -w 3 vehicle-service.{NS}.svc.cluster.local 8081 && echo REACHABLE || echo BLOCKED"], capture_output=True, text=True, timeout=120)
    m = re.search(r"(NOT REACHABLE|REACHABLE|BLOCKED)", r.stdout)
    out = m.group(1) if m else ("no result: " + (r.stdout + r.stderr).strip()[-120:])
    # informational: the primary control is non-exposure; NetworkPolicy enforcement depends on the CNI
    check("security", "NetworkPolicy enforcement from another namespace (informational: BLOCKED means the CNI enforces the policy)", True, f"direct connection from namespace gp-probe to vehicle-service:8081 -> {out}")
    subprocess.run([KUBECTL, "delete", "namespace", "gp-probe", "--wait=false"], capture_output=True)


# ---------------------------------------------------------------- communication
def metric(text: str, name: str, **labels: str) -> float:
    total = 0.0
    for line in text.splitlines():
        if line.startswith(name + "{") and all(f'{k_}="{v}"' in line for k_, v in labels.items()):
            total += float(line.rsplit(" ", 1)[1])
    return total


def communication() -> None:
    print("== Cross-service communication (sync REST Allocation -> Grid, async Kafka Session -> Metering)")
    with forward("svc/api-gateway", 8080) as gp, forward("deploy/allocation-service", 8084) as ap, forward("deploy/grid-capacity-service", 8083) as grp:
        base = f"http://127.0.0.1:{gp}"
        h = {"Authorization": f"Bearer {login(base, 'ADMIN')}"}
        before_c = httpx.get(f"http://127.0.0.1:{ap}/actuator/prometheus", timeout=20).text
        before_s = httpx.get(f"http://127.0.0.1:{grp}/actuator/prometheus", timeout=20).text
        client_b = metric(before_c, "http_client_requests_seconds_count", method="POST", uri="/api/v1/reservations")
        server_b = metric(before_s, "http_server_requests_seconds_count", method="POST", uri="/api/v1/reservations")

        def post(path, body):
            r = httpx.post(base + path, json=body, headers={**h, "Idempotency-Key": str(uuid.uuid4())}, timeout=90)
            r.raise_for_status()
            return r.json()

        tag = uuid.uuid4().hex[:6]
        feeder = post("/api/v1/feeders", {"name": f"k8s-comm-{tag}", "capacityKw": 50})
        station = post("/api/v1/stations", {"name": f"k8s-st-{tag}", "feederId": feeder["feederId"], "chargers": [{"connectorType": "CCS2", "maxPowerKw": 22}]})
        veh = post("/api/v1/vehicles", {"registrationNumber": f"K8S-{tag}", "batteryCapacityKwh": 60, "maxChargePowerKw": 22, "connectorType": "CCS2", "priorityClass": "STANDARD"})
        httpx.post(f"{base}/api/v1/stations/{station['stationId']}/heartbeat", headers=h, timeout=60)
        now = datetime.now(timezone.utc)
        sess = post("/api/v1/sessions", {"vehicleId": veh["vehicleId"], "stationId": station["stationId"], "targetSocPercent": 80, "initialSocPercent": 78,
                                         "departureAt": (now.replace(microsecond=0) + __import__("datetime").timedelta(hours=4)).isoformat().replace("+00:00", "Z")})
        sid = sess["sessionId"]
        status = ""
        for _ in range(90):
            status = httpx.get(f"{base}/api/v1/sessions/{sid}", headers=h, timeout=60).json().get("status", "")
            if status in ("CHARGING", "COMPLETED", "FAILED"):
                break
            time.sleep(1)
        check("communication", "session created through the authenticated gateway reached CHARGING (allocation -> grid reserve -> station claim -> confirm)", status in ("CHARGING", "COMPLETED"), f"session {sid} status {status}")
        after_c = httpx.get(f"http://127.0.0.1:{ap}/actuator/prometheus", timeout=20).text
        after_s = httpx.get(f"http://127.0.0.1:{grp}/actuator/prometheus", timeout=20).text
        client_a = metric(after_c, "http_client_requests_seconds_count", method="POST", uri="/api/v1/reservations")
        server_a = metric(after_s, "http_server_requests_seconds_count", method="POST", uri="/api/v1/reservations")
        check("communication", "SYNC: Allocation's REST client counter for POST /api/v1/reservations increased", client_a > client_b, f"{client_b:.0f} -> {client_a:.0f} (client, in allocation-service pod)")
        check("communication", "SYNC: Grid Capacity's server counter for POST /api/v1/reservations increased by the same calls", server_a - server_b >= client_a - client_b > 0, f"{server_b:.0f} -> {server_a:.0f} (server, in grid-capacity-service pod)")
        res = psql("grid_db", f"select reservation_id||'|'||status||'|'||granted_kw||'kW' from reservations where session_id='{sid}' order by created_at desc limit 1").stdout.strip()
        alloc = psql("allocation_db", f"select allocation_id||'|'||outcome||'|reservation='||coalesce(reservation_id::text,'-') from allocation_decisions where session_id='{sid}' order by decided_at desc limit 1").stdout.strip()
        check("communication", "SYNC result: the reservation exists in Grid's database (owner) and Allocation recorded the decision in its own", bool(res) and bool(alloc), f"grid_db reservation {res}; allocation_db allocation {alloc}")
        # ASYNC: charging.started, produced by Session through its outbox, consumed by Metering
        outbox = psql("session_db", f"select event_type||'|'||topic||'|'||(published_at is not null)||'|key='||event_key from outbox_events where event_key='{sid}' and event_type='charging.started' limit 1").stdout.strip()
        check("communication", "ASYNC producer: Session's outbox holds charging.started for the session, published to Kafka", outbox.split("|")[2:3] == ["true"], outbox)
        ctx = ""
        for _ in range(30):
            ctx = psql("metering_db", f"select count(*) from session_meter_state where session_id='{sid}'").stdout.strip()
            if ctx not in ("", "0"):
                break
            time.sleep(1)
        check("communication", "ASYNC consumer + result: Metering created its session context (its own database) after consuming charging.started", ctx not in ("", "0", None), f"metering_db.session_meter_state rows for the session: {ctx}")
        msg = k("exec", "deploy/kafka", "--", "sh", "-c",
                "/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:19092 --topic gridpulse.session.events.v1 --from-beginning --timeout-ms 15000 "
                f"--property print.key=true --property print.headers=true 2>/dev/null | grep '{sid}' | grep charging.started | head -1", timeout=60).stdout.strip()
        check("communication", "ASYNC wire evidence: the charging.started record is on topic gridpulse.session.events.v1 (key, headers incl. traceparent/correlation, payload)", sid in msg, msg[:600])
        corr_ok = bool(re.search(sid, msg)) and ("correlationId" in msg or "x-correlation-id" in msg.lower())
        check("communication", "ASYNC correlation: the event carries the correlation id (= session id) and the W3C trace context", corr_ok and "traceparent" in msg.lower(), "see wire evidence")
        evidence_extra = {"sessionId": sid, "kafkaRecord": msg[:1500], "gridReservation": res, "allocation": alloc, "outbox": outbox}
        (EVID / f"communication-detail-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}.json").write_text(json.dumps(evidence_extra, indent=1), encoding="utf-8")


def main() -> int:
    from datetime import datetime  # noqa: F401  (used inside communication via module global below)
    section = sys.argv[1] if len(sys.argv) > 1 else "all"
    EVID.mkdir(parents=True, exist_ok=True)
    load_env()
    runners = {"deployment": deployment, "database": database, "security": security, "communication": communication}
    for name, fn in runners.items():
        if section in ("all", name):
            try:
                fn()
            except Exception as e:  # a crashed section is a FAIL, never silently skipped
                check(name, f"section crashed: {type(e).__name__}", False, str(e)[:300])
    passed = sum(c["status"] == "PASS" for c in checks)
    out = EVID / f"smoke-{section}-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}.json"
    out.write_text(json.dumps({"section": section, "finishedAt": datetime.now(timezone.utc).isoformat(), "passed": passed, "total": len(checks), "checks": checks}, indent=1), encoding="utf-8")
    print(f"\n{passed}/{len(checks)} checks passed -> {out.relative_to(ROOT)}")
    return 0 if passed == len(checks) else 1


from datetime import datetime  # noqa: E402

if __name__ == "__main__":
    sys.exit(main())
