# ADR-0020: Gateway JWT authentication and Kubernetes (Minikube) deployment

- Status: **Accepted** (2026-11-24). **Supersedes [ADR-0011](0011-no-authentication-in-mvp.md)** (no authentication in the MVP). ADR-0011 stays in the repository as history.
- Trigger: the official microservices-lab evaluation rubric requires (a) deployment on Minikube and (b) authentication checked at the gateway. Both were out of scope in the earlier plan; they are now mandatory.

## Context
ADR-0011 listed "static API key or JWT at the gateway" as the cheap path and deliberately left the system open. The rubric makes authentication at the gateway a graded requirement, and Minikube makes "business services are only reachable through the gateway" a deployment property instead of a convention.

## Decision
### Authentication (gateway only)
1. **The API gateway is the only component that authenticates.** It implements Spring Security (WebFlux) with the OAuth2 resource-server JWT support. No new service, no Keycloak/OIDC provider, no database table for users.
2. **Login:** `POST /api/v1/auth/login` `{username, password}` returns `{accessToken, tokenType: Bearer, expiresInSec, username, roles}`. Accounts are provisioned from the environment: `GRIDPULSE_OPERATOR_USER/PASSWORD` and `GRIDPULSE_ADMIN_USER/PASSWORD` (or `..._PASSWORD_HASH` with a ready BCrypt hash). The clear-text value is hashed with **BCrypt** in memory at startup, compared only through BCrypt (an unknown user is compared against a dummy hash, so both failures answer the same 401 `INVALID_CREDENTIALS` in comparable time). An account with neither password nor hash is disabled.
3. **Token:** JWT signed **HS256** with `GRIDPULSE_JWT_SECRET` (at least 32 bytes, mandatory: the gateway refuses to start without it). Claims: `iss` (`gridpulse-gateway`), `aud` (`gridpulse-api`), `sub`, `roles`, `iat`, `exp` (default 30 min, `GRIDPULSE_JWT_TTL`), `jti`. Validation at the gateway on every request: signature, algorithm, `exp` (zero clock skew), `iss`, `aud`.
4. **Roles:** `OPERATOR` (all business routes) and `ADMIN` (also operational and fault-injection endpoints: `/dlq`, `/replays`, `/reconciliation`, station offline/online, charger fault/recover, incident resolve, `PUT /feeders/*/capacity`). The admin account carries both roles. The legacy `X-Admin-Token` header is removed.
5. **Responses:** `401 UNAUTHENTICATED` (missing/malformed/invalid/expired token, with `WWW-Authenticate: Bearer`) and `403 FORBIDDEN` (valid token, insufficient role), both RFC 9457 problem+json with the `X-Correlation-Id`. Public: `POST /api/v1/auth/login` and CORS preflight only. Gateway health lives on the management port (8090), which is not routed and not exposed by the Kubernetes Service.
6. **Headers:** `Authorization` is removed before proxying (`RemoveRequestHeader`), and client-supplied `X-User*`, `X-Auth*`, `X-Roles`, `X-Admin-Token` are stripped before anything else. Business services never see credentials and never trust identity headers. `X-Correlation-Id` (kept if a UUID, else generated, also on 401/403/login answers) and `traceparent` pass through unchanged.
7. **Frontend:** a login page; the token is kept in `sessionStorage` (cleared when the tab closes) and sent as a bearer header; a 401 or reaching `exp` ends the session and shows "session expired". The nginx proxy protects its two non-gateway paths (`/prom`, `/sim`) with `auth_request` against the gateway (`/api/v1/auth/verify`, `/verify-admin`).
8. **Tools:** simulator, load/soak/chaos/integration scripts use `GatewayAuth` (login with credentials from the environment, renew before expiry). Direct service ports stay unauthenticated by design: they exist only for host-process development and are not part of the Kubernetes deployment.

### Trust boundary (why services do not authenticate)
Business services trust the network position: in Kubernetes every service is a `ClusterIP` Service (no NodePort/LoadBalancer/Ingress); only the gateway and the frontend are reached, through `kubectl port-forward`. NetworkPolicies restrict ingress to GridPulse pods as defence in depth. They are enforced only if the cluster CNI enforces them (checked and reported by the smoke test, not assumed). Service-to-service calls and Kafka remain plain, unauthenticated, inside the cluster (assumption A-8).

### Deployment on Kubernetes
Plain manifests, generated for the repetitive parts (`scripts/dev/gen_k8s.py`) and applied with kustomize (`infrastructure/kubernetes/`), namespace `gridpulse`. Images are built into Minikube's Docker daemon from the existing Dockerfiles. PostgreSQL and Kafka have PVCs; Redis is ephemeral. Secrets are created from the git-ignored `.env` by `scripts/k8s-up.sh`, never stored in manifests. Docker Compose remains a supported alternative deployment.

## Alternatives considered
- **Keycloak / external OIDC:** correct for production, 700+ MB RAM, unnecessary for two accounts; rejected for the 16 GB laptop.
- **Authentication in each service:** duplicates logic and requires touching all seven services; rejected (the rubric asks for checking at the gateway).
- **Asymmetric (RS256) keys:** better when third parties verify tokens; here only the gateway signs and verifies, so a single HS256 secret is sufficient.
- **A user table:** adds a data store to the gateway for two development accounts.
- **Helm:** another tool to install; kustomize ships with kubectl.

## Consequences
- Every client (UI, simulator, scripts) must log in; documented in the README and `.env.example`. **Pre-authentication performance numbers are not the authenticated-stack numbers** (see PERFORMANCE-RESULTS).
- Tokens cannot be revoked before `exp` (30 min) without rotating the signing secret. Accepted.
- The login endpoint has no lockout/rate limit beyond the gateway's global limiter on proxied routes; brute force is slowed only by BCrypt cost 10. Recorded in KNOWN-LIMITATIONS.
- HS256 means the signing secret exists in the gateway only; rotating it invalidates all tokens.
- Contracts: `docs/contracts/openapi/gateway-auth.yaml` describes login/verify and the 401/403 behaviour for every gateway route.
