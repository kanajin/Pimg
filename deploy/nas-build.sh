#!/bin/sh
set -eu
umask 077

# This script is deliberately confined to the explicitly authorized test path.
base=/volume1/docker/pimg-test
docker=/usr/local/bin/docker
check_only=false
if [ "${1:-}" = --check-inputs ]; then
  check_only=true
  shift
fi
test "$#" -le 1 || { echo "Usage: nas-build.sh [--check-inputs] [source-SNAPSHOT]" >&2; exit 1; }
source_name=${1:-source}
case "$source_name" in
  source) ;;
  source-*)
    case "$source_name" in *[!a-z0-9-]*) echo "Invalid source snapshot name." >&2; exit 1 ;; esac
    test "${#source_name}" -le 128
    ;;
  *) echo "Invalid source snapshot name." >&2; exit 1 ;;
esac
test -d "$base"
test ! -L "$base"
cd "$base"
test -f PIMG-TEST-DIRECTORY.txt
source_directory="$base/source"
if [ "$source_name" != source ]; then
  test -d "$source_name"
  test ! -L "$source_name"
  test -f "$source_name/SOURCE-INPUTS.sha256"
  source_directory="$base/$source_name/source"
fi
test -d "$source_directory"
test ! -L "$source_directory"
test -z "$(find "$source_directory" ! -type f ! -type d -print)"
test -f "$source_directory/deploy/build-in-container.sh"
sha256sum -c BUILD-INPUTS.sha256
if [ "$source_name" != source ]; then
  test "$(find "$source_directory" -type f | wc -l)" -eq "$(grep -c '  source/' "$source_name/SOURCE-INPUTS.sha256")"
  (cd "$source_name" && sha256sum -c SOURCE-INPUTS.sha256)
fi
echo "Verified build source: $source_directory"
if "$check_only"; then exit 0; fi
test "$(id -u)" = 0 || { echo "Run this reviewed script with sudo." >&2; exit 1; }
test "$(uname -m)" = x86_64
test "$($docker version --format '{{.Server.Os}}/{{.Server.Arch}}')" = linux/amd64
uid=$(stat -c %u .)
gid=$(stat -c %g .)

# Keep partial output and logs for diagnosis; never overwrite an earlier run.
run="build-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir "$run"
printf '%s\n' "$source_name" > "$run/source-name.txt"
cp BUILD-INPUTS.sha256 "$run/BUILD-INPUTS.sha256"
chown "$uid:$gid" "$run/source-name.txt" "$run/BUILD-INPUTS.sha256"
if [ "$source_name" != source ]; then
  cp "$source_name/SOURCE-INPUTS.sha256" "$run/SOURCE-INPUTS.sha256"
  chown "$uid:$gid" "$run/SOURCE-INPUTS.sha256"
fi
mkdir "$run/output"
chown 1000:1000 "$run/output"
touch "$run/load.log" "$run/build.log"
chown "$uid:$gid" "$run" "$run/load.log" "$run/build.log"
$docker load -i builder-amd64.tar.gz > "$run/load.log" 2>&1
test "$($docker image inspect pimg-builder:0.1.0-x86_64 --format '{{.Architecture}}')" = amd64
cache=pimg-test-builder-cache
if $docker volume inspect "$cache" > /dev/null 2>&1; then
  test "$($docker volume inspect "$cache" --format '{{index .Labels "app.pimg.directory"}}')" = "$base"
else
  $docker volume create --label "app.pimg.directory=$base" "$cache" > /dev/null
fi
echo "Building in $base/$run; follow $base/$run/build.log"
if $docker run --rm --name "pimg-$run" \
  --cap-drop ALL --security-opt no-new-privileges \
  --memory 2560m --memory-swap 2560m --cpuset-cpus 0 --ulimit nproc=256:256 \
  --mount "type=volume,src=$cache,dst=/nix" \
  --mount "type=bind,src=$source_directory,dst=/source,readonly" \
  --mount "type=bind,src=$base/$run/output,dst=/out" \
  pimg-builder:0.1.0-x86_64 /source/deploy/build-in-container.sh \
  > "$run/build.log" 2>&1; then
  (cd "$run/output" && sha256sum -c SHA256SUMS)
  chown -R "$uid:$gid" "$run"
  echo "Build complete: $base/$run/output"
else
  chown -R "$uid:$gid" "$run"
  echo "Build failed; inspect $base/$run/build.log" >&2
  exit 1
fi
