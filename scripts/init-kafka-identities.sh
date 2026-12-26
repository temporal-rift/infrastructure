#!/usr/bin/env bash
# One set of independent credentials per Compose project. Only this one-shot
# container sees every volume. Each application mounts just its own file.
set -euo pipefail
umask 077
cd /identities
bash /tls.sh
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
  # Windows bind mounts preserve the read-only attribute across a lane recycle.
  for file in login ca.pem application.properties client.properties; do
    if [[ -f $directory/$file ]]; then
      chmod u+w "$directory/$file"
    fi
  done
  password=$(key "$identity")
  users+=" user_$identity=\"$password\""
  printf '%s required username="%s" password="%s";\n' "$module" "$identity" "$password" > "$directory/login"
  printf 'KAFKA_SASL_JAAS_CONFIG=%s\n' "$(cat "$directory/login")" > "$directory/application.properties"
  cp broker/ca.pem "$directory/ca.pem"
  chmod 444 "$directory/ca.pem"
  for prefix in 'spring.kafka.properties' 'spring.cloud.stream.kafka.binder.configuration'; do
    printf '%s[ssl.truststore.type]=PEM\n' "$prefix"
    printf '%s[ssl.truststore.location]=/identity/ca.pem\n' "$prefix"
    printf '%s[ssl.endpoint.identification.algorithm]=https\n' "$prefix"
  done >> "$directory/application.properties"
  printf 'security.protocol=SASL_SSL\nsasl.mechanism=PLAIN\nsasl.jaas.config=%s\n' "$(cat "$directory/login")" > "$directory/client.properties"
  printf 'ssl.truststore.type=PEM\nssl.truststore.location=/identity/ca.pem\nssl.endpoint.identification.algorithm=https\n' >> "$directory/client.properties"
  chmod 444 "$directory/login" "$directory/application.properties" "$directory/client.properties"
}

users=''
for role in game-service timeline-service read-service; do
  client "$role" "$role"
done
client admin admin
client metrics metrics
{
  echo 'kafka.clusters[0].properties[security.protocol]=SASL_SSL'
  echo 'kafka.clusters[0].properties[ssl.truststore.type]=PEM'
  echo 'kafka.clusters[0].properties[ssl.truststore.location]=/identity/ca.pem'
  echo 'kafka.clusters[0].properties[ssl.endpoint.identification.algorithm]=https'
  echo 'kafka.clusters[0].properties[sasl.mechanism]=PLAIN'
  printf 'kafka.clusters[0].properties[sasl.jaas.config]=%s\n' "$(cat metrics/login)"
} > metrics/ui.properties
chmod 444 metrics/ui.properties
key metrics > metrics/password
chmod 444 metrics/password
case "${KAFKA_AUDIENCE:-game}" in
  game) ;;
  security)
    mkdir -p security/observer
    chmod 755 security/observer
    client sim-lane-observer security/observer
    for role in admin game-service timeline-service read-service; do
      mkdir -p "security/$role"
      chmod 755 "security/$role"
      for file in client.properties ca.pem; do
        if [[ -f security/$role/$file ]]; then chmod u+w "security/$role/$file"; fi
        cp "$role/$file" "security/$role/$file"
        chmod 444 "security/$role/$file"
      done
    done ;;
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
