#!/usr/bin/env bash
# Reset one consumer group's offsets; Kafka refuses resets while the group is active.
set -euo pipefail
usage() { echo 'Usage: kafka-reset-offsets.sh GROUP TOPIC earliest|latest [--execute] [--allow-service-group]' >&2; exit 2; }
[ "$#" -ge 3 ] || usage
group=$1; topic=$2; target=$3; shift 3
case "$group" in ''|*[!a-zA-Z0-9._-]*) usage;; esac
case "$topic" in ''|*[!a-zA-Z0-9._-]*) usage;; esac
case "$target" in earliest|latest) ;; *) usage;; esac
mode=--dry-run; allow=0
for arg in "$@"; do
  case "$arg" in --execute) mode=--execute;; --allow-service-group) allow=1;; *) usage;; esac
done
case "$group" in
  station-service|metering-service|incident-recovery-service|vehicle-service|allocation-service|charging-session-service|grid-capacity-service)
    if [ "$allow" != 1 ]; then echo "Refusing protected service group: $group (requires --allow-service-group)" >&2; exit 2; fi;;
esac
export MSYS_NO_PATHCONV=1
exec docker exec ${GRIDPULSE_PROJECT:-gridpulse}-kafka-1 /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:19092 --group "$group" --topic "$topic" --reset-offsets "--to-$target" "$mode"
