#!/usr/bin/env bash
set -euo pipefail

check="$(dirname "$0")/verify-timeline-readers.sh"
function kafka-acls.sh {
  [[ "$*" == *"--list --topic timeline.events --resource-pattern-type match" ]] || return 1
  printf '%s\n' "$listing"
}
export -f kafka-acls.sh
export listing
header='Current ACLs for resource `ResourcePattern(resourceType=TOPIC, name=timeline.events, patternType=LITERAL)`:'
reader() {
  echo "(principal=User:$1, host=*, operation=READ, permissionType=ALLOW)"
}
denied() {
  if bash "$check" broker config "$@" 2>/dev/null; then
    echo "Expected the reader check to reject unexpected permissions" >&2
    exit 1
  fi
}
listing="$header
$(reader game-service)"
denied
listing="$listing
$(reader read-service)"
baseline=$listing
bash "$check" broker config
denied lane-observer
listing="$baseline
$(reader lane-observer)"
denied
denied other-observer
bash "$check" broker config lane-observer
for extra in "$(reader guest)" "$(reader '*')" "${header/timeline.events/*}"$'\n'"$(reader game-service)" \
  "${header/LITERAL/PREFIXED}"$'\n'"$(reader read-service)" "${baseline//READ/ALL}" "${baseline//ALLOW/DENY}" "unknown"; do
  listing="$baseline
$extra"
  denied
done
