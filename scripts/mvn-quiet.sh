#!/usr/bin/env bash
# Runs the Maven wrapper for ONE module, logs everything to .run/logs/mvn-<module>.log and prints only the result lines
# (the Kafka client config dump makes raw output unreadable).
#   scripts/mvn-quiet.sh services/station-service verify
#   scripts/mvn-quiet.sh libs/gridpulse-platform install -DskipTests
# NOTE (Windows): a running service holds its jar open, so `package`/`verify` fails at the repackage step. Run scripts/p2-down.sh first.
cd "$(dirname "$0")/.." || exit 1
mod="$1"; shift
mkdir -p .run/logs; log=".run/logs/mvn-$(basename "$mod").log"
./mvnw -B -f "$mod/pom.xml" "$@" > "$log" 2>&1; rc=$?
grep -E "^\[(INFO|ERROR|WARNING)\] (Tests run:|BUILD|Running |.*(FAIL|COMPILATION))|^\[ERROR\] .*(\.java|Tests|test)|APPLICATION FAILED|^Description:|^Action:" "$log" | grep -v oauthbearer | head -60
echo "exit=$rc  (full log: $log)"
exit $rc
