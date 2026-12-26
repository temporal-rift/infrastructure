#!/usr/bin/env bash
# Only an isolated synthetic broker may supply an observer principal.
set -euo pipefail

bootstrap=${1:?missing broker}
config=${2:?missing admin configuration}
declare -A required=([User:game-service]=0 [User:read-service]=0)
if [[ $# == 3 && $3 =~ ^[a-z0-9-]+-observer$ ]]; then
  required["User:$3"]=0
elif [[ $# != 2 ]]; then
  exit 2
fi

reject() {
  echo "Unexpected effective timeline.events access. Refusing startup." >&2
  exit 1
}

# MATCH includes literal, wildcard and matching prefix grants. Require explicit
# grants for the intended readers and reject broader read permissions.
listing=$(kafka-acls.sh --bootstrap-server "$bootstrap" --command-config "$config" \
  --list --topic timeline.events --resource-pattern-type match)
literal=false
entry='^\(principal=([^,]+), host=([^,]+), operation=([A-Z_]+), permissionType=([A-Z]+)\)$'
while read -r line; do
  case "$line" in
    '') continue ;;
    'Current ACLs for resource '*'ResourcePattern('*)
      literal=false
      if [[ $line == *'name=timeline.events, patternType=LITERAL)'* ]]; then
        literal=true
      fi
      continue ;;
  esac
  [[ $line =~ $entry ]] || reject
  principal=${BASH_REMATCH[1]}
  [[ ${BASH_REMATCH[4]} == ALLOW ]] || reject
  case "${BASH_REMATCH[3]}" in
    ALL) reject ;;
    READ)
      [[ $literal == true && ${BASH_REMATCH[2]} == '*' ]] || reject
      [[ -n ${required[$principal]+present} ]] || reject
      required["$principal"]=1 ;;
  esac
done <<< "$listing"
for present in "${required[@]}"; do
  [[ $present == 1 ]] || reject
done
