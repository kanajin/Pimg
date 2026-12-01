{ pkgs, packages, hostPkgs ? pkgs }:
let
  arch = pkgs.stdenv.hostPlatform.parsed.cpu.name;
  # Darwin inherits O_NONBLOCK from the listener; the pinned driver expects
  # blocking accepted sockets for its shell protocol. Keep this fix test-local.
  testHostPkgs = hostPkgs.extend (_: previous:
    hostPkgs.lib.optionalAttrs hostPkgs.stdenv.hostPlatform.isDarwin {
      nixos-test-driver = previous.nixos-test-driver.overrideAttrs (old: {
        patches = (old.patches or []) ++ [ ./test-driver-darwin-sockets.patch ];
      });
    });
in testHostPkgs.testers.runNixOSTest {
  name = "pimg-container";
  nodes.machine = { ... }: {
    virtualisation.docker.enable = true;
    virtualisation.memorySize = 4096;
    virtualisation.cores = 2;
    virtualisation.diskSize = 8192;
    environment.systemPackages = [ pkgs.docker-compose pkgs.curl pkgs.openssl pkgs.jq ];
  };
  testScript = ''
    import json
    import shlex

    start_all()
    machine.wait_for_unit("docker.service")
    machine.succeed("docker load -i ${packages.builder-image}")
    machine.succeed("mkdir -p /builder-output && chown 1000:1000 /builder-output")
    builder = "docker run --rm --network none --cap-drop ALL --security-opt no-new-privileges --memory 2560m --memory-swap 2560m --cpuset-cpus 0 --ulimit nproc=256:256 -v /builder-output:/out pimg-builder:0.1.0-${arch} -c "
    expression = 'builtins.derivation { name = "builder-smoke"; system = "${pkgs.stdenv.hostPlatform.system}"; builder = "${pkgs.bash}/bin/bash"; args = [ "-c" "${pkgs.coreutils}/bin/mkdir -p $out; echo pimg-builder-ok > $out/result" ]; }'
    command = "test $(id -u) = 1000 && test $(ulimit -u) = 256 && mkdir -p $HOME && nix store verify --all --no-trust && result=$(nix build --offline --no-link --print-out-paths --expr " + shlex.quote(expression) + ") && cp $result/result /out/result && chown 1000:1000 /out/result"
    machine.succeed(builder + shlex.quote(command), timeout=180)
    assert machine.succeed("cat /builder-output/result").strip() == "pimg-builder-ok"
    assert machine.succeed("stat -c %u:%g /builder-output/result").strip() == "1000:1000"
    # Exercise the shipped script against a tiny offline flake, including its
    # read-only source mount, artifact checksums, ownership and no-overwrite guard.
    machine.succeed("mkdir -p /builder-source/deploy /script-output && chown 1000:1000 /script-output && cp ${../deploy/build-in-container.sh} /builder-source/deploy/build-in-container.sh")
    fixture = '{ outputs = { self }: { packages.${pkgs.stdenv.hostPlatform.system} = let artifact = builtins.derivation { name = "script-fixture"; system = "${pkgs.stdenv.hostPlatform.system}"; builder = "${pkgs.bash}/bin/bash"; args = [ "-c" "echo pimg-script-artifact > $out" ]; }; in { image = artifact; proxy-image = artifact; }; }; }'
    machine.succeed("printf %s " + shlex.quote(fixture) + " > /builder-source/flake.nix")
    script_run = "docker run --rm --network none --cap-drop ALL --security-opt no-new-privileges --memory 2560m --memory-swap 2560m --cpuset-cpus 0 --ulimit nproc=256:256 --mount type=volume,src=pimg-test-builder-cache,dst=/nix -v /builder-source:/source:ro -v /script-output:/out pimg-builder:0.1.0-${arch} /source/deploy/build-in-container.sh"
    machine.succeed(script_run, timeout=180)
    machine.succeed("cd /script-output && sha256sum -c SHA256SUMS && cmp image.tar.gz proxy-image.tar.gz")
    assert machine.succeed("stat -c %u:%g /script-output/image.tar.gz").strip() == "1000:1000"
    machine.fail(script_run, timeout=180)
    machine.succeed("cd /script-output && sha256sum -c SHA256SUMS")
    machine.succeed("docker load -i ${packages.image}")
    machine.succeed("docker load -i ${packages.proxy-image}")
    machine.succeed("mkdir -p /test/secrets /test/tls /library /archives && chown 1000:1000 /library /archives /test/secrets && chmod 700 /test/secrets")
    machine.succeed("cp ${../deploy/compose.yaml} /test/compose.yaml && cp ${../deploy/Caddyfile} /test/Caddyfile")
    machine.succeed("printf '%s' '${builtins.concatStringsSep "" (builtins.genList (_: "0123456789abcdef") 4)}' > /test/secrets/pimg-access.key")
    machine.succeed("openssl req -x509 -newkey rsa:2048 -nodes -keyout /test/tls/server.key -out /test/tls/server.crt -days 1 -subj /CN=localhost -addext subjectAltName=DNS:localhost,IP:127.0.0.1")
    machine.succeed("chown 1000:1000 /test/secrets/pimg-access.key /test/tls/server.key && chmod 600 /test/secrets/pimg-access.key /test/tls/server.key")
    machine.succeed("printf '%s\\n' 'PIMG_UID=1000' 'PIMG_GID=1000' 'PIMG_LIBRARY_PATH=/library' 'PIMG_PUBLIC_ORIGINS=https://localhost:8443, https://127.0.0.1:8443' 'PIMG_IMAGE=pimg-server:0.1.0-${arch}' 'PIMG_PROXY_IMAGE=pimg-proxy:0.1.0-${arch}' > /test/.env")
    compose = "docker-compose --project-directory /test -p pimg -f /test/compose.yaml "
    machine.succeed(compose + "config --quiet")
    curl = "curl --silent --show-error --cacert /test/tls/server.crt "
    base = "https://localhost:8443"
    try:
        machine.succeed(compose + "up -d --pull never")
        machine.wait_until_succeeds(curl + "--fail " + base + "/api/health", timeout=120)
        machine.succeed(curl + "--fail " + base + " | grep '<title>Pimg'")
        assert machine.succeed(curl + "-o /dev/null -w '%{http_code}' " + base + "/api/assets").strip() == "401"
        payload = json.dumps({"access_key": "0123456789abcdef" * 4})
        machine.succeed(curl + "--fail -c /test/cookies -H 'Content-Type: application/json' -H 'x-pimg-request: 1' --data " + shlex.quote(payload) + " " + base + "/api/auth/session")
        auth = curl + "--fail -b /test/cookies "
        imported = json.loads(machine.succeed(auth + "-H 'x-pimg-request: 1' -F 'file=@${../crates/server/tests/fixtures/sample.png};filename=sample.png' " + base + "/api/import"))
        asset = imported["asset"]
        url = base + "/api/assets/" + asset["id"]
        machine.wait_until_succeeds(auth + url + " | jq -e '.thumbnail == \"ready\"'", timeout=60)
        machine.succeed(auth + url + "/thumbnail -o /test/thumb.jpg && test -s /test/thumb.jpg")
        assert machine.succeed(auth + "-r 0-15 -o /test/range -w '%{http_code}' " + url + "/original").strip() == "206"
        assert machine.succeed("stat -c %s /test/range").strip() == "16"
        machine.succeed("cmp ${../crates/server/tests/fixtures/sample.png} " + shlex.quote("/library/" + asset["path"]))
        identifier = machine.succeed(compose + "ps -q pimg").strip()
        config = json.loads(machine.succeed("docker inspect " + identifier))[0]
        assert config["Config"]["User"] == "1000:1000"
        assert config["HostConfig"]["ReadonlyRootfs"]
        assert config["HostConfig"]["Memory"] == 1073741824
        assert config["HostConfig"]["CpusetCpus"] == "0"
        assert {"Name": "nproc", "Soft": 256, "Hard": 256} in config["HostConfig"]["Ulimits"]
        assert not config["HostConfig"]["PortBindings"]
        machine.fail("curl --fail --max-time 2 http://127.0.0.1:4317/api/health")
        machine.succeed(compose + "restart pimg")
        machine.wait_until_succeeds(auth + url, timeout=60)
        # Stop before offline backup; containers use exactly the packaged CLI.
        machine.succeed(compose + "stop pimg")
        cli = "docker run --rm --network none --read-only --user 1000:1000 --tmpfs /tmp -v /library:/library -v /archives:/archives pimg-server:0.1.0-${arch} "
        machine.succeed(cli + "--backup /library /archives/snapshot")
        machine.succeed(cli + "--verify-backup /archives/snapshot")
        machine.succeed(cli + "--restore /archives/snapshot /archives/restored")
        machine.succeed("cmp ${../crates/server/tests/fixtures/sample.png} " + shlex.quote("/archives/restored/" + asset["path"]))
    finally:
        machine.log(machine.succeed(compose + "logs --no-color"))
        machine.succeed(compose + "down")
    # Run the exact NAS acceptance script, not just equivalent test commands.
    machine.succeed("mkdir -p /usr/local/bin && ln -s $(command -v docker) /usr/local/bin/docker && ln -s $(command -v docker-compose) /usr/local/bin/docker-compose")
    machine.succeed("mkdir -p /volume1/docker/pimg-test/deployment /volume1/docker/pimg-test/source/crates/server/tests/fixtures /volume1/docker/pimg-test/build-20261110T000000Z/output && chown 1000:1000 /volume1/docker/pimg-test")
    machine.succeed("cp ${../deploy/compose.yaml} /volume1/docker/pimg-test/deployment/compose.yaml && cp ${../deploy/Caddyfile} /volume1/docker/pimg-test/deployment/Caddyfile && cp ${../crates/server/tests/fixtures/sample.png} /volume1/docker/pimg-test/source/crates/server/tests/fixtures/sample.png")
    machine.succeed("cp ${packages.image} /volume1/docker/pimg-test/build-20261110T000000Z/output/image.tar.gz && cp ${packages.proxy-image} /volume1/docker/pimg-test/build-20261110T000000Z/output/proxy-image.tar.gz")
    machine.succeed("cd /volume1/docker/pimg-test/build-20261110T000000Z/output && sha256sum image.tar.gz proxy-image.tar.gz > SHA256SUMS")
    machine.succeed("sh ${../deploy/nas-smoke.sh} build-20261110T000000Z", timeout=240)
    machine.succeed("jq -e '.passed' /volume1/docker/pimg-test/smoke-build-20261110T000000Z-*/result.json")
    machine.succeed("grep 'PASS:' /volume1/docker/pimg-test/smoke-build-20261110T000000Z-*/run.log")
    assert machine.succeed("docker ps -q").strip() == ""
    # Exact persistent trial scripts: CA isolation, two bindings, renewal,
    # immutable images, no-overwrite and failed-start cleanup.
    machine.succeed("ip address add 192.168.1.4/32 dev lo")
    trial = "/volume1/docker/pimg-test/service"
    service = "sh ${../deploy/nas-service.sh} "
    machine.succeed("printf 'exit 23\\n' > /volume1/docker/pimg-test/nas-certificates.sh")
    machine.fail(service + "install build-20261110T000000Z", timeout=120)
    machine.succeed("jq -e '.failed and .cleanup_complete and (.running == false)' " + trial + "/result.json")
    assert machine.succeed("docker ps -q").strip() == ""
    machine.succeed("test ! -e " + trial + "/.env && test ! -d " + trial + "/library && mv " + trial + " " + trial + "-failed-before-start")
    machine.succeed("cp ${../deploy/nas-certificates.sh} /volume1/docker/pimg-test/nas-certificates.sh")
    machine.succeed(service + "install build-20261110T000000Z || { cat " + trial + "/run.log; cat " + trial + "/failure-containers.log; exit 1; }", timeout=120)
    machine.succeed("jq -e '.running and .local_tls_auth and .lan_tls' " + trial + "/result.json")
    trial_compose = "docker-compose --project-directory " + trial + " -p pimg-trial -f " + trial + "/compose.yaml -f " + trial + "/lan.yaml "
    identifier = machine.succeed(trial_compose + "ps -q proxy").strip()
    proxy_config = json.loads(machine.succeed("docker inspect " + identifier))[0]
    bindings = proxy_config["HostConfig"]["PortBindings"]["18443/tcp"]
    assert {item["HostIp"] for item in bindings} == {"127.0.0.1", "192.168.1.4"}
    assert all(item["HostPort"] == "18443" for item in bindings)
    assert all(mount["Source"] != trial + "/ca" for mount in proxy_config["Mounts"])
    assert machine.succeed("stat -c %u:%a " + trial + "/ca/ca.key").strip() == "0:600"
    assert machine.succeed("stat -c %u:%a " + trial + "/ca").strip() == "0:700"
    machine.succeed("grep '^PIMG_IMAGE=sha256:' " + trial + "/.env")
    machine.fail(service + "install build-20261110T000000Z")
    machine.succeed("curl --fail --cacert " + trial + "/public/pimg-ca.crt https://192.168.1.4:18443/api/health")
    machine.succeed("curl --fail --noproxy '*' --connect-to 100.64.0.2:18443:127.0.0.1:18443 --cacert " + trial + "/public/pimg-ca.crt https://100.64.0.2:18443/api/health")
    machine.fail("curl --fail --max-time 5 --noproxy '*' --connect-to 192.168.1.5:18443:127.0.0.1:18443 --cacert " + trial + "/public/pimg-ca.crt https://192.168.1.5:18443/api/health")
    old_ca = machine.succeed("sha256sum " + trial + "/public/pimg-ca.crt")
    old_leaf = machine.succeed("sha256sum " + trial + "/tls/server.crt")
    machine.succeed(service + "renew", timeout=120)
    assert machine.succeed("sha256sum " + trial + "/public/pimg-ca.crt") == old_ca
    assert machine.succeed("sha256sum " + trial + "/tls/server.crt") != old_leaf
    machine.succeed(service + "stop")
    assert machine.succeed("docker ps -q").strip() == ""
    machine.succeed("cp " + trial + "/lan.yaml " + trial + "/lan.saved && sed -i 's/192.168.1.4/192.168.1.5/' " + trial + "/lan.yaml")
    machine.fail(service + "start", timeout=120)
    assert machine.succeed("docker ps -q").strip() == ""
    machine.succeed("jq -e '.failed and (.running == false)' " + trial + "/result.json")
    machine.succeed("mv " + trial + "/lan.saved " + trial + "/lan.yaml")
    machine.succeed(service + "start", timeout=120)
    machine.succeed(service + "status")
    machine.succeed(service + "stop")
    assert machine.succeed("docker ps -q").strip() == ""
  '';
}
