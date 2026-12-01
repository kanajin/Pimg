{ pkgs, desktop, server, hostPkgs ? pkgs }:
let
  # Synthetic keys are test fixtures, never a deployment certificate or host trust change.
  tls = hostPkgs.runCommand "pimg-linux-test-tls" { nativeBuildInputs = [ hostPkgs.openssl ]; } ''
    mkdir -p $out
    for kind in trusted untrusted; do
      openssl req -x509 -newkey rsa:2048 -nodes -days 3650 \
        -keyout $out/$kind.key -out $out/$kind.crt \
        -subj "/CN=Pimg Linux $kind test" \
        -addext 'subjectAltName=IP:127.0.0.1,DNS:localhost'
    done
  '';
  testKey = pkgs.writeText "pimg-linux-test-access" "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  proxyConfig = pkgs.writeText "pimg-linux-test-Caddyfile" ''
    {
      admin off
      auto_https off
    }
    https://127.0.0.1:8443 {
      bind 127.0.0.1
      tls ${tls}/trusted.crt ${tls}/trusted.key
      reverse_proxy 127.0.0.1:4317
    }
  '';
  untrustedProxyConfig = pkgs.writeText "pimg-linux-untrusted-Caddyfile" ''
    {
      admin off
      auto_https off
    }
    https://127.0.0.1:8444 {
      bind 127.0.0.1
      tls ${tls}/untrusted.crt ${tls}/untrusted.key
      reverse_proxy 127.0.0.1:4317
    }
  '';
  testHostPkgs = hostPkgs.extend (_: previous:
    hostPkgs.lib.optionalAttrs hostPkgs.stdenv.hostPlatform.isDarwin {
      nixos-test-driver = previous.nixos-test-driver.overrideAttrs (old: {
        patches = (old.patches or []) ++ [ ../../nix/test-driver-darwin-sockets.patch ];
      });
    });
in testHostPkgs.testers.runNixOSTest {
  name = "pimg-linux-desktop";
  nodes.machine = { ... }: {
    virtualisation.memorySize = 4096;
    virtualisation.cores = 2;
    virtualisation.diskSize = 8192;
    virtualisation.resolution = { x = 1440; y = 1000; };
    users.users.alice = { isNormalUser = true; uid = 1000; };
    services.xserver = {
      enable = true;
      displayManager.lightdm.enable = true;
      windowManager.icewm.enable = true;
    };
    services.displayManager = {
      autoLogin = { enable = true; user = "alice"; };
      defaultSession = "none+icewm";
    };
    fonts.packages = [ pkgs.noto-fonts-cjk-sans ];
    security.pki.certificateFiles = [ "${tls}/trusted.crt" ];
    xdg.portal = {
      enable = true;
      extraPortals = [ pkgs.xdg-desktop-portal-gtk ];
      config.common.default = [ "gtk" ];
    };
    environment.systemPackages = [
      desktop desktop.webkit pkgs.python3 pkgs.xdotool pkgs.curl
      pkgs.jq pkgs.ffmpeg-headless pkgs.scrot
    ];
    systemd.services.pimg-test = {
      wantedBy = [ "multi-user.target" ];
      environment = {
        PIMG_BIND = "127.0.0.1";
        PIMG_PORT = "4317";
        PIMG_LIBRARY = "/var/lib/pimg-test";
        PIMG_PUBLIC_ORIGINS = "https://127.0.0.1:8443,https://127.0.0.1:8444";
        PIMG_ACCESS_KEY_FILE = "${testKey}";
      };
      serviceConfig = {
        ExecStart = "${server}/bin/pimg-server";
        DynamicUser = true;
        StateDirectory = "pimg-test";
      };
    };
    systemd.services.pimg-proxy-test = {
      wantedBy = [ "multi-user.target" ];
      serviceConfig = {
        ExecStart = "${pkgs.caddy}/bin/caddy run --config ${proxyConfig} --adapter caddyfile";
        DynamicUser = true;
        StateDirectory = "pimg-proxy-test";
        Environment = "HOME=/var/lib/pimg-proxy-test";
      };
    };
    # Separate processes prevent same-SNI certificates sharing Caddy's cache.
    systemd.services.pimg-untrusted-proxy-test = {
      wantedBy = [ "multi-user.target" ];
      serviceConfig = {
        ExecStart = "${pkgs.caddy}/bin/caddy run --config ${untrustedProxyConfig} --adapter caddyfile";
        DynamicUser = true;
        StateDirectory = "pimg-untrusted-proxy-test";
        Environment = "HOME=/var/lib/pimg-untrusted-proxy-test";
      };
    };
  };
  testScript = ''
    import shlex

    start_all()
    machine.wait_for_x()
    machine.wait_for_file("/home/alice/.Xauthority")
    machine.wait_for_unit("pimg-proxy-test.service")
    machine.wait_for_unit("pimg-untrusted-proxy-test.service")
    machine.wait_until_succeeds("curl --fail -H 'Host: 127.0.0.1:8443' http://127.0.0.1:4317/api/health")
    machine.wait_until_succeeds("curl --fail https://127.0.0.1:8443/api/health")
    machine.wait_until_succeeds("curl --fail --cacert ${tls}/untrusted.crt https://127.0.0.1:8444/api/health")
    machine.fail("curl --fail https://127.0.0.1:8444/api/health")
    machine.succeed("install -o alice -g users -m644 ${../../crates/server/tests/fixtures/sample.png} /home/alice/linux-sample.png")
    user_env = "DISPLAY=:0 XAUTHORITY=/home/alice/.Xauthority DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus XDG_RUNTIME_DIR=/run/user/1000"
    def as_user(command):
        return "su - alice -c " + shlex.quote(user_env + " " + command)

    machine.succeed(as_user("env TAURI_WEBVIEW_AUTOMATION=true WebKitWebDriver --host=127.0.0.1 --port=4444 > /home/alice/webdriver.log 2>&1 &"))
    machine.wait_for_open_port(4444)
    try:
        machine.succeed(as_user("env PIMG_LINUX_RESOURCE_CHECK=1 PIMG_LINUX_SEEK_CHECK=1 python3 ${./linux-smoke.py} ${desktop}/bin/pimg-desktop"), timeout=600)
        machine.succeed("systemctl stop pimg-proxy-test")
        machine.succeed(as_user("python3 ${./linux-upload-proxy.py} ${tls}/trusted.crt ${tls}/trusted.key /home/alice/upload-gate > /home/alice/linux-upload-proxy.log 2>&1 &"))
        machine.wait_until_succeeds("curl --fail https://127.0.0.1:8443/api/health")
        machine.succeed(as_user("python3 ${./linux-upload-close.py} ${desktop}/bin/pimg-desktop ${./linux-smoke.py}"), timeout=300)
        copy_check = """
    import hashlib, json
    from pathlib import Path
    home = Path('/home/alice')
    library = Path('/var/lib/pimg-test')
    result = json.loads((home/'linux-result.json').read_text())
    verified = []
    for edit in result['editing']:
        for state in ['saved', 'restored']:
            asset = edit[state]
            files = [library / location['path'] for location in asset['locations']]
            assert len(files) == 2 and len({f.stat().st_ino for f in files}) == 2
            assert all(hashlib.sha256(f.read_bytes()).hexdigest() == asset['sha256'] for f in files)
            verified.append({'kind':edit['kind'], 'state':state, 'asset':asset['id'], 'copies':2, 'sha256':asset['sha256']})
    (home/'linux-editing-copies.json').write_text(json.dumps(verified, indent=2))
    """
        machine.succeed("python3 -c " + shlex.quote(copy_check))
    finally:
        machine.screenshot("linux-final-screen")
        for filename in ["linux-seek-repetition.json", "linux-seek-user-pause.json", "linux-seek-failure.png"]:
            if machine.execute("test -f /home/alice/" + filename)[0] == 0:
                machine.copy_from_machine("/home/alice/" + filename, filename)
        machine.execute("test ! -f /home/alice/upload-gate/events.jsonl || cp /home/alice/upload-gate/events.jsonl /home/alice/linux-upload-events.jsonl")
        for filename in ["linux-upload-result.json", "linux-upload-partial.json", "linux-upload-events.jsonl", "linux-upload-proxy.log", "linux-upload-close-cancel.png", "linux-upload-close-confirm.png", "linux-upload-quit-cancel.png", "linux-upload-quit-confirm.png", "linux-upload-close-confirm-pending.png", "linux-upload-quit-confirm-pending.png", "linux-upload-resumed.png", "linux-upload-failure.png"]:
            if machine.execute("test -f /home/alice/" + filename)[0] == 0:
                machine.copy_from_machine("/home/alice/" + filename, filename)
        machine.execute("journalctl -b -u pimg-test > /home/alice/server.log")
        machine.copy_from_machine("/home/alice/webdriver.log", "webdriver.log")
        machine.copy_from_machine("/home/alice/server.log", "server.log")
        for filename in ["linux-memory.json", "linux-normal-reopened.png", "linux-editing-copies.json", "linux-editing-observations.json", "linux-edit-image.png", "linux-edit-audio.png", "linux-edit-video.png", "linux-native-timeout.png", "linux-file-selection.png", "linux-media-observations.json", "linux-native-imported.png", "linux-connections.png", "linux-library.png", "linux-file-chooser.png", "linux-audio-playing.png", "linux-video-playing.png", "linux-close-confirmation.png", "linux-quit-confirmation.png", "linux-normal-start.png", "normal-start.log", "linux-failure.png", "linux-result.json", "linux-diagnostic.json"]:
            if machine.execute("test -f /home/alice/" + filename)[0] == 0:
                machine.copy_from_machine("/home/alice/" + filename, filename)
        machine.execute("pkill -u alice -f WebKitWebDriver || true")
        machine.execute("pkill -u alice -f linux-upload-proxy || true")
        machine.execute("pkill -u alice -f pimg-desktop || true")
  '';
}
