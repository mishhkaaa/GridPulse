# API Gateway

**Status: implemented and verified on the real stack** (Spring Cloud Gateway WebFlux, Boot 4.0.9 / Cloud 2025.1.4). Port **8080**; actuator (health, prometheus) on the separate management port **8090**, never on the public port.

- **Routes** = the "Gateway prefix(es)" column of [api-catalog](../../docs/contracts/api-catalog.md), each `lb://<service>` through Eureka; override a route with a direct URL via `GATEWAY_URI_VEHICLE|STATION|GRID|ALLOCATION|SESSION|METERING|INCIDENT` (documented local fallback, also used by the tests).
- **Correlation:** `X-Correlation-Id` (client UUID kept, else generated) is forwarded to the service and echoed on the response. Charging-workflow *events* use the session id as correlation id (see [CP notes](../../docs/contracts/proposals/CP-1-CP-2.md) / event catalog).
- **Resilience:** per-route Resilience4j circuit breaker + 20 s HTTP response timeout; every failure becomes a controlled RFC 9457 problem+json (`SERVICE_UNAVAILABLE` 503, `GATEWAY_TIMEOUT` 504, `NOT_FOUND`, ...). No automatic retries (a retried POST could duplicate effects; clients use `Idempotency-Key`).
- **Rate limiting:** Redis token bucket per client address (default 200 req/s, burst 400: `GATEWAY_RATE_REPLENISH`, `GATEWAY_RATE_BURST`); fails open if Redis is down. `X-RateLimit-*` headers are returned.
- **Security:** only documented prefixes are routed. Operator endpoints (`/api/v1/dlq`, `/replays`, `/reconciliation`) need `X-Admin-Token` equal to `GATEWAY_ADMIN_TOKEN`; with no token configured they answer 403.
- **Observability:** Prometheus (`/actuator/prometheus` on :8090, `spring_cloud_gateway_requests_seconds*`), OTLP traces (`OTLP_TRACES_ENDPOINT`).
- **Tests:** `GatewayRoutingTest` (4, local backends) and `tests/integration/real_gateway.py [--outage]` (real stack).
- **Start:** `bash scripts/stack-up.sh --fast --gateway` (also starts Eureka).
