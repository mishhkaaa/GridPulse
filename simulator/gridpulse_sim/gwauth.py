"""Bearer-token authentication for GridPulse test and experiment tools (ADR-0020).

    http = httpx.Client(auth=GatewayAuth())

Requests to the gateway (default http://127.0.0.1:8080, env GRIDPULSE_GATEWAY_URL) under /api/v1/ get `Authorization: Bearer <jwt>`; the token is
obtained once with POST /api/v1/auth/login (account from the environment: GRIDPULSE_CLIENT_USER / GRIDPULSE_CLIENT_PASSWORD, falling back to
GRIDPULSE_ADMIN_USER / GRIDPULSE_ADMIN_PASSWORD) and renewed shortly before it expires or after a 401. Requests to other hosts/ports (direct
service ports, Prometheus, Tempo) are untouched. The token and the password are never printed or written anywhere.
"""
from __future__ import annotations

import os
import threading
import time
from urllib.parse import urlparse

import httpx

GATEWAY_URL = os.environ.get("GRIDPULSE_GATEWAY_URL", "http://127.0.0.1:8080").rstrip("/")


class AuthConfigError(RuntimeError):
    pass


class GatewayAuth(httpx.Auth):
    requires_response_body = False

    def __init__(self, gateway_url: str | None = None, username: str | None = None, password: str | None = None):
        self.gateway = (gateway_url or os.environ.get("GRIDPULSE_GATEWAY_URL") or GATEWAY_URL).rstrip("/")
        g = urlparse(self.gateway)
        self._host, self._port = g.hostname, g.port or (443 if g.scheme == "https" else 80)
        self.username = username or os.environ.get("GRIDPULSE_CLIENT_USER") or os.environ.get("GRIDPULSE_ADMIN_USER", "admin")
        self._password = password or os.environ.get("GRIDPULSE_CLIENT_PASSWORD") or os.environ.get("GRIDPULSE_ADMIN_PASSWORD", "")
        self._token: str | None = None
        self._expires = 0.0
        self._lock = threading.Lock()

    def _applies(self, request: httpx.Request) -> bool:
        return request.url.host == self._host and (request.url.port or 80) == self._port and request.url.path.startswith("/api/v1/") \
            and request.url.path != "/api/v1/auth/login"

    def token(self, force: bool = False) -> str:
        with self._lock:
            if force or not self._token or time.time() > self._expires - 30:
                if not self._password:
                    raise AuthConfigError("set GRIDPULSE_ADMIN_PASSWORD (or GRIDPULSE_CLIENT_PASSWORD) to authenticate against the gateway")
                r = httpx.post(self.gateway + "/api/v1/auth/login", json={"username": self.username, "password": self._password}, timeout=15)
                if r.status_code != 200:
                    raise AuthConfigError(f"gateway login failed: HTTP {r.status_code}")
                body = r.json()
                self._token = body["accessToken"]
                self._expires = time.time() + float(body.get("expiresInSec", 600))
            return self._token  # type: ignore[return-value]

    def sync_auth_flow(self, request: httpx.Request):
        if not self._applies(request):
            yield request
            return
        request.headers["Authorization"] = f"Bearer {self.token()}"
        response = yield request
        if response.status_code == 401:
            request.headers["Authorization"] = f"Bearer {self.token(force=True)}"
            yield request

    async def async_auth_flow(self, request: httpx.Request):
        if not self._applies(request):
            yield request
            return
        request.headers["Authorization"] = f"Bearer {self.token()}"   # a rare blocking login (once per token lifetime)
        response = yield request
        if response.status_code == 401:
            request.headers["Authorization"] = f"Bearer {self.token(force=True)}"
            yield request
