#!/bin/sh
set -eu
umask 022

# The writable Nix store belongs to this disposable container, not the NAS host.
mkdir -p "$HOME"
# DSM 4.4 rejects Nix's inner BPF filter. The container remains non-root,
# without capabilities and with no-new-privileges; this is not a host setting.
PIMG_CHECK_SHELL=$(command -v bash)
export PIMG_CHECK_SHELL
# Keep $out for the inner derivation's shell, not this launcher.
# shellcheck disable=SC2016
nix build --no-filter-syscalls --offline --impure --no-link --expr '
  builtins.derivation {
    name = "pimg-kernel-check";
    system = builtins.currentSystem;
    builder = builtins.getEnv "PIMG_CHECK_SHELL";
    args = [ "-c" "echo pimg-build-environment-ok > $out" ];
  }
'
echo "Kernel build check passed"
system=$(nix eval --impure --raw --expr builtins.currentSystem)
case "$system" in
  x86_64-linux|aarch64-linux) ;;
  *) echo "Unsupported builder system: $system" >&2; exit 1 ;;
esac
for package in image proxy-image; do
  output=$(nix build --print-build-logs --no-filter-syscalls --no-link --print-out-paths --no-write-lock-file "/source#packages.$system.$package")
  test -f "$output"
  test ! -e "/out/$package.tar.gz"
  cp "$output" "/out/$package.tar.gz.partial"
  mv "/out/$package.tar.gz.partial" "/out/$package.tar.gz"
done
cd /out
sha256sum image.tar.gz proxy-image.tar.gz > SHA256SUMS
