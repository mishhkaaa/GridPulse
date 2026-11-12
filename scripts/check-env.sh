#!/usr/bin/env bash
# Report which required tools are installed and their versions. Does not modify anything.
for c in "java -version" "mvn -v" "node -v" "npm -v" "python --version" "docker --version" "docker compose version" "git --version" "k6 version"; do
  bin="${c%% *}"
  if command -v "$bin" >/dev/null 2>&1; then printf '%-24s %s\n' "$bin" "$($c 2>&1 | head -1)"; else printf '%-24s %s\n' "$bin" "NOT INSTALLED"; fi
done
docker info >/dev/null 2>&1 && echo "docker daemon           running" || echo "docker daemon           NOT RUNNING"
echo "Required: JDK 21 (build target), Maven 3.9+, Node 20+, Python 3.11+, Docker with Compose v2, k6 (experiments only)."
