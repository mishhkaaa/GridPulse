#!/usr/bin/env bash
# Creates every topic in topics.tsv (idempotent: --if-not-exists). Runs inside the kafka-init container.
# Usage: create-topics.sh <bootstrap-server> <topics.tsv>
set -euo pipefail
BOOTSTRAP="${1:-kafka:19092}"
FILE="${2:-/config/topics.tsv}"
KT=/opt/kafka/bin/kafka-topics.sh

# Wait until the broker answers (compose healthcheck already gates this; belt and braces).
for i in $(seq 1 30); do
  "$KT" --bootstrap-server "$BOOTSTRAP" --list >/dev/null 2>&1 && break
  echo "waiting for kafka ($i/30)..."; sleep 2
done

grep -v '^\s*#' "$FILE" | grep -v '^\s*$' | while IFS=$'\t' read -r name partitions retention; do
  echo "ensuring topic $name (partitions=$partitions retention.ms=$retention)"
  "$KT" --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
        --topic "$name" --partitions "$partitions" --replication-factor 1 \
        --config "retention.ms=$retention" --config min.insync.replicas=1
done
echo "topics:"; "$KT" --bootstrap-server "$BOOTSTRAP" --list
