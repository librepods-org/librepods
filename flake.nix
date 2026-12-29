{
  description = "AirPods liberated from Apple's ecosystem";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
    crane.url = "github:ipetkov/crane";
    flake-parts.url = "github:hercules-ci/flake-parts";
    flake-compat.url = "https://flakehub.com/f/edolstra/flake-compat/1.tar.gz";
    systems.url = "github:nix-systems/default";
    treefmt-nix.url = "github:numtide/treefmt-nix";
  };

  outputs =
    inputs@{
      self,
      crane,
      flake-parts,
      systems,
      ...
    }:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = import systems;
      imports = [
        inputs.treefmt-nix.flakeModule
      ];

      perSystem =
        {
          self',
          pkgs,
          lib,
          ...
        }:
        let
          buildInputs = with pkgs; [
            bluez
            cairo
            dbus
            gdk-pixbuf
            glib
            graphene
            gtk4
            libadwaita
            libpulseaudio
            pango
            wayland
          ];

          nativeBuildInputs = with pkgs; [
            gobject-introspection
            pkg-config
            wrapGAppsHook4
          ];

          craneLib = crane.mkLib pkgs;
          unfilteredRoot = ./linux-rust/.;
          src = lib.fileset.toSource {
            root = unfilteredRoot;
            fileset = lib.fileset.unions [
              # Default files from crane (Rust and Cargo workspace files, including crates/)
              (craneLib.fileset.commonCargoSources unfilteredRoot)
              (lib.fileset.maybeMissing ./linux-rust/assets)
              (lib.fileset.maybeMissing ./linux-rust/flatpak)
            ];
          };

          commonArgs = {
            inherit buildInputs nativeBuildInputs src;
            strictDeps = true;
            cargoExtraArgs = "--workspace";
          };

          cargoArtifacts = craneLib.buildDepsOnly commonArgs;

          librepods = craneLib.buildPackage (
            commonArgs
            // {
              inherit cargoArtifacts;
              doCheck = true;

              postInstall = ''
                install -Dm644 assets/icon.png \
                  "$out/share/icons/hicolor/256x256/apps/me.kavishdevar.librepods.png"
                install -Dm644 assets/me.kavishdevar.librepods.desktop \
                  "$out/share/applications/me.kavishdevar.librepods.desktop"
                install -Dm644 flatpak/me.kavishdevar.librepods.metainfo.xml \
                  "$out/share/metainfo/me.kavishdevar.librepods.metainfo.xml"
              '';

              meta = {
                description = "AirPods liberated from Apple's ecosystem";
                homepage = "https://github.com/kavishdevar/librepods";
                license = pkgs.lib.licenses.agpl3Only;
                maintainers = [ "kavishdevar" ];
                platforms = pkgs.lib.platforms.linux;
                mainProgram = "librepods";
              };
            }
          );
        in
        {
          checks = {
            inherit librepods;
            librepods-clippy = craneLib.cargoClippy (
              commonArgs
              // {
                inherit cargoArtifacts;
                cargoClippyExtraArgs = "--workspace --all-targets -- -D warnings";
              }
            );
          };

          packages.default = librepods;
          apps.default = {
            type = "app";
            program = lib.getExe librepods;
          };

          devShells.default = craneLib.devShell {
            name = "librepods-dev";
            checks = self'.checks;

            # NOTE: cargo and rustc are provided by default.
            packages = with pkgs; [
              appstream
              desktop-file-utils
              just
              rust-analyzer
            ];

            LD_LIBRARY_PATH = lib.makeLibraryPath buildInputs;
          };

          treefmt = {
            programs.nixfmt.enable = pkgs.lib.meta.availableOn pkgs.stdenv.buildPlatform pkgs.nixfmt-rfc-style.compiler;
            programs.nixfmt.package = pkgs.nixfmt-rfc-style;
          };
        };
    };
}
