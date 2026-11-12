# Experiment Results Template and Shared Definitions

## 1. Rules
1. Results are **recorded, never invented**. A report without raw data references is invalid.
2. Every run records the environment (§3) and the commit SHA; every experiment runs **3 times** and reports the spread.
3. Targets in the experiment pages are hypotheses; reports state whether each was confirmed, refuted or inconclusive.
4. Failures and surprises are findings, not embarrassments.

## 2. Service-level objectives used by the experiments
(Preliminary; adjust by ADR after Experiment 1 if clearly unrealistic.)

| SLO | Definition | Preliminary target |
|---|---|---|
| S1 intake latency | `POST /sessions` p95 via gateway | < 300 ms |
| S2 intake errors | HTTP 5xx + timeouts / total | < 1 % |
| S3 time-to-charging | request -> status CHARGING, p95, for requests that are allocated | < 5 s |
| S4 safety | invariant violations | 0 |
| S5 event timeliness | `gridpulse_event_processing_seconds` p95 | < 2 s |
| S6 recovery | return to steady state after fault | < 120 s |

## 3. Environment record (`meta.json`)
```json
{
  "experiment": "exp1-load", "runId": "<uuid>", "run": 1, "startedAt": "<UTC>", "finishedAt": "<UTC>",
  "gitSha": "<sha>", "dirty": false,
  "machine": { "cpu": "<model, cores>", "ramGb": 16, "os": "<...>", "docker": "<version>", "power": "plugged-in" },
  "jvm": { "version": "<...>", "xmx": "384m" },
  "images": { "postgres": "17.11-alpine", "kafka": "apache/kafka:4.2.2" },
  "scenario": { "file": "<path>", "seed": 42, "speed": 60, "sha256": "<hash>" },
  "preconditions": { "cleanState": true, "warmupSec": 60, "notes": "" }
}
```

## 4. Result directory layout
`docs/experiments/results/<exp>/<UTC>-run<N>/` containing `meta.json`, tool summaries (`k6-summary.json`, `summary.json` from the simulator, `timeline.json` from chaos), `metrics/*.json` (Prometheus exports), `grafana/*.png`, `checkers.json`, `report.md` (this template filled in). Large raw files: git-ignored `tests/*/results/raw/`, referenced by path and SHA-256 in `report.md`.

## 5. Report template (`report.md`)

```markdown
# <Experiment name> - run <N> (<date>)
## Summary (3-5 lines): what was done, the headline number(s), pass/fail per hypothesis
## Setup: environment record link, scenario/workload, deviations from the plan
## Results
| Metric | Run 1 | Run 2 | Run 3 | Median | Target | Verdict |
|---|---|---|---|---|---|---|
## Timeline (annotated events, link to Grafana screenshots)
## Invariant check results (INV-1..9) and reconciliation findings
## Findings (bugs, bottlenecks, surprises) with links to issues/commits
## Hypotheses: H1 confirmed/refuted/inconclusive because ...
## Limitations (laptop noise, simplifications, what this does NOT show)
## Reproduce: exact commands, seed, commit SHA
## Raw data locations
```

## 6. Aggregate report
After all six experiments, `docs/experiments/results/SUMMARY.md` lists each hypothesis, the verdict, the evidence link, and the follow-up changes made to the system or the documents.

## 7. Result registry
_No experiments have been run. Nothing in this repository reports measured performance yet._
