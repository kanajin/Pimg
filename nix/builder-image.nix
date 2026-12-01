{ buildPkgs, targetPkgs }:
let
  tools = with targetPkgs; [ nix bash coreutils gitMinimal gnutar gzip xz cacert ];
  root = buildPkgs.runCommand "pimg-builder-root" {} ''
    mkdir -p $out/etc/nix $out/bin $out/usr/bin $out/tmp
    ln -s ${targetPkgs.bash}/bin/bash $out/bin/sh
    ln -s ${targetPkgs.coreutils}/bin/env $out/usr/bin/env
    echo 'builder:x:1000:1000:Pimg builder:/tmp/home:/bin/sh' > $out/etc/passwd
    echo 'builder:x:1000:' > $out/etc/group
    cat > $out/etc/nix/nix.conf <<'EOF'
    experimental-features = nix-command flakes
    sandbox = false
    build-users-group =
    max-jobs = 1
    cores = 1
    EOF
  '';
in buildPkgs.dockerTools.buildLayeredImageWithNixDb {
  name = "pimg-builder";
  tag = "0.1.0-${targetPkgs.stdenv.hostPlatform.parsed.cpu.name}";
  architecture = targetPkgs.go.GOARCH;
  contents = [ root ] ++ tools;
  fakeRootCommands = ''
    chmod 1777 tmp
    chown -R 1000:1000 nix
  '';
  config = {
    Entrypoint = [ "${targetPkgs.bash}/bin/bash" ];
    User = "1000:1000";
    Env = [
      "PATH=${targetPkgs.lib.makeBinPath tools}"
      "HOME=/tmp/home"
      "USER=builder"
      "NIX_REMOTE=local"
      "SSL_CERT_FILE=${targetPkgs.cacert}/etc/ssl/certs/ca-bundle.crt"
    ];
    WorkingDir = "/tmp";
  };
}
