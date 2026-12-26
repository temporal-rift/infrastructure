#!/usr/bin/env bash
set -euo pipefail
export PATH="/opt/kafka/bin:$PATH"
broker=(kafka:9092 /identity/client.properties)
bash /scripts/provision-kafka-topics.sh "${broker[@]}"
bash /scripts/provision-kafka-acls.sh "${broker[@]}"

grant() {
  kafka-acls.sh --bootstrap-server "${broker[0]}" --command-config "${broker[1]}" \
    --add --allow-principal "User:$1" "${@:2}"
}
grant metrics --operation Describe --topic '*' --group '*'
grant metrics --operation Describe --cluster
extra=()
case "${KAFKA_AUDIENCE:-game}" in
  game) ;;
  security)
    bash /scripts/provision-kafka-simulation-acls.sh "${broker[@]}" sim-lane
    extra=(sim-lane-observer) ;;
  simulation)
    [[ ${SIMULATION_LANE:-} =~ ^[a-z0-9-]+$ ]] || exit 1
    bash /scripts/provision-kafka-simulation-acls.sh "${broker[@]}" "$SIMULATION_LANE"
    # Workbench checks the projection watermark without consuming as Read.
    grant "$SIMULATION_LANE-observer" --operation Describe --group read-service. --resource-pattern-type prefixed
    if [[ ${KAFKA_REDELIVERY:-false} == true ]]; then
      grant "$SIMULATION_LANE-injector" --operation Write --topic game.events --topic timeline.events
    fi
    extra=("$SIMULATION_LANE-observer") ;;
  e2e)
    grant e2e-observer --operation Read --topic timeline.events
    grant e2e-observer --operation Read --group e2e-band-probe- --resource-pattern-type prefixed
    grant e2e-injector --operation Write --topic timeline.events --topic game.events.dlq
    extra=(e2e-observer) ;;
  *) exit 1 ;;
esac
bash /scripts/verify-timeline-readers.sh "${broker[@]}" "${extra[@]}"
