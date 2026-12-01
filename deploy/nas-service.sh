#!/bin/sh
# Persistent trial in the user-approved directory; never modifies DSM or client trust.
set -eu
umask 077
base=/volume1/docker/pimg-test
runtime=$base/service
project=pimg-trial
test "$(id -u)" = 0 || { echo 'Run this reviewed script with sudo.' >&2; exit 1; }
test "$#" -ge 1
mode=$1
case "$mode" in install) test "$#" = 2 ;; start|stop|status|renew) test "$#" = 1 ;; *) exit 1 ;; esac
test -d "$base"
test ! -L "$base"
uid=$(stat -c %u "$base")
gid=$(stat -c %g "$base")
test "$uid" != 0
docker=/usr/local/bin/docker
compose_bin=/usr/local/bin/docker-compose
compose() { "$compose_bin" --project-directory "$runtime" -p "$project" -f "$runtime/compose.yaml" -f "$runtime/lan.yaml" "$@"; }
if test "$mode" = install; then
  printf '%s\n' "$2" | grep -Eq '^build-[0-9]{8}T[0-9]{6}Z$'
  input=$base/$2/output
  for path in "$base/$2" "$input" "$input/image.tar.gz" "$input/proxy-image.tar.gz"; do test ! -L "$path"; done
  (cd "$input" && sha256sum -c SHA256SUMS)
  # mkdir is the no-overwrite guard, including against a concurrent install.
  mkdir "$runtime"
  chown "$uid:$gid" "$runtime"
  cp "$base/deployment/compose.yaml" "$runtime/compose.yaml"
  cp "$base/deployment/Caddyfile" "$runtime/Caddyfile"
  cp "$base/nas-certificates.sh" "$runtime/nas-certificates.sh"
  cat > "$runtime/lan.yaml" <<'LAN'
services:
  proxy:
    ports:
      - "192.168.1.4:18443:18443"
LAN
else
  test -d "$runtime"
  test ! -L "$runtime"
  test -f "$runtime/.env"
  test ! -L "$runtime/.env"
fi
if test "$mode" = status; then
  compose ps
  openssl x509 -in "$runtime/tls/server.crt" -noout -dates
  exit 0
fi
if test "$mode" = stop; then
  compose down
  printf '%s\n' '{"running":false,"stopped":true}' > "$runtime/result.json"
  chown "$uid:$gid" "$runtime/result.json"
  exit 0
fi
if test "$mode" = renew; then
  # Check before installing the failure trap, preserving a working service.
  openssl x509 -in "$runtime/ca/ca.crt" -checkend 7776000 -noout
fi
touch "$runtime/run.log"
chown "$uid:$gid" "$runtime/run.log"
echo "Follow this trial service: $runtime/run.log"
exec >> "$runtime/run.log" 2>&1
printf '\n%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$mode"
compose_attempted=false
cleanup() {
  status=$?
  trap - EXIT HUP INT TERM
  rm -f "$runtime/login.json" "$runtime/cookies"
  if test "$status" -ne 0; then
    if test "$compose_attempted" = true; then
      compose logs --no-color > "$runtime/failure-containers.log" 2>&1 || :
    fi
    if test "$compose_attempted" = false || compose down; then
      printf '%s\n' '{"running":false,"failed":true,"cleanup_complete":true}' > "$runtime/result.json"
      echo 'FAILED: trial containers stopped; files preserved for diagnosis.'
    else
      printf '%s\n' '{"failed":true,"cleanup_complete":false}' > "$runtime/result.json"
      echo 'FAILED: cleanup also failed; inspect this log and compose status.'
    fi
    chown "$uid:$gid" "$runtime/result.json"
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' HUP INT TERM
if test "$mode" = install; then
  arch=$(uname -m)
  case "$arch" in x86_64|aarch64) ;; *) exit 1 ;; esac
  "$docker" load -i "$input/image.tar.gz"
  "$docker" load -i "$input/proxy-image.tar.gz"
  # Pin immutable IDs: a future build loading the same tag cannot change this service.
  server=$("$docker" image inspect -f '{{.Id}}' "pimg-server:0.1.0-$arch")
  proxy=$("$docker" image inspect -f '{{.Id}}' "pimg-proxy:0.1.0-$arch")
  sh "$runtime/nas-certificates.sh" "$runtime" init
  mkdir "$runtime/library" "$runtime/archives" "$runtime/secrets"
  chown -R "$uid:$gid" "$runtime/tls" "$runtime/public" "$runtime/library" "$runtime/archives" "$runtime/secrets"
  "$docker" run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --user "$uid:$gid" --memory 1g --memory-swap 1g --cpuset-cpus 0 --ulimit nproc=256:256 \
    --tmpfs /tmp:size=16777216,mode=1777 -v "$runtime/secrets:/secrets" \
    "$server" --init-access-key /secrets/pimg-access.key
  cat > "$runtime/.env" <<ENV
PIMG_UID=$uid
PIMG_GID=$gid
PIMG_LIBRARY_PATH=$runtime/library
PIMG_PUBLIC_ORIGINS=https://localhost:18443, https://127.0.0.1:18443, https://192.168.1.4:18443, https://100.64.0.2:18443
PIMG_HTTPS_PORT=18443
PIMG_LISTEN_IP=127.0.0.1
PIMG_CPUSET=0
PIMG_CACHE_MIB=512
PIMG_IMAGE=$server
PIMG_PROXY_IMAGE=$proxy
ENV
  printf '%s\n' "$2" > "$runtime/build-id"
  chmod 644 "$runtime/Caddyfile"
  chown "$uid:$gid" "$runtime/.env" "$runtime/build-id"
fi
if test "$mode" = renew; then
  compose_attempted=true
  compose down
  sh "$runtime/nas-certificates.sh" "$runtime" renew
  chown -R "$uid:$gid" "$runtime/tls" "$runtime/public"
fi
compose config --quiet
compose_attempted=true
compose up -d --pull never
url=https://localhost:18443
http() { curl --silent --show-error --max-time 10 --cacert "$runtime/public/pimg-ca.crt" "$@"; }
attempt=0
until http --fail "$url/api/health" > "$runtime/health.json" 2> "$runtime/health-error.log"; do
  attempt=$((attempt + 1)); test "$attempt" -lt 60; sleep 1
done
test "$(http -o /dev/null -w '%{http_code}' "$url/api/assets")" = 401
jq -Rn '{access_key: input}' < "$runtime/secrets/pimg-access.key" > "$runtime/login.json"
http --fail -c "$runtime/cookies" -H 'Content-Type: application/json' -H 'x-pimg-request: 1' \
  --data-binary "@$runtime/login.json" "$url/api/auth/session" > /dev/null
http --fail -b "$runtime/cookies" "$url/api/library" > "$runtime/summary.json"
http --fail -b "$runtime/cookies" -H 'x-pimg-request: 1' -X DELETE "$url/api/auth/session" > /dev/null
http --fail https://192.168.1.4:18443/api/health > /dev/null
printf '%s\n' '{"running":true,"local_tls_auth":true,"lan_tls":true,"tailscale_remote":"pending"}' > "$runtime/result.json"
chown "$uid:$gid" "$runtime/result.json" "$runtime/health.json" "$runtime/summary.json"
echo 'READY: LAN https://192.168.1.4:18443 ; Tailscale https://100.64.0.2:18443 (remote check pending)'
echo 'Only export public/pimg-ca.crt. CA and TLS private keys stay on NAS.'
