# AGENTS.md

Instructions for any AI coding agent working in this repository (Codex, Claude Code, others).

1. **Start with [docs/progress/CODEX-HANDOFF.md](docs/progress/CODEX-HANDOFF.md)** - exact current state, rules from the user, environment traps, and the ordered TODO list for Person 2's remaining work.
2. Then read [CLAUDE.md](CLAUDE.md) (project rules, invariants, ownership) - it applies to every agent.
3. Hard rules: no co-author trailers; commit and push regularly to `dev/person2` only; never modify Person 1's services; never claim tests passed unless you ran them; chaos/destructive actions only through `tests/chaos/chaos.py` against the isolated local stack; never touch other projects' containers or processes on the machine.
