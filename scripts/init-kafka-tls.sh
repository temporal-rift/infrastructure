#!/usr/bin/env bash
# Only the broker volume retains a private key. The signing key lives in tmpfs.
set -euo pipefail
umask 077
names='dns:kafka,dns:localhost,ip:127.0.0.1'
case "${KAFKA_AUDIENCE:-game}" in
  security) names+=',dns:kafka-secure' ;;
  simulation)
    [[ ${SIMULATION_LANE:-} =~ ^[a-z0-9][a-z0-9-]*$ ]] || exit 1
    names+=",dns:kafka.$SIMULATION_LANE.lane" ;;
esac
now=$(date +%s)
if [[ -s broker/server.p12 && -s broker/ca.pem && -s broker/tls-password &&
      -s broker/renew-at && $(cat broker/renew-at) =~ ^[0-9]+$ && $(cat broker/renew-at) -gt $now &&
      -f broker/names && $(cat broker/names) == "$names" ]] &&
   keytool -printcert -file broker/ca.pem >/dev/null; then
  exit 0
fi

work=$(mktemp -d /dev/shm/kafka.XXXXXXXX)
trap 'rm -f "$work"/*; rmdir "$work"' EXIT
export TLS_PASSWORD
TLS_PASSWORD=$(cat /proc/sys/kernel/random/uuid)
ca=(-keystore "$work/ca.p12" -storetype PKCS12 -storepass:env TLS_PASSWORD)
server=(-keystore "$work/server.p12" -storetype PKCS12 -storepass:env TLS_PASSWORD)
keytool -genkeypair "${ca[@]}" -alias issuer -keyalg EC -groupname secp256r1 \
  -dname 'CN=Temporal Rift project CA' -ext bc=ca:true -ext ku=keyCertSign -validity 365
keytool -exportcert "${ca[@]}" -alias issuer -rfc -file "$work/ca.pem"
keytool -genkeypair "${server[@]}" -alias broker -keyalg EC -groupname secp256r1 -dname 'CN=kafka'
keytool -certreq "${server[@]}" -alias broker -file "$work/request"
keytool -gencert "${ca[@]}" -alias issuer -infile "$work/request" -outfile "$work/signed" \
  -ext "san=$names" -ext eku=serverAuth -ext ku=digitalSignature -validity 364
keytool -importcert "${server[@]}" -alias issuer -file "$work/ca.pem" -noprompt
keytool -importcert "${server[@]}" -alias broker -file "$work/signed" -noprompt
printf '%s\n' "$TLS_PASSWORD" > "$work/tls-password"
printf '%s\n' "$names" > "$work/names"
printf '%s\n' "$((now + 334 * 86400))" > "$work/renew-at"
chown 1000:1000 "$work/server.p12" "$work/tls-password" "$work/ca.pem"
mv "$work/server.p12" "$work/tls-password" "$work/ca.pem" "$work/names" "$work/renew-at" broker/
