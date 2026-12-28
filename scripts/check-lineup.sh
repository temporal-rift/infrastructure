#!/usr/bin/env bash
# Run deterministic first-round checks through the real participant APIs.
set -euo pipefail

cd "$(dirname "$0")/.."
source scripts/lib/simulation-bundle.sh
if [[ $# == 0 ]]; then
  echo "Usage: bash scripts/check-lineup.sh EPR [EPWA ...]" >&2
  exit 2
fi
for lineup in "$@"; do
  if [[ ! "$lineup" =~ ^E?P?R?W?A?$ || ${#lineup} -lt 3 ]]; then
    echo "Choose three to five distinct initials in EPRWA order." >&2
    exit 2
  fi
done
: "${GITHUB_TOKEN:?Set the package reader token for the service image builds}"
: "${MAVEN_SETTINGS:?Provide the Maven server settings used by the system E2E build}"
python="$(simulation_python)"
export SIMULATION_LANE=lineup JWT_ISSUER_URI=http://e2e-auth

# Unique project so teardown can only remove resources owned by this invocation.
project="lineup-$("$python" -c 'import uuid; print(uuid.uuid4().hex)')"
compose=(docker compose -p "$project" -f compose.yml -f src/test/resources/compose.e2e.yml -f src/test/resources/compose.lineup.yml)
mkdir -p target/lineups
if ! (set -o noclobber; printf '%s\n' "$project" > target/lineups/project); then
  echo "An existing lineup project needs attention. Check whether it is running before cleanup." >&2
  exit 1
fi
trap 'bash scripts/cleanup-lineup.sh "$?"' EXIT
trace=${LINEUP_TRACE:-independent}
export SIMULATION_CONFIG_REPO=target/lineups/fixture
export SIMULATION_CATALOG="$SIMULATION_CONFIG_REPO/future-events.yml"
mvn -B -ntp -Pe2e test-compile
"${compose[@]}" build
for lineup in "$@"; do
  "$python" scripts/lineup-fixture.py "$trace" "$lineup"
  export SIMULATION_EXPERIMENT="$lineup-$trace"
  printf '%s\n' "$lineup" > target/lineups/current
  SIMULATION_CASE="$("$python" -c 'import sys,uuid; print(uuid.uuid5(uuid.NAMESPACE_URL, "urn:temporal-rift:lineup:"+sys.argv[1]))' "$SIMULATION_EXPERIMENT")"
  export SIMULATION_CASE
  manifest="target/lineups/$lineup/manifest.json"
  bash scripts/write-simulation-manifest.sh "$manifest"
  "${compose[@]}" up -d --no-build --wait --wait-timeout 300
  mvn -B -ntp -Pe2e failsafe:integration-test failsafe:verify \
    -Dit.test=LineupIT "-Dlineup=$lineup" "-Dtrace=$trace" "-DmanifestDigest=$(simulation_file_digest "$manifest")"
  echo "Passed $trace settlement for $lineup"
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    cat "target/lineups/$lineup/result.md" >> "$GITHUB_STEP_SUMMARY"
  fi
  "${compose[@]}" down --volumes
done
