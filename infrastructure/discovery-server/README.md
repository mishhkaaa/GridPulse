# Discovery Server (Eureka)

**Status: implemented and verified on the real stack.** `spring-cloud-starter-netflix-eureka-server`, port **8761**, single node. Self-preservation is **off** and eviction runs every 5 s so a crashed service leaves the registry quickly (needed by the chaos/recovery experiments; not suitable for a multi-node production registry). Services register as their `spring.application.name` with their **IP** (`prefer-ip-address: true`; registering the machine host name made Person 2's services unreachable from the gateway) when `EUREKA_ENABLED=true`.

Start: `bash scripts/stack-up.sh --fast --gateway`. Dashboard: http://localhost:8761. Verified by `tests/integration/real_gateway.py` (all 7 services + gateway UP).

Note: the services' own service-to-service calls (Allocation -> Grid/Station, Session -> Grid) still use explicit URLs (`GRID_URL`, ...) rather than `lb://`; this is deliberate (fewer moving parts on the consistency-critical path) and is documented as the explicit fallback.
