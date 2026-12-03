# Rubric demonstration guide (10-15 minutes)

Organised by the five evaluation criteria. Every command was executed against the Minikube deployment; the evidence column names the committed file that holds the real output. No secret appears here: credentials come from the git-ignored `.env` (`GRIDPULSE_ADMIN_PASSWORD`, `GRIDPULSE_OPERATOR_PASSWORD`). Status of each criterion and its evidence: [EVALUATION-RUBRIC](EVALUATION-RUBRIC.md).

## 0. Before the demo (5 min, once)
```bash
cp .env.example .env            # first time only; set real values (JWT secret >= 32 chars)
bash scripts/k8s-up.sh --build  # Docker Desktop must be running; stops (does not delete) Compose stacks; first start is slow on a loaded laptop
bash scripts/k8s-status.sh      # everything Running 1/1
# three terminals, kept open:
kubectl -n gridpulse port-forward svc/api-gateway 8080:8080
kubectl -n gridpulse port-forward svc/frontend 5173:80
kubectl -n gridpulse port-forward svc/kafka 9092:9092       # only needed for the simulator/real-flow test
set -a; . ./.env; set +a                                    # makes the demo credentials available to the shell
```
Close memory-heavy applications first: the cluster plus the images need about 4 GB of the Docker VM (the laptop here has 16 GB; Docker Desktop is set to 8 GB).

## 1. Deployment - 5 marks
```bash
minikube status                                  # host/kubelet/apiserver Running
kubectl get nodes -o wide                        # 1 node Ready, containerd
kubectl -n gridpulse get deployments             # 13 deployments, all 1/1
kubectl -n gridpulse get pods                    # all Running 1/1 (kafka-topics-init is Completed)
kubectl -n gridpulse get svc                     # all ClusterIP: nothing exposed outside the cluster
kubectl -n gridpulse get pvc                     # postgres-data, kafka-data Bound
python tests/k8s/smoke.py deployment             # 31 checks incl. Flyway, topics, Eureka, probes, limits
```
Then show the application through the gateway: open http://127.0.0.1:5173 (login screen), or `curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:8080/api/v1/vehicles` -> `401` (that is the security demo, section 5).
Expected: 13 Deployments Ready, 16 topics, Eureka lists 7 services + gateway UP. Evidence: `docs/progress/evidence/k8s/smoke-deployment-*.json`, `docs/final/DEPLOYMENT-VERIFICATION.md`.

## 2. Database per service - 4 marks
```bash
python tests/k8s/smoke.py database
kubectl -n gridpulse exec deploy/postgres -- psql -U postgres -c "\l" | grep _db      # 7 databases, owners gp_*
# the isolation proof in one line (the password is read inside the pod from its own environment):
kubectl -n gridpulse exec deploy/postgres -- sh -c 'PGPASSWORD="$GP_DB_PASSWORD" psql -h 127.0.0.1 -U gp_vehicle -d grid_db -c "select 1"'
```
Expected: the last command fails with `permission denied for database "grid_db"`; the smoke test shows 7 allowed / 42 refused, no shared tables, each database with its own Flyway history. Say: one PostgreSQL *server* hosting seven *databases* with seven roles is not a shared database: no role can open another service's database and no table exists in two of them ([ADR-0003](../decisions/0003-one-postgres-server-database-per-service.md)).
Evidence: `smoke-database-*.json`.

## 3. Cross-service communication - 4 marks
```bash
python tests/k8s/smoke.py communication
```
It creates a feeder, station, vehicle and session through the authenticated gateway and prints:
* **Synchronous REST - Allocation -> Grid Capacity:** the client counter for `POST /api/v1/reservations` in the allocation pod and the server counter in the grid pod both increase; the reservation is in Grid's database and Allocation's decision references it.
* **Asynchronous Kafka - Session -> Metering:** the `charging.started` outbox row (published), the record on `gridpulse.session.events.v1` with its `x-correlation-id` (= session id) and `traceparent` headers, and Metering's row in its own database after consuming it.

For the full 12-step workflow with schema validation of every event: `GRIDPULSE_RUNTIME=k8s REAL_FLOW_SCENARIO=real-flow-gateway.json python tests/integration/real_flow.py` (about 3 minutes; needs the Kafka port-forward). With the observability overlay: `python tests/integration/real_trace.py` prints one trace id and the services/spans (gateway -> Session -> Allocation -> Grid/Station -> Metering) and `kubectl -n gridpulse port-forward svc/grafana 3000:3000` shows it in Grafana.
Evidence: `smoke-communication-*.json`, `communication-detail-*.json`, `real-flow-20261124T175705Z.json`, `real-trace-*.json`.

## 4. Resilience - 4 marks
```bash
python tests/k8s/resilience.py          # about 5-8 minutes; prints a timestamped timeline
```
What the audience sees (also doable by hand):
```bash
kubectl -n gridpulse scale deploy/allocation-service --replicas=0          # take ONLY Allocation offline
# with a token (see section 5) these keep answering 200 while it is down:
curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/v1/vehicles
curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/v1/stations
curl -s                 -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/v1/allocations   # controlled 503 problem+json
kubectl -n gridpulse scale deploy/allocation-service --replicas=1          # restore; a request queued meanwhile is allocated by itself
```
Expected (measured): vehicles/stations/feeders/sessions/incidents 200 throughout; `/allocations` 503 `SERVICE_UNAVAILABLE`; a charging request submitted during the outage is accepted (202) and stays REQUESTED; after restore Allocation is Ready in about 70-100 s on this laptop, Eureka shows UP, and the queued session reaches CHARGING by itself; then INV-1..9 and R-1 are all PASS and there are no duplicate reservations or leaked claims. The script then **deletes one Pod** (`vehicle-service`) and shows the Deployment recreating it (self-healing is a different mechanism from the deliberate scale-to-zero above).
Recovery if a demo step goes wrong: `kubectl -n gridpulse scale deploy/allocation-service --replicas=1` (the script also does this in a `finally`).
Evidence: `resilience-20261124T175613Z.json` (30/30). Honest limits: one replica per service, so the Vehicle API itself is unavailable while its single Pod restarts (about 40-100 s here); the gateway answers 502/503 problem+json in that window, not a hang.

## 5. Security at the gateway - 3 marks
```bash
curl -i http://127.0.0.1:8080/api/v1/vehicles                                          # 401 UNAUTHENTICATED, WWW-Authenticate: Bearer
TOKEN=$(curl -s http://127.0.0.1:8080/api/v1/auth/login -H 'Content-Type: application/json' \
  -d "{\"username\":\"operator\",\"password\":\"$GRIDPULSE_OPERATOR_PASSWORD\"}" | python -c "import sys,json;print(json.load(sys.stdin)['accessToken'])")
curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/v1/vehicles     # 200
curl -i                              -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/v1/dlq                 # 403 FORBIDDEN (OPERATOR on an admin route)
python tests/k8s/smoke.py security   # 12 checks: also tampered signature, malformed token, header spoofing, no NodePort/Ingress
```
Expected: 401 without token; 200 with a valid token; 403 for the operator on an administrative endpoint; with the ADMIN account (`GRIDPULSE_ADMIN_PASSWORD`) the same `/dlq` call returns 200. In the browser: http://127.0.0.1:5173 shows the login page; after sign-in the control center works; **Log out** returns to login; an expired session shows "Your session has expired".
Show the code in two minutes: `infrastructure/api-gateway/.../security/SecurityConfig.java` (route rules, JWT decoder with issuer/audience/expiry), `AuthController.java` (BCrypt login), `StripHeadersFilter.java`. Tests: `GatewayAuthTest` (12 cases). Decision: [ADR-0020](../decisions/0020-gateway-jwt-authentication-and-kubernetes-deployment.md).
Evidence: `smoke-security-*.json`, `docs/final/EVALUATION-RUBRIC.md`.

## 6. Shutdown
```bash
bash scripts/k8s-down.sh         # scales to 0 and stops Minikube; data volumes are kept
bash scripts/k8s-down.sh --delete   # deletes the gridpulse namespace (and its data)
```
Docker Compose remains available as the alternative deployment (`bash scripts/compose-up.sh full`).
