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
  current=target/lineups/current
  if read -r lineup 2>/dev/null < "$current" && [[ "$lineup" =~ ^E?P?R?W?A?$ && ${#lineup} -ge 3 ]]; then
    printf '%s\n' "$lineup" > "$out/current" || true
    manifest="target/lineups/$lineup/manifest.json"
    if [[ "$manifest" -nt "$current" ]]; then
      cp "$manifest" "$out/" || true
    fi
    for report in target/failsafe-reports/*LineupIT.txt; do
      [[ "$report" -nt "$current" ]] || continue
      # Preserve report structure, never assertion values, response bodies or exception messages.
      awk '
        /^-+$|^$|^Test set: [[:alnum:]_.]+$/ { print; next }
        match($0, /^Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+/) {
          print substr($0, 1, RLENGTH); next
        }
        /^io[.]github[.]temporalrift[.][[:alnum:]_.]+ / { print $1; next }
        /^[[:space:]]+at [[:alnum:]_.$]+[(][[:alnum:]_.$]+:[0-9]+[)]$/ { print; next }
        match($0, /^[[:alnum:]_.]+(Exception|Error):/) { print substr($0, 1, RLENGTH), "[redacted]"; next }
        { print "[redacted]" }
      ' "$report" > "$out/LineupIT.txt" || true
    done
  fi
  "${compose[@]}" ps --all > "$out/compose-ps.txt" 2>&1 || true
  # Retain service and error types without exporting private events or HTTP bodies.
  for service in game-service timeline-service read-service kafka kafka-topics config-server; do
    "${compose[@]}" logs --no-color --tail 2000 "$service" 2>/dev/null |
      grep -oE '[a-zA-Z0-9_.]+(Exception|Error)|[A-Z_]+_FAILED' |
      sort | uniq -c > "$out/$service-errors.txt" || true
  done
fi
"${compose[@]}" down --volumes --rmi local
rm -f "$marker" target/lineups/current
