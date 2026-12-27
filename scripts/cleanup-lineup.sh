#!/usr/bin/env bash
# Also runs as an independent workflow step if the test shell was interrupted.
set -euo pipefail
cd "$(dirname "$0")/.."
marker=target/lineups/project
[[ -f "$marker" ]] || exit 0
read -r project < "$marker"
if [[ ! "$project" =~ ^lineup-[0-9a-f]{32}$ ]]; then
  echo "Invalid lineup project identifier. Refusing cleanup." >&2
  exit 1
fi
compose=(docker compose -p "$project" -f compose.yml -f src/test/resources/compose.e2e.yml -f src/test/resources/compose.lineup.yml)
if [[ "${1:-1}" != 0 ]]; then
  out=target/lineups/diagnostics
  mkdir -p "$out" || true
  cp target/lineups/current "$out/" 2>/dev/null || true
  "${compose[@]}" ps --all > "$out/compose-ps.txt" 2>&1 || true
  # Retain service and error types without exporting private events or HTTP bodies.
  for service in game-service timeline-service read-service kafka kafka-topics config-server; do
    "${compose[@]}" logs --no-color --tail 2000 "$service" 2>/dev/null |
      grep -oE '[a-zA-Z0-9_.]+(Exception|Error)|[A-Z_]+_FAILED' |
      sort | uniq -c > "$out/$service-errors.txt" || true
  done
  grep -hE '^Tests run:|^[[:space:]]+at io\.github\.temporalrift\.systemtest\.' \
    target/failsafe-reports/*LineupIT.txt > "$out/result.txt" 2>/dev/null || true
fi
"${compose[@]}" down --volumes --rmi local
rm -f "$marker" target/lineups/current
