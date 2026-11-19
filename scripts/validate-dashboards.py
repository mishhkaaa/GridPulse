#!/usr/bin/env python3
"""Runs every PromQL expression of every provisioned Grafana dashboard against a live Prometheus.

    python scripts/validate-dashboards.py [--prometheus http://localhost:9090] [--strict]

Classification per expression: DATA (returned series), EMPTY (valid query, no series yet: acceptable only for metrics that are registered lazily,
the report lists them for review), ERROR (Prometheus rejected the query). Exit 1 on any ERROR, and with --strict also on any EMPTY.
Writes docs/progress/evidence/dashboards-validation-<UTC>.json. Also checks that dashboards are provisioned in Grafana when it is reachable.
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DASH = ROOT / "infrastructure/observability/grafana/dashboards"


def get(url: str, auth: str | None = None):
    req = urllib.request.Request(url)
    if auth:
        import base64
        req.add_header("Authorization", "Basic " + base64.b64encode(auth.encode()).decode())
    return json.load(urllib.request.urlopen(req, timeout=30))


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--prometheus", default="http://localhost:9090")
    ap.add_argument("--grafana", default="http://localhost:3000")
    ap.add_argument("--grafana-auth", default=None, help="user:password (default: skip the Grafana provisioning check)")
    ap.add_argument("--strict", action="store_true")
    a = ap.parse_args()
    rows, errors, empty = [], 0, 0
    for f in sorted(DASH.glob("*.json")):
        d = json.loads(f.read_text(encoding="utf-8"))
        for p in d.get("panels", []):
            for t in p.get("targets", []):
                expr = t.get("expr")
                if not expr:
                    continue
                try:
                    r = get(f"{a.prometheus}/api/v1/query?query={urllib.parse.quote(expr)}")
                    n = len(r["data"]["result"])
                    status = "DATA" if n else "EMPTY"
                    detail = f"{n} series"
                except Exception as e:  # noqa: BLE001
                    status, detail = "ERROR", str(e)[:200]
                errors += status == "ERROR"
                empty += status == "EMPTY"
                rows.append({"dashboard": d["uid"], "panel": p["title"], "expr": expr, "status": status, "detail": detail})
    for r in rows:
        if r["status"] != "DATA":
            print(f"[{r['status']:5}] {r['dashboard']} / {r['panel']}: {r['expr'][:110]} ({r['detail']})")
    grafana = None
    if a.grafana_auth:
        try:
            found = get(f"{a.grafana}/api/search?type=dash-db", a.grafana_auth)
            uids = {x["uid"] for x in found}
            want = {json.loads(f.read_text(encoding="utf-8"))["uid"] for f in DASH.glob("*.json")}
            grafana = {"provisioned": sorted(uids & want), "missing": sorted(want - uids)}
            print("grafana provisioned:", grafana)
            errors += len(grafana["missing"])
        except Exception as e:  # noqa: BLE001
            grafana = {"error": str(e)[:200]}
            errors += 1
            print("grafana check failed:", e)
    total = len(rows)
    print(f"\n{total} expressions: {total - errors - empty} DATA, {empty} EMPTY, {errors} ERROR")
    out = ROOT / "docs/progress/evidence" / f"dashboards-validation-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}.json"
    out.write_text(json.dumps({"summary": {"total": total, "data": total - errors - empty, "empty": empty, "error": errors}, "grafana": grafana, "expressions": rows}, indent=2), encoding="utf-8")
    print("evidence:", out)
    return 1 if errors or (a.strict and empty) else 0


if __name__ == "__main__":
    sys.exit(main())
