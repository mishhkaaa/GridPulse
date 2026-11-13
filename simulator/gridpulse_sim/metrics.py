"""Prometheus text exposition for a running simulation (default port 9108): request rate/errors, telemetry rate/errors, sessions requested.

Counters are read from the live Runner/Api/Producer objects at scrape time, so there is no second source of truth. No dependency beyond the
standard library. Grafana panels: infrastructure/observability/grafana/dashboards/gp-resilience-chaos.json.
"""
from __future__ import annotations

import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def render(runner) -> str:
    m = runner.api.metrics
    lines = [
        "# HELP gridpulse_sim_http_requests_total HTTP requests issued by the simulator, by status (0 = transport error)",
        "# TYPE gridpulse_sim_http_requests_total counter",
    ]
    for status, n in sorted(m.status_counts.items()):
        lines.append(f'gridpulse_sim_http_requests_total{{status="{status}"}} {n}')
    c = runner.counts
    lines += [
        "# TYPE gridpulse_sim_http_errors_total counter", f"gridpulse_sim_http_errors_total {m.errors}",
        "# TYPE gridpulse_sim_telemetry_readings_total counter", f"gridpulse_sim_telemetry_readings_total {c['telemetryReadingsSent']}",
        "# TYPE gridpulse_sim_telemetry_errors_total counter", f"gridpulse_sim_telemetry_errors_total {getattr(runner.producer, 'errors', 0)}",
        "# TYPE gridpulse_sim_sessions_requested_total counter", f"gridpulse_sim_sessions_requested_total {c['sessionsRequested']}",
        "# TYPE gridpulse_sim_faults_injected_total counter", f"gridpulse_sim_faults_injected_total {c['faultsInjected']}",
        "# TYPE gridpulse_sim_active_sessions gauge", f"gridpulse_sim_active_sessions {sum(1 for s in list(runner.sessions.values()) if not s.terminal)}",
        "# TYPE gridpulse_sim_http_latency_p95_ms gauge", f"gridpulse_sim_http_latency_p95_ms {m.percentile(95)}",
    ]
    return "\n".join(lines) + "\n"


def serve(runner, port: int = 9108) -> ThreadingHTTPServer:
    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):  # silence
            pass

        def do_GET(self):
            body = render(runner).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; version=0.0.4")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    class Exclusive(ThreadingHTTPServer):
        allow_reuse_address = False  # never share a port silently (Windows allows it)

    srv = Exclusive(("0.0.0.0", port), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
