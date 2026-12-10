#!/usr/bin/env python3
"""Generates the repetitive Kubernetes manifests (the seven business services, Eureka, gateway, frontend) under infrastructure/kubernetes/.
The generated YAML is committed and is what gets applied; re-run this script after changing the table below:  python scripts/dev/gen_k8s.py
Environment variables mirror infrastructure/docker/docker-compose.yml (the verified deployment) with Kubernetes service DNS names.
"""
from __future__ import annotations

import pathlib

OUT = pathlib.Path(__file__).resolve().parents[2] / "infrastructure" / "kubernetes" / "base" / "apps"
NS = "gridpulse"
EUREKA = "http://discovery-server:8761/eureka"
OTLP = "http://tempo:4318/v1/traces"   # exists only with the observability overlay; without it the exporter logs and drops spans


def secret(key: str, name: str | None = None) -> dict:
    return {"name": name or key, "valueFrom": {"secretKeyRef": {"name": "gridpulse-secrets", "key": key}}}


def plain(name: str, value: str) -> dict:
    return {"name": name, "value": value}


COMMON_P2 = [plain("EUREKA_ENABLED", "true"), plain("EUREKA_URL", EUREKA), plain("KAFKA_BOOTSTRAP", "kafka:19092"), plain("OTLP_TRACES_ENDPOINT", OTLP)]
COMMON_P1 = [plain("POSTGRES_HOST", "postgres"), plain("POSTGRES_PORT", "5432"), secret("GP_DB_PASSWORD"), plain("KAFKA_BOOTSTRAP_SERVERS", "kafka:19092"),
             plain("EUREKA_ENABLED", "true"), plain("EUREKA_HOST", "discovery-server"), plain("EUREKA_PORT", "8761"), plain("OTLP_TRACES_ENDPOINT", OTLP)]
REDIS = [plain("REDIS_HOST", "redis"), plain("REDIS_PORT", "6379")]

# name, port, request MiB, limit MiB, env, owner database (documentation label)
SERVICES = [
    ("vehicle-service", 8081, 320, 512, COMMON_P2 + [plain("DB_URL", "jdbc:postgresql://postgres:5432/vehicle_db"), plain("DB_USER", "gp_vehicle"), secret("GP_DB_PASSWORD")], "vehicle_db"),
    ("station-service", 8082, 320, 512, COMMON_P2 + REDIS + [plain("DB_URL", "jdbc:postgresql://postgres:5432/station_db"), plain("DB_USER", "gp_station"), secret("GP_DB_PASSWORD"),
                                                        plain("HEARTBEAT_TIMEOUT_SEC", "15")], "station_db"),
    ("grid-capacity-service", 8083, 320, 512, COMMON_P1, "grid_db"),
    ("allocation-service", 8084, 384, 640, COMMON_P1 + [plain("GRID_SERVICE_URL", "http://grid-capacity-service:8083"), plain("STATION_SERVICE_URL", "http://station-service:8082")], "allocation_db"),
    ("charging-session-service", 8085, 320, 512, COMMON_P1 + [plain("GRID_SERVICE_URL", "http://grid-capacity-service:8083")], "session_db"),
    ("metering-service", 8086, 320, 512, COMMON_P2 + REDIS + [plain("DB_URL", "jdbc:postgresql://postgres:5432/metering_db"), plain("DB_USER", "gp_metering"), secret("GP_DB_PASSWORD"),
                                                         plain("PROGRESS_MIN_INTERVAL_MS", "2000")], "metering_db"),
    ("incident-recovery-service", 8087, 320, 512, COMMON_P2 + [plain("DB_URL", "jdbc:postgresql://postgres:5432/incident_db"), plain("DB_USER", "gp_incident"), secret("GP_DB_PASSWORD"),
                                                           plain("GRID_URL", "http://grid-capacity-service:8083"), plain("SESSION_URL", "http://charging-session-service:8085"),
                                                           plain("STATION_URL", "http://station-service:8082"), plain("TELEMETRY_SILENT_AFTER_SEC", "30"),
                                                           plain("RECONCILIATION_INTERVAL_MS", "60000")], "incident_db"),
]


def dump(obj, indent=0) -> str:
    """Tiny YAML emitter (dict/list/str/int/bool) so the generator has no dependency."""
    pad = "  " * indent
    out = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            if isinstance(v, (dict, list)) and v:
                out.append(f"{pad}{k}:")
                out.append(dump(v, indent + 1))
            elif isinstance(v, (dict, list)):
                out.append(f"{pad}{k}: {'{}' if isinstance(v, dict) else '[]'}")
            else:
                out.append(f"{pad}{k}: {scalar(v)}")
    else:
        for v in obj:
            if isinstance(v, dict):
                items = list(v.items())
                first = True
                for k, val in items:
                    prefix = f"{pad}- " if first else f"{pad}  "
                    first = False
                    if isinstance(val, (dict, list)) and val:
                        out.append(f"{prefix}{k}:")
                        out.append(dump(val, indent + 2))
                    elif isinstance(val, (dict, list)):
                        out.append(f"{prefix}{k}: {'{}' if isinstance(val, dict) else '[]'}")
                    else:
                        out.append(f"{prefix}{k}: {scalar(val)}")
            else:
                out.append(f"{pad}- {scalar(v)}")
    return "\n".join(out)


def scalar(v) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (int, float)):
        return str(v)
    s = str(v)
    if s == "" or any(c in s for c in ":#{}[],&*!|>'\"%@`") or s.lower() in ("true", "false", "null", "yes", "no") or s[0] in "-?" or s.isdigit():
        return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'
    return s


def probes(port: int, base: str = "/actuator/health") -> dict:
    http = lambda path: {"httpGet": {"path": path, "port": port}}
    return {
        "startupProbe": {**http(f"{base}/liveness"), "periodSeconds": 5, "failureThreshold": 120, "timeoutSeconds": 3},
        "readinessProbe": {**http(f"{base}/readiness"), "periodSeconds": 5, "failureThreshold": 3, "timeoutSeconds": 3},
        "livenessProbe": {**http(f"{base}/liveness"), "periodSeconds": 10, "failureThreshold": 4, "timeoutSeconds": 3},
    }


def deployment(name: str, port: int, req_mi: int, lim_mi: int, env: list, image: str | None = None, extra_ports: list | None = None,
               probe_port: int | None = None, wait_for: list[str] | None = None, component: str = "business-service", db: str | None = None,
               cpu_req: str = "100m", cpu_lim: str = "1") -> str:
    labels = {"app.kubernetes.io/name": name, "app.kubernetes.io/part-of": "gridpulse", "app.kubernetes.io/component": component}
    meta_labels = dict(labels)
    if db:
        meta_labels["gridpulse/owns-database"] = db.replace("_", "-")
    pod_spec: dict = {
        "enableServiceLinks": False,    # a Service named "kafka" would otherwise inject KAFKA_PORT=tcp://... into every pod
        "automountServiceAccountToken": False,
    }
    if wait_for:
        pod_spec["initContainers"] = [{
            "name": "wait-for-infra", "image": "busybox:1.37",
            "command": ["sh", "-c", "for h in " + " ".join(wait_for) + "; do until nc -z -w 2 ${h%:*} ${h#*:}; do echo waiting for $h; sleep 2; done; done"],
            "resources": {"requests": {"cpu": "5m", "memory": "8Mi"}, "limits": {"memory": "32Mi"}},
        }]
    container = {
        "name": name, "image": image or f"gridpulse/{name}:k8s", "imagePullPolicy": "IfNotPresent",
        "ports": [{"name": "http", "containerPort": port}] + (extra_ports or []),
        "env": env,
        **probes(probe_port or port),
        "resources": {"requests": {"cpu": cpu_req, "memory": f"{req_mi}Mi"}, "limits": {"cpu": cpu_lim, "memory": f"{lim_mi}Mi"}},
        "securityContext": {"allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}},
    }
    pod_spec["containers"] = [container]
    dep = {
        "apiVersion": "apps/v1", "kind": "Deployment",
        "metadata": {"name": name, "namespace": NS, "labels": meta_labels},
        "spec": {
            "replicas": 1,
            "selector": {"matchLabels": {"app.kubernetes.io/name": name}},
            "template": {"metadata": {"labels": labels}, "spec": pod_spec},
        },
    }
    svc = {
        "apiVersion": "v1", "kind": "Service",
        "metadata": {"name": name, "namespace": NS, "labels": labels},
        "spec": {"type": "ClusterIP", "selector": {"app.kubernetes.io/name": name},
                 "ports": [{"name": "http", "port": port, "targetPort": "http"}]},
    }
    return dump(dep) + "\n---\n" + dump(svc) + "\n"


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    infra_wait = ["postgres:5432", "kafka:19092"]
    for name, port, req, lim, env, db in SERVICES:
        waits = infra_wait + (["redis:6379"] if any(e["name"] == "REDIS_HOST" for e in env) else []) + ["discovery-server:8761"]
        (OUT / f"{name}.yaml").write_text("# GENERATED by scripts/dev/gen_k8s.py - edit the generator, not this file.\n" + deployment(name, port, req, lim, env, wait_for=waits, db=db), encoding="utf-8")
    # Eureka
    (OUT / "discovery-server.yaml").write_text(
        "# GENERATED by scripts/dev/gen_k8s.py\n" + deployment("discovery-server", 8761, 200, 320, [], component="infrastructure", cpu_req="50m"), encoding="utf-8")
    # Gateway: management (health, prometheus) is on 8090 and is NOT exposed by the Service; only 8080 is.
    gw_env = [plain("EUREKA_ENABLED", "true"), plain("EUREKA_URL", EUREKA), plain("REDIS_HOST", "redis"), plain("REDIS_PORT", "6379"),
              plain("OTLP_TRACES_ENDPOINT", OTLP), secret("GRIDPULSE_JWT_SECRET"), secret("GRIDPULSE_OPERATOR_PASSWORD"), secret("GRIDPULSE_ADMIN_PASSWORD")]
    gw = deployment("api-gateway", 8080, 256, 384, gw_env, probe_port=8090, extra_ports=[{"name": "management", "containerPort": 8090}], component="edge",
                    wait_for=["redis:6379", "discovery-server:8761"], cpu_req="100m")
    gw = gw.replace('name: http\n      port: 8080', 'name: http\n      port: 8080')
    (OUT / "api-gateway.yaml").write_text("# GENERATED by scripts/dev/gen_k8s.py\n" + gw, encoding="utf-8")
    # Frontend (nginx): only static files, /api -> gateway; /prom and /sim are token-checked (auth_request) ; /prom points at the gateway unless the observability overlay patches it, /sim at the host-side control API (host.minikube.internal:8099).
    fe_env = [plain("GATEWAY_UPSTREAM", "api-gateway:8080"), plain("PROMETHEUS_UPSTREAM", "api-gateway:8080"), plain("SIM_UPSTREAM", "host.minikube.internal:8099")]
    fe = deployment("frontend", 80, 16, 64, fe_env, component="edge", cpu_req="10m", cpu_lim="500m", wait_for=["api-gateway:8080"])
    fe = fe.replace('path: /actuator/health/liveness', 'path: /').replace('path: /actuator/health/readiness', 'path: /')
    # the nginx image runs as root (port 80), so no dropped capabilities beyond what nginx needs
    sc = "          securityContext:\n            allowPrivilegeEscalation: false\n            capabilities:\n              drop:\n                - ALL\n"
    fe = fe.replace(sc, "")
    (OUT / "frontend.yaml").write_text("# GENERATED by scripts/dev/gen_k8s.py\n" + fe, encoding="utf-8")
    print("wrote", len(list(OUT.glob('*.yaml'))), "files to", OUT)


if __name__ == "__main__":
    main()
