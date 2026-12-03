# CI verification

**Status: NOT VERIFIED on GitHub.** The repository is private; there is no GitHub CLI in this environment and no token was used or extracted, so no workflow run result could be read. A push is not evidence that CI passed. Workflow: `.github/workflows/ci.yml` (triggers: pull requests, pushes to `main` and `feature/**`; `permissions: contents: read`).

## What was verified locally (the equivalent of each job)
| Job | Local equivalent executed | Result |
|---|---|---|
| contracts-and-infra | `python scripts/validate-contracts.py`; `python scripts/dev/gen_dashboards.py` + no drift; `docker compose --env-file .env.example ... --profile infra --profile obs --profile apps --profile edge config -q`; `bash -n` of every script | PASS (contracts + links OK; compose config valid) |
| java | per-module `bash scripts/mvn-quiet.sh <module> test` (Testcontainers) | PASS per module (Grid 13, Session 49, Allocation 25, Station 17, others as in the report); the single root `./mvnw -B verify` was **not run** here |
| python | the same pytest paths | PASS (simulator, control API, soak, checks) |
| frontend | `npm ci`-equivalent install, `npm run lint`, `typecheck`, `npm test`, `npm run build`, `npm audit --omit=dev --audit-level=high` | PASS: 23 tests; audit gate exit 0 after the fix below |
| docker-images | the 10 images were built by `iso-env.sh up --build` | PASS |
| kubernetes-manifests (new) | `python scripts/dev/gen_k8s.py` + no drift; `kubectl kustomize` of base and observability overlay (executed locally); `kubeconform` and the secret/NodePort greps are **only in the workflow, not run locally** | PARTIAL (render PASS locally; kubeconform NOT RUN) |
| dependency-review | n/a (needs the GitHub dependency graph) | NOT RUN |

## CI defects found by running the steps locally
| Defect | Fix |
|---|---|
| `npm audit --omit=dev --audit-level=high` would have **failed the frontend job**: 3 high-severity advisories in `react-router-dom` 6.28.0 / `@remix-run/router` (open redirects) | upgraded to 6.30.6 (same major); gate now exits 0. Two **moderate** advisories remain (fix requires the v7 breaking upgrade); they concern open redirects via `<Link>`/`useNavigate` with attacker-controlled targets and SSR hydration, neither of which the app uses (all links are static, no SSR). Accepted and recorded in [KNOWN-LIMITATIONS](KNOWN-LIMITATIONS.md). |
| `mvnw` was committed without the executable bit (would fail on Linux runners) | mode fixed to 100755 and `mvnw text eol=lf` pinned (previous sprint) |

## Workflow review
Least privilege: workflow-level `contents: read`; no secrets used; artifacts: surefire reports (7 days). Testcontainers: ubuntu runners provide Docker. Caches: Maven, pip and npm via the setup actions. Risks I could not test: Testcontainers memory on a hosted runner, the 45-minute Java timeout, the image-build job's Docker layer size.

## To verify (next step, needs repository access)
Push (done) -> open the Actions tab for the branch commit -> record per job: status, run URL, test summary, artifacts; fix any failure and repeat. Until then the acceptance matrix keeps CI as NOT VERIFIED.

## Pre-merge update (2026-12-03)
A newly published high-severity advisory (react-router ReDoS, fixed only in 7.x) made `npm audit --omit=dev --audit-level=high` exit 1 again; `react-router-dom` was upgraded to 7.18.7 (exit 0, 0 vulnerabilities; tests 29/29, lint, typecheck, build pass). GitHub Actions itself is still **NOT VERIFIED**: the pull request is the first run of the workflow, including the new `kubernetes-manifests` job.
