# Dynmap — Forge 1.12.2 Hard Fork

A hard fork of [Dynmap](https://github.com/webbukkit/dynmap) (dynamic web mapping for Minecraft
servers), stripped down to support **Minecraft 1.12.2 on Forge only**. All other platform modules
(Spigot/Bukkit, Fabric, Forge 1.14+) have been removed.

## Repository layout

- `DynmapCore/` — shared core implementation (HD map rendering pipeline, embedded web server,
  storage backends, marker system)
- `DynmapCoreAPI/` — shared public API
- `forge-1.12.2/` — the Forge 1.12.2 mod implementation (the only buildable module)
- `libs/s3lite/` — vendored `s3lite` jars/poms used by the S3 storage backend (the original
  JitPack upstream is gone)

The Forge module compiles the `DynmapCore` + `DynmapCoreAPI` sources directly (see the
`sourceSets` block in `forge-1.12.2/build.gradle`), so there are no separate builds for the
core modules.

## Building

**JDK 8 is required** — the legacy toolchain (Gradle 5.6.4 + ForgeGradle 2.3) does not run on
newer JDKs.

```bash
./gradlew build
```

The final reobfuscated mod jar is produced as `Dynmap-<version>-forge-1.12.2.jar`
(internals under `forge-1.12.2/build/`, final jar copied to `target/`).

For IDE development, generate a workspace with `./gradlew setupDecompWorkspace`
(and `./gradlew idea` / `./gradlew eclipse` as needed).

## Installing

Drop the built jar into the `mods/` folder of a Minecraft 1.12.2 Forge server or client.
Dynmap creates its `dynmap/` data folder and `dynmap-web/` resources on first run and serves
the map via its embedded web server (port 8123 by default — see `configuration.txt`).

## Notes

- Map updates are pushed to the web UI over a **WebSocket server** (Java-WebSocket, default port
  8124, configurable via `websocket-port` in configuration.txt; set to 0 to disable, in which case
  the web UI falls back to polling the update endpoint). Clients authenticate with a single-use
  token from `up/wstoken`, bound to their web session.
- The `runServer`/`runClient` dev-environment tasks are **not maintained** in this fork.
- The `io.github.linktosriram.s3lite` dependency (S3 map storage) is vendored in `libs/s3lite/`
  as version `0.0.2`; the original JitPack repository no longer exists.