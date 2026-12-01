{
  description = "Pimg development tools";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  outputs = { self, nixpkgs }:
    let
      systems = [ "aarch64-darwin" "x86_64-darwin" "x86_64-linux" "aarch64-linux" ];
      eachSystem = nixpkgs.lib.genAttrs systems;
    in {
      packages = eachSystem (system:
        let pkgs = import nixpkgs { inherit system; };
        in (import ./nix/packages.nix { inherit pkgs; })
          // nixpkgs.lib.optionalAttrs pkgs.stdenv.hostPlatform.isLinux {
            builder-image = import ./nix/builder-image.nix {
              buildPkgs = pkgs;
              targetPkgs = pkgs;
            };
            amd64-builder-image = import ./nix/builder-image.nix {
              buildPkgs = pkgs;
              targetPkgs = import nixpkgs { system = "x86_64-linux"; };
            };
          }
          # NAS source snapshots intentionally omit the independent desktop app.
          // nixpkgs.lib.optionalAttrs (pkgs.stdenv.hostPlatform.isLinux
            && builtins.pathExists ./apps/desktop/package.nix) {
            desktop = import ./apps/desktop/package.nix { inherit pkgs; };
          });
      checks = (nixpkgs.lib.genAttrs [ "aarch64-linux" "x86_64-linux" ] (system: {
        container = import ./nix/container-test.nix {
          pkgs = import nixpkgs { inherit system; };
          packages = self.packages.${system};
        };
      } // nixpkgs.lib.optionalAttrs (builtins.pathExists ./apps/desktop/linux-test.nix) {
        desktop = import ./apps/desktop/linux-test.nix {
          pkgs = import nixpkgs { inherit system; };
          inherit (self.packages.${system}) desktop server;
        };
      })) // {
        aarch64-darwin.container = import ./nix/container-test.nix {
          pkgs = import nixpkgs { system = "aarch64-linux"; };
          hostPkgs = import nixpkgs { system = "aarch64-darwin"; };
          packages = self.packages.aarch64-linux;
        };
      } // nixpkgs.lib.optionalAttrs (builtins.pathExists ./apps/desktop/linux-test.nix) {
        aarch64-darwin.desktop = import ./apps/desktop/linux-test.nix {
          pkgs = import nixpkgs { system = "aarch64-linux"; };
          hostPkgs = import nixpkgs { system = "aarch64-darwin"; };
          inherit (self.packages.aarch64-linux) desktop server;
        };
      };
      devShells = eachSystem (system:
        let pkgs = import nixpkgs { inherit system; };
        in {
          default = pkgs.mkShell {
            packages = with pkgs; [ cargo cargo-tauri rustc rustfmt clippy pkg-config nodejs_22 ffmpeg-headless vips openssl caddy sqlite docker-compose actionlint curl jq ];
            buildInputs = pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
              pkgs.webkitgtk_4_1 pkgs.glib-networking pkgs.gtk3
              pkgs.gst_all_1.gst-plugins-base pkgs.gst_all_1.gst-plugins-good
              pkgs.gst_all_1.gst-libav
            ];
          };
        });
    };
}
