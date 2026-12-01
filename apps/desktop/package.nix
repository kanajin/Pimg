{ pkgs }:
let
  inherit (pkgs) lib;
  # Preserve completed buffering and its pending pause across asynchronous seeks.
  # Keep the upstream backport distinct from the local completion-race follow-up.
  webkit = pkgs.webkitgtk_4_1.overrideAttrs (old: {
    patches = (old.patches or []) ++ [
      ./webkit-buffering-seek.patch
      ./webkit-buffering-resume.patch
    ];
  });
  vendor = pkgs.rustPlatform.importCargoLock { lockFile = ./src-tauri/Cargo.lock; };
  # Wry 0.57.2 retains each GTK view through its own IPC signal (upstream #1871).
  # Remove this pinned patch after an upstream fix passes native reopen checks.
  patchedVendor = vendor.overrideAttrs (old: {
    nativeBuildInputs = (old.nativeBuildInputs or []) ++ [ pkgs.patch ];
    buildCommand = old.buildCommand + ''
      cp -RL $out/wry-0.57.2 wry-patched
      chmod -R u+w wry-patched
      patch --fuzz=0 -p1 -d wry-patched < ${./wry-webkit-weak-ipc.patch}
      rm $out/wry-0.57.2
      mv wry-patched $out/wry-0.57.2
    '';
  });
in pkgs.rustPlatform.buildRustPackage {
  pname = "pimg-desktop";
  version = "0.1.0";
  passthru.webkit = webkit;
  src = lib.cleanSourceWith {
    src = ./.;
    filter = path: type:
      let relative = lib.removePrefix ((toString ./.) + "/") (toString path);
      in lib.elem relative [ "src-tauri" "ui" ]
        || lib.hasPrefix "ui/" relative
        || lib.elem relative [
          "src-tauri/Cargo.toml" "src-tauri/Cargo.lock" "src-tauri/build.rs"
          "src-tauri/tauri.conf.json" "src-tauri/src" "src-tauri/capabilities"
          "src-tauri/icons"
        ]
        || lib.hasPrefix "src-tauri/src/" relative
        || lib.hasPrefix "src-tauri/capabilities/" relative
        || lib.hasPrefix "src-tauri/icons/" relative;
  };
  cargoDeps = patchedVendor;
  cargoRoot = "src-tauri";
  buildAndTestSubdir = "src-tauri";
  # The static connection page is embedded; no Node build or remote dev server.
  buildFeatures = [ "tauri/custom-protocol" ];
  nativeBuildInputs = [ pkgs.pkg-config pkgs.wrapGAppsHook3 pkgs.copyDesktopItems ];
  nativeCheckInputs = [ pkgs.clippy pkgs.rustfmt ];
  preCheck = ''
    cargo fmt --manifest-path src-tauri/Cargo.toml -- --check
  '';
  postCheck = ''
    cargo clippy --offline --locked --release --manifest-path src-tauri/Cargo.toml \
      --all-targets --target ${pkgs.stdenv.hostPlatform.rust.rustcTarget} \
      --features tauri/custom-protocol -j$NIX_BUILD_CORES -- -D warnings
  '';
  buildInputs = [
    pkgs.openssl webkit pkgs.glib-networking pkgs.gtk3
    pkgs.gst_all_1.gst-plugins-base pkgs.gst_all_1.gst-plugins-good
    pkgs.gst_all_1.gst-libav
  ];
  desktopItems = [ (pkgs.makeDesktopItem {
    name = "pimg";
    desktopName = "Pimg";
    comment = "Manage personal media in a Pimg library";
    exec = "pimg-desktop";
    icon = "pimg";
    categories = [ "Graphics" "Photography" ];
    terminal = false;
  }) ];
  postInstall = ''
    install -Dm644 src-tauri/icons/icon.png $out/share/icons/hicolor/512x512/apps/pimg.png
  '';
  meta = {
    description = "Pimg personal media library client";
    mainProgram = "pimg-desktop";
    platforms = lib.platforms.linux;
  };
}
