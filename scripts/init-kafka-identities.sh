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
users=''
write_file() {
  local path=$1
  if [[ -f $path ]]; then chmod u+w "$path"; fi
  cat > "$path"
  chmod 444 "$path"
}

client() {
  local identity=$1 directory=$2 kind=$3 password login
  password=$(key "$identity")
  users+=" user_$identity=\"$password\""
  login="$module required username=\"$identity\" password=\"$password\";"
  write_file "$directory/ca.pem" < broker/ca.pem
  case "$kind" in
    spring)
      mkdir -p "$directory/credentials"
      chmod 755 "$directory/credentials"
      printf '%s' "$password" | write_file "$directory/credentials/kafka.password"
      [[ ${KAFKA_AUDIENCE:-game} == security ]] || return 0
      directory="security/$identity"
      mkdir -p "$directory"
      chmod 755 "$directory"
      write_file "$directory/ca.pem" < broker/ca.pem ;;
    metrics)
      printf '%s' "$password" | write_file "$directory/password"
      {
        echo 'kafka.clusters[0].properties[security.protocol]=SASL_SSL'
        echo 'kafka.clusters[0].properties[ssl.truststore.type]=PEM'
        echo 'kafka.clusters[0].properties[ssl.truststore.location]=/identity/ca.pem'
        echo 'kafka.clusters[0].properties[ssl.endpoint.identification.algorithm]=https'
        echo 'kafka.clusters[0].properties[sasl.mechanism]=PLAIN'
        printf 'kafka.clusters[0].properties[sasl.jaas.config]=%s\n' "$login"
      } | write_file "$directory/ui.properties"
      return ;;
    observer)
      printf '%s' "$password" | write_file "$directory/password"
      [[ ${KAFKA_REDELIVERY:-false} == true ]] || return 0 ;;
    kafka) ;;
    *) exit 1 ;;
  esac
  {
    printf 'security.protocol=SASL_SSL\nsasl.mechanism=PLAIN\nsasl.jaas.config=%s\n' "$login"
    printf 'ssl.truststore.type=PEM\nssl.truststore.location=/identity/ca.pem\nssl.endpoint.identification.algorithm=https\n'
  } | write_file "$directory/client.properties"
}

for role in game-service timeline-service read-service; do
  client "$role" "$role" spring
done
client admin admin kafka
client metrics metrics metrics
case "${KAFKA_AUDIENCE:-game}" in
  game) ;;
  security)
    mkdir -p security/observer security/admin
    chmod 755 security/observer security/admin
    client sim-lane-observer security/observer kafka
    for file in client.properties ca.pem; do
      write_file "security/admin/$file" < "admin/$file"
    done ;;
  e2e) client e2e-observer observer kafka; client e2e-injector injector kafka ;;
  simulation)
    [[ ${SIMULATION_LANE:-} =~ ^[a-z0-9][a-z0-9-]*$ ]] || exit 1
    client "$SIMULATION_LANE-observer" observer observer
    if [[ ${KAFKA_REDELIVERY:-false} == true ]]; then
      client "$SIMULATION_LANE-injector" injector kafka
    fi ;;
  *) exit 1 ;;
esac
controller=$(key controller)
printf 'KafkaServer { %s required username="admin" password="%s"%s; };\n' "$module" "$(key admin)" "$users" > broker/server.conf
printf 'controller.KafkaServer { %s required username="controller" password="%s" user_controller="%s"; };\n' \
  "$module" "$controller" "$controller" >> broker/server.conf
chown 1000:1000 broker/server.conf
