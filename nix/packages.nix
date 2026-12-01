{ pkgs }:
let
  inherit (pkgs) lib;
  version = "0.1.0";
  source = include: lib.cleanSourceWith {
    src = ../.;
    filter = path: type:
      let relative = lib.removePrefix ((toString ../.) + "/") (toString path);
      in include relative type;
  };
  webSource = source (relative: type:
    lib.elem relative [ "package.json" "package-lock.json" "apps" "apps/web" ]
    || (lib.hasPrefix "apps/web/" relative
      && !lib.hasPrefix "apps/web/dist" relative
      && !lib.hasInfix "node_modules" relative));
  rustSource = source (relative: type:
    lib.elem relative [ "Cargo.toml" "Cargo.lock" "crates" ] || lib.hasPrefix "crates/" relative);
  web = pkgs.buildNpmPackage {
    pname = "pimg-web";
    inherit version;
    src = webSource;
    nodejs = pkgs.nodejs_22;
    npmDepsFetcherVersion = 2;
    npmDepsHash = "sha256-sQL2r9dAqlO9yQQlfYuZIlor5UCEC/iaQfT6dBkH8yo=";
    env.PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD = "1";
    installPhase = ''
      runHook preInstall
      mkdir -p $out
      cp -r apps/web/dist/. $out/
      runHook postInstall
    '';
  };
  backend = pkgs.rustPlatform.buildRustPackage {
    pname = "pimg-server";
    inherit version;
    src = rustSource;
    cargoLock.lockFile = ../Cargo.lock;
    nativeBuildInputs = [ pkgs.pkg-config ];
    buildInputs = [ pkgs.sqlite ];
    nativeCheckInputs = [ pkgs.ffmpeg-headless pkgs.vips pkgs.rustfmt pkgs.clippy ];
    preCheck = ''
      cargo fmt --all -- --check
    '';
    postCheck = ''
      cargo clippy --offline --locked --release --all-targets \
        --target ${pkgs.stdenv.hostPlatform.rust.rustcTarget} -j$NIX_BUILD_CORES -- -D warnings
    '';
    meta.mainProgram = "pimg-server";
  };
  server = pkgs.runCommand "pimg-server-bundle-${version}" {
    nativeBuildInputs = [ pkgs.makeWrapper ];
    meta.mainProgram = "pimg-server";
  } ''
    mkdir -p $out/bin
    makeWrapper ${backend}/bin/pimg-server $out/bin/pimg-server \
      --prefix PATH : ${lib.makeBinPath [ pkgs.ffmpeg-headless pkgs.vips ]} \
      --set-default PIMG_WEB_DIR ${web}
  '';
  image = pkgs.dockerTools.buildLayeredImage {
    name = "pimg-server";
    tag = "${version}-${pkgs.stdenv.hostPlatform.parsed.cpu.name}";
    contents = [ server pkgs.dockerTools.caCertificates pkgs.dockerTools.fakeNss ];
    fakeRootCommands = ''
      mkdir -p library tmp
      chmod 1777 tmp
      chown 1000:1000 library
      chmod 750 library
    '';
    config = {
      Entrypoint = [ "${server}/bin/pimg-server" ];
      User = "1000:1000";
      WorkingDir = "/library";
      Env = [ "PIMG_BIND=0.0.0.0" "PIMG_PORT=4317" "PIMG_LIBRARY=/library" "HOME=/tmp" ];
      ExposedPorts."4317/tcp" = {};
    };
  };
  proxyImage = pkgs.dockerTools.buildLayeredImage {
    name = "pimg-proxy";
    tag = "${version}-${pkgs.stdenv.hostPlatform.parsed.cpu.name}";
    contents = [ pkgs.caddy pkgs.dockerTools.caCertificates pkgs.dockerTools.fakeNss ];
    fakeRootCommands = "mkdir -p tmp; chmod 1777 tmp";
    config = {
      Entrypoint = [ "${pkgs.caddy}/bin/caddy" ];
      Cmd = [ "run" "--config" "/etc/caddy/Caddyfile" "--adapter" "caddyfile" ];
      User = "1000:1000";
      Env = [ "HOME=/tmp" "XDG_CONFIG_HOME=/tmp/config" "XDG_DATA_HOME=/tmp/data" ];
      ExposedPorts."8443/tcp" = {};
    };
  };
in { inherit web server; default = server; }
  // lib.optionalAttrs pkgs.stdenv.hostPlatform.isLinux { inherit image; proxy-image = proxyImage; }
