#!/usr/bin/env bash
# One set of independent credentials per Compose project. Only this one-shot
# container sees every volume. Each application mounts just its own file.
set -euo pipefail
umask 077
cd /identities
key() {
  local file="broker/$1.key"
  if [[ ! -s $file ]]; then
    cat /proc/sys/kernel/random/uuid > "$file"
  fi
  cat "$file"
}

module=org.apache.kafka.common.security.plain.PlainLoginModule
client() {
  local identity=$1 directory=$2 password
  password=$(key "$identity")
  users+=" user_$identity=\"$password\""
  printf '%s required username="%s" password="%s";\n' "$module" "$identity" "$password" > "$directory/login"
  printf 'KAFKA_SASL_JAAS_CONFIG=%s\n' "$(cat "$directory/login")" > "$directory/application.properties"
  printf 'security.protocol=SASL_PLAINTEXT\nsasl.mechanism=PLAIN\nsasl.jaas.config=%s\n' "$(cat "$directory/login")" > "$directory/client.properties"
  chmod 444 "$directory/login" "$directory/application.properties" "$directory/client.properties"
}

users=''
for role in game-service timeline-service read-service; do
  client "$role" "$role"
done
client admin admin
client metrics metrics
{
  echo 'kafka.clusters[0].properties[security.protocol]=SASL_PLAINTEXT'
  echo 'kafka.clusters[0].properties[sasl.mechanism]=PLAIN'
  printf 'kafka.clusters[0].properties[sasl.jaas.config]=%s\n' "$(cat metrics/login)"
} > metrics/ui.properties
chmod 444 metrics/ui.properties
key metrics > metrics/password
chmod 444 metrics/password
case "${KAFKA_AUDIENCE:-game}" in
  game) ;;
  e2e) client e2e-observer observer; client e2e-injector injector ;;
  simulation)
    [[ ${SIMULATION_LANE:-} =~ ^[a-z0-9-]+$ ]] || exit 1
    client "$SIMULATION_LANE-observer" observer
    if [[ ${KAFKA_REDELIVERY:-false} == true ]]; then
      client "$SIMULATION_LANE-injector" injector
    fi ;;
  *) exit 1 ;;
esac
controller=$(key controller)
printf 'KafkaServer { %s required username="admin" password="%s"%s; };\n' "$module" "$(key admin)" "$users" > broker/server.conf
printf 'controller.KafkaServer { %s required username="controller" password="%s" user_controller="%s"; };\n' \
  "$module" "$controller" "$controller" >> broker/server.conf
chown 1000:1000 broker/server.conf
