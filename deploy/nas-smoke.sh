#!/bin/sh
set -eu
umask 077

base=/volume1/docker/pimg-test
test "$(id -u)" = 0 || { echo "Run this reviewed script with sudo." >&2; exit 1; }
test "$#" -ge 1 && test "$#" -le 2
extended=false
if test "$#" = 2; then test "$2" = --extended; extended=true; fi
printf '%s\n' "$1" | grep -Eq '^build-[0-9]{8}T[0-9]{6}Z$'
test -d "$base"
test ! -L "$base"
uid=$(stat -c %u "$base")
gid=$(stat -c %g "$base")
test "$uid" != 0
arch=$(uname -m)
case "$arch" in x86_64|aarch64) ;; *) exit 1 ;; esac
docker=/usr/local/bin/docker
test -x "$docker" || docker=$(command -v docker)
compose_bin=/usr/local/bin/docker-compose
test -x "$compose_bin" || compose_bin=$(command -v docker-compose)
input="$base/$1/output"
test ! -L "$base/$1"
test ! -L "$input"
test ! -L "$input/image.tar.gz"
test ! -L "$input/proxy-image.tar.gz"
(cd "$input" && sha256sum -c SHA256SUMS)
runtime="$base/smoke-$1-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir "$runtime"
touch "$runtime/run.log"
chown "$uid:$gid" "$runtime" "$runtime/run.log"
echo "Follow this acceptance run: $runtime/run.log"
exec >> "$runtime/run.log" 2>&1
mkdir "$runtime/library" "$runtime/archives" "$runtime/secrets" "$runtime/tls"
cp "$base/deployment/compose.yaml" "$runtime/compose.yaml"
cp "$base/deployment/Caddyfile" "$runtime/Caddyfile"
chmod 644 "$runtime/Caddyfile"
project=$(printf 'pimg-%s' "${runtime##*/}" | tr '[:upper:]' '[:lower:]')
compose() { "$compose_bin" --project-directory "$runtime" -p "$project" -f "$runtime/compose.yaml" "$@"; }
cleanup() {
  status=$?
  trap - EXIT HUP INT TERM
  compose logs --no-color > "$runtime/containers.log" 2>&1 || :
  if ! compose down >> "$runtime/containers.log" 2>&1; then status=1; fi
  if test "$status" -ne 0; then printf '%s\n' '{"passed":false,"scope":"isolated-container-smoke"}' > "$runtime/result.json"; fi
  chown -R "$uid:$gid" "$runtime"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' HUP INT TERM
server="pimg-server:0.1.0-$arch"
proxy="pimg-proxy:0.1.0-$arch"
"$docker" load -i "$input/image.tar.gz"
"$docker" load -i "$input/proxy-image.tar.gz"
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$runtime/tls/server.key" \
  -out "$runtime/tls/server.crt" -days 2 -subj /CN=localhost \
  -addext subjectAltName=DNS:localhost,IP:127.0.0.1 > "$runtime/certificate.log" 2>&1
chown -R "$uid:$gid" "$runtime"
"$docker" run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --user "$uid:$gid" --memory 1g --memory-swap 1g --cpuset-cpus 0 --ulimit nproc=256:256 \
  --tmpfs /tmp:size=16777216,mode=1777 -v "$runtime/secrets:/secrets" \
  "$server" --init-access-key /secrets/pimg-access.key
cat > "$runtime/.env" <<EOF
PIMG_UID=$uid
PIMG_GID=$gid
PIMG_LIBRARY_PATH=$runtime/library
PIMG_PUBLIC_ORIGINS=https://localhost:18444
PIMG_HTTPS_PORT=18444
PIMG_LISTEN_IP=127.0.0.1
PIMG_CPUSET=0
PIMG_CACHE_MIB=64
PIMG_IMAGE=$server
PIMG_PROXY_IMAGE=$proxy
EOF
compose config --quiet
compose up -d --pull never
url=https://localhost:18444
http() { curl --silent --show-error --max-time 15 --cacert "$runtime/tls/server.crt" "$@"; }
attempt=0
until http --fail "$url/api/health" > "$runtime/health.json" 2> "$runtime/health-error.log"; do
  attempt=$((attempt + 1)); test "$attempt" -lt 60; sleep 1
done
test "$(http -o /dev/null -w '%{http_code}' "$url/api/assets")" = 401
jq -Rn '{access_key: input}' < "$runtime/secrets/pimg-access.key" > "$runtime/login.json"
http --fail -c "$runtime/cookies" -H 'Content-Type: application/json' -H 'x-pimg-request: 1' \
  --data-binary "@$runtime/login.json" "$url/api/auth/session" > /dev/null
auth() { http --fail -b "$runtime/cookies" -H 'x-pimg-request: 1' "$@"; }
# This API section is also exercised against the packaged server by nas-smoke-api.test.mjs.
fixture="$base/source/crates/server/tests/fixtures/sample.png"
if "$extended"; then fixture="$base/deployment/preview-sample.png"; fi
auth -F "file=@$fixture;filename=nas-sample.png" "$url/api/import" > "$runtime/import.json"
id=$(jq -er '.asset.id' "$runtime/import.json")
version=$(jq -er '.asset.version' "$runtime/import.json")
if "$extended"; then
  jq -e '.asset.width == 4096 and .asset.height == 2048' "$runtime/import.json" > /dev/null
  auth "$url/api/assets?view=unorganized-both" | jq -e '.total == 1' > /dev/null
  jq -n --argjson version "$version" '{version:$version,group_ids:[],tags:["NAS-smoke"]}' > "$runtime/tag-update.json"
  auth -X PATCH -H 'Content-Type: application/json' --data-binary "@$runtime/tag-update.json" \
    "$url/api/assets/$id" > "$runtime/tagged.json"
  version=$(jq -er '.version' "$runtime/tagged.json")
  auth "$url/api/assets?view=unorganized-both" | jq -e '.total == 0' > /dev/null
  auth "$url/api/assets?view=unorganized" | jq -e '.total == 1' > /dev/null
fi
for number in 1 2; do
  auth -H 'Content-Type: application/json' --data "{\"name\":\"nas-test-$number\"}" "$url/api/groups" > "$runtime/group-$number.json"
done
jq -n --argjson version "$version" --slurpfile a "$runtime/group-1.json" \
  --slurpfile b "$runtime/group-2.json" \
  '{version: $version, group_ids: [$a[0].id, $b[0].id], tags: ["NAS-smoke"]}' > "$runtime/update.json"
auth -X PATCH -H 'Content-Type: application/json' --data-binary "@$runtime/update.json" \
  "$url/api/assets/$id" > "$runtime/asset.json"
test "$(jq '.locations | length' "$runtime/asset.json")" = 2
jq -r '.locations[].path' "$runtime/asset.json" | while IFS= read -r relative; do
  cmp "$fixture" "$runtime/library/$relative"
  stat -c %i "$runtime/library/$relative"
done > "$runtime/inodes"
test "$(sort -u "$runtime/inodes" | wc -l)" -eq 2
attempt=0
until auth "$url/api/assets/$id" | jq -e '.thumbnail == "ready"' > /dev/null; do
  attempt=$((attempt + 1)); test "$attempt" -lt 60; sleep 1
done
auth "$url/api/assets/$id/thumbnail" -o "$runtime/thumbnail.jpg"
test -s "$runtime/thumbnail.jpg"
if "$extended"; then
  hash=$(jq -er '.sha256' "$runtime/asset.json")
  attempt=0
  while :; do
    code=$(http --max-time 45 -b "$runtime/cookies" -o "$runtime/preview.jpg" -w '%{http_code}' \
      "$url/api/assets/$id/preview?content=$hash")
    test "$code" != 429 && break
    attempt=$((attempt + 1)); test "$attempt" -lt 30; sleep 1
  done
  test "$code" = 200
  test -s "$runtime/preview.jpg"
  test "$(stat -c %s "$runtime/preview.jpg")" -le 8388608
  auth "$url/api/assets?view=unorganized" | jq -e '.total == 0' > /dev/null
  # Verify the downloaded synthetic JPEG's 2048x1024 dimensions on the Mac with vipsheader.
fi
test "$(auth -r 0-15 -o "$runtime/range" -w '%{http_code}' "$url/api/assets/$id/original")" = 206
test "$(stat -c %s "$runtime/range")" = 16
"$docker" inspect "$(compose ps -q pimg)" > "$runtime/inspection.json"
jq -e --arg user "$uid:$gid" '.[0] | .Config.User == $user and .HostConfig.ReadonlyRootfs and .HostConfig.Memory == 1073741824 and .HostConfig.CpusetCpus == "0" and (.HostConfig.PortBindings | length == 0)' "$runtime/inspection.json" > /dev/null
compose restart pimg
attempt=0
until auth "$url/api/assets/$id" > "$runtime/reopened.json" 2> "$runtime/reopen-error.log"; do
  attempt=$((attempt + 1)); test "$attempt" -lt 60; sleep 1
done
jq -e '.tags == ["NAS-smoke"] and (.locations | length == 2)' "$runtime/reopened.json" > /dev/null
compose stop pimg
cli() {
  "$docker" run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --user "$uid:$gid" --memory 1g --memory-swap 1g --cpuset-cpus 0 --ulimit nproc=256:256 \
    --tmpfs /tmp:size=16777216,mode=1777 -v "$runtime/library:/library" -v "$runtime/archives:/archives" "$server" "$@"
}
cli --backup /library /archives/snapshot
cli --verify-backup /archives/snapshot
cli --restore /archives/snapshot /archives/restored
relative=$(jq -er '.path' "$runtime/asset.json")
cmp "$fixture" "$runtime/archives/restored/$relative"
printf '{"passed":true,"scope":"isolated-container-smoke","public_ports":false,"groups":2,"backup_restore":true,"extended_api_checks":%s}\n' "$extended" > "$runtime/result.json"
echo "PASS: $runtime/result.json (test containers are stopped on exit)"
