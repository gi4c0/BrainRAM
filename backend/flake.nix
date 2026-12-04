{
  description = "BrainRAM sync server";

  inputs.nixpkgs.url = "github:nixos/nixpkgs/nixos-26.05";

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "aarch64-darwin"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in
    {
      packages = forAllSystems (pkgs: {
        default = pkgs.rustPlatform.buildRustPackage {
          pname = "brainram-server";
          version = self.shortRev or self.dirtyShortRev or "dev";
          src = pkgs.lib.fileset.toSource {
            root = ./.;
            fileset = pkgs.lib.fileset.unions [
              ./Cargo.toml
              ./Cargo.lock
              ./migrations
              ./src
            ];
          };
          cargoLock.lockFile = ./Cargo.lock;
          # aws-lc-sys (rustls crypto) builds C sources.
          nativeBuildInputs = [ pkgs.cmake ];
          # Integration tests need a running Postgres.
          doCheck = false;
          meta.mainProgram = "brainram-server";
        };
      });

      # Runs the server against a local PostgreSQL (peer auth over the Unix socket).
      # Migrations apply at startup.
      nixosModules.default =
        {
          config,
          lib,
          pkgs,
          ...
        }:
        let
          cfg = config.services.brainram;
          name = "brainram";
        in
        {
          options.services.brainram = {
            enable = lib.mkEnableOption "BrainRAM sync server";

            package = lib.mkOption {
              type = lib.types.package;
              default = self.packages.${pkgs.stdenv.hostPlatform.system}.default;
              description = "Server package.";
            };

            listenAddress = lib.mkOption {
              type = lib.types.str;
              default = "127.0.0.1:8080";
              description = "BIND_ADDR. Plain HTTP: put a TLS reverse proxy or tunnel in front.";
            };

            dataDir = lib.mkOption {
              type = lib.types.path;
              default = "/var/lib/brainram";
              description = "DATA_DIR: blobs and in-flight uploads.";
            };

            environmentFile = lib.mkOption {
              type = lib.types.path;
              description = "Env file with JWT_SECRET (>= 32 bytes, e.g. `openssl rand -hex 32`).";
            };

            settings = lib.mkOption {
              type = lib.types.attrsOf lib.types.str;
              default = { };
              example = {
                REGISTRATION_OPEN = "true";
                RUST_LOG = "debug";
              };
              description = "Extra environment variables (see backend/README.md).";
            };
          };

          config = lib.mkIf cfg.enable {
            users.users.${name} = {
              isSystemUser = true;
              group = name;
            };
            users.groups.${name} = { };

            services.postgresql = {
              enable = true;
              ensureDatabases = [ name ];
              ensureUsers = [
                {
                  inherit name;
                  ensureDBOwnership = true;
                }
              ];
            };

            systemd.tmpfiles.rules = [ "d ${cfg.dataDir} 0700 ${name} ${name} -" ];

            systemd.services.brainram = {
              description = "BrainRAM sync server";
              wantedBy = [ "multi-user.target" ];
              after = [
                "network-online.target"
                "postgresql-setup.service"
              ];
              wants = [ "network-online.target" ];
              requires = [ "postgresql-setup.service" ];

              environment = {
                BIND_ADDR = cfg.listenAddress;
                DATABASE_URL = "postgres:///${name}?host=/run/postgresql&user=${name}";
                DATA_DIR = cfg.dataDir;
                RUST_LOG = "info";
              }
              // cfg.settings;

              serviceConfig = {
                ExecStart = lib.getExe cfg.package;
                EnvironmentFile = cfg.environmentFile;
                User = name;
                Group = name;
                Restart = "on-failure";
                RestartSec = 5;

                ReadWritePaths = [ cfg.dataDir ];
                ProtectSystem = "strict";
                ProtectHome = true;
                PrivateTmp = true;
                PrivateDevices = true;
                NoNewPrivileges = true;
                ProtectKernelTunables = true;
                ProtectKernelModules = true;
                ProtectControlGroups = true;
                RestrictAddressFamilies = [
                  "AF_UNIX"
                  "AF_INET"
                  "AF_INET6"
                ];
                RestrictNamespaces = true;
                LockPersonality = true;
                MemoryDenyWriteExecute = true;
                SystemCallArchitectures = "native";
                UMask = "0077";
              };
            };
          };
        };
    };
}
