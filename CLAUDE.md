# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is a hard fork of Dynmap (a dynamic web mapping plugin/mod for Minecraft servers) that
targets **Minecraft 1.12.2 on Forge ONLY**. All other platforms/versions (Spigot/Bukkit,
Fabric, Forge 1.14+) have been removed from the codebase and build system.

## Build Commands

```bash
# Build the mod (JDK 8 required - set JAVA_HOME accordingly)
./gradlew build
```

The reobfuscated mod jar (`Dynmap-<version>-forge-1.12.2.jar`) ends up in the `target/`
directory; intermediates land in `forge-1.12.2/build/`.

**JDK Requirements:**
- JDK 8 ONLY — Gradle 5.6.4 + ForgeGradle 2.3 do not work on newer JDKs

**Build notes:**
- The toolchain is legacy by necessity: Gradle 5.6.4 wrapper + ForgeGradle 2.3-SNAPSHOT
  (resolved from repo.spongepowered.org) + shadow plugin 2.0.4
- `gradle.properties` sets `org.gradle.parallel=false` and `org.gradle.daemon=false` — do not change these
- `snakeyaml` is pinned at 1.23 intentionally — newer versions break on Windows-encoded config files
- The `io.github.linktosriram.s3lite` dependency is vendored in `libs/s3lite/` (version 0.0.2) —
  its original JitPack upstream is gone; do not point back at JitPack
- **Web updates are WebSocket-pushed** (no more AJAX polling by default): `DynmapWebSocketServer`
  (org.dynmap.web, Java-WebSocket 1.5.7, shaded+relocated with slf4j-api) listens on `websocket-port`
  (default 8124; 0 = disabled). `InternalClientUpdateComponent.writeUpdates()` broadcasts each cycle;
  clients subscribe per world with a single-use token from `WsTokenServlet` (`/up/wstoken`) and get
  the same filtered JSON the old `ClientUpdateServlet` produced (`ClientUpdateServlet.buildUpdateResponse`
  is shared by both paths). map.js: `startWebSocket()`/`processUpdate()`; polling remains as fallback
  when `websocketport <= 0`. Chat messages are delivered **event-driven**: `MapManager.pushUpdate`
  requests a coalesced immediate flush (`InternalClientUpdateComponent.requestFlushUpdates()`,
  scheduled on the server thread next tick) instead of waiting for the cycle. The WS protocol also
  carries `view` (client's current view rect → render prioritization for what viewers look at) and
  `rendering` (tiles currently being rendered → pulsing overlay rectangles on the map). Full renders
  are ordered in rings from the world origin (`RenderTileQueue` in MapManager).
- **Update-render pacing is event-driven, not interval-based**: `AsynchronousQueue` (the update
  tile queue) dequeues as fast as `tiles-rendered-at-once` in-flight single-tile jobs allow — there
  is deliberately NO fixed inter-dequeue sleep anymore (the old `renderinterval` pacing trickled
  tiles out ~1/second even with a backlog). Concurrency is bounded by `tiles-rendered-at-once`
  (pendinglimit) and the blocking queue take; each tile's chunk cache fetch is a sync round-trip
  to the server thread (`createMapChunkCache`), which is the real throughput ceiling.
  **On-demand rendering**: when `MapStorageResourceHandler` serves a blank placeholder because a
  base tile is missing, it calls `MapManager.requestTileRender()` to enqueue that tile immediately
  — so areas the web viewer is looking at fill in without waiting for touch/invalidation batching
  (which lags up to 30s via `MapTypeState`'s pending→active cycle). `render-debug: true` also logs
  tiles abandoned for missing chunk data ("no chunk data available"), which otherwise look like
  silent stalls.
- **Tile request overlay (client-side)**: `DynmapTileLayer.createTile` (dynmaputils.js) marks every
  tile image request with a blue dashed rectangle (`noteTileRequest`; bounds derived from the
  Leaflet tile coords via the map CRS - no dynmap tile-name math), removed on load/error or by a
  5s TTL; `clearTileRequests()` runs on map/world switch (map.js `selectMapAndPan`). Complements
  the server-pushed orange `rendering` feedback: blue = requested, orange = being rendered.
- **Access transformer location matters**: FML 1.12.2 (`ModAccessTransformer.addJar`) only looks
  for `FMLAT`-referenced cfg files under `META-INF/` inside the jar (the manifest value is a
  space-separated list of file names). `dynmap_at.cfg` must therefore exist at
  `src/main/resources/META-INF/dynmap_at.cfg` — with it only at the resource root, no AT rules
  load and the mod crashes at runtime with `IllegalAccessError` on `Biome.biomeName`. Keep the
  root copy too: ForgeGradle applies it at build time (that's what makes the private MC fields
  visible during compilation).
- The `runServer`/`runClient` tasks are not maintained/tested in this fork

## Architecture

### Module Structure

- `DynmapCoreAPI/` — public API for the mod (markers, mod support, rendering). The `org.dynmap.renderer`
  package defines `DynmapBlockState` — the central block state abstraction used everywhere.
- `DynmapCore/` — internal shared implementation (NOT stable - subject to breaking changes)
- `forge-1.12.2/` — the Forge 1.12.2 mod; the only Gradle module. Entry point: `DynmapMod.java`.
  Its `sourceSets` pull in the `DynmapCore` and `DynmapCoreAPI` sources/resources via relative
  paths (`../DynmapCore/src/main/java` etc.), so those modules have no build files of their own.

### Dependency Flow
```
DynmapCoreAPI (public API)
    ↓
DynmapCore (internal implementation)
    ↓
forge-1.12.2 (platform entry point)
```

### Key Components in DynmapCore

- `DynmapCore.java` — main coordination hub; bootstrapped by the Forge module
- `MapManager.java` — tile rendering orchestration; owns the render thread pool and `FullWorldRenderState` queue
- `hdmap/` — HD map rendering pipeline:
  - `IsoHDPerspective` — isometric raytrace engine (the hot rendering path)
  - `HDBlockModels` / `HDScaledBlockModels` — block geometry (patch/volumetric/scaled models)
  - `TexturePack` / `TexturePackLoader` — texture resolution from resource packs
  - `hdmap/renderer/` — custom block renderers (stairs, fences, doors, etc.) implementing `CustomRenderer`
  - Shaders (`DefaultHDShader`, `CaveHDShader`, `TopoHDShader`, etc.) — post-process pixel color
  - Lighting (`DefaultHDLighting`, `ShadowHDLighting`, etc.) — light level calculation
- `storage/` — storage backends (FileTree, MySQL, MariaDB, PostgreSQL, SQLite, MSSQL, AWS S3)
- `web/` — embedded Jetty 9 server with custom HTTP routing (no standard servlet container)
- `markers/impl/` — full marker system implementation; public interface is in `DynmapCoreAPI`
- `utils/MapChunkCache` + `utils/MapIterator` — abstract interfaces that the Forge module implements

### Platform Integration

`forge-1.12.2` implements the platform integration:
- `ForgeMapChunkCache.java` — loads and caches chunk data for a tile's required chunks
- `ForgeWorld.java` / `ForgeMapChunkCache` — block-by-block iteration over the loaded chunk cache
- `DynmapMod.java` — Forge entry point that bootstraps `DynmapCore`
- `ClientProxy`/`Proxy` — side-specific initialization

## Testing

Unit tests exist in `DynmapCore/src/test/` (JUnit 4) covering `Matrix3D`, `Vector3D`, `IpAddressMatcher`,
`DynIntHashMap`, and `BufferInputStream`. Note: they are NOT wired into the Forge module build —
`./gradlew test` does not run them. Treat them as reference material for the core classes.

## Critical Rules for This Fork

- **Java 8 compatibility required** — code must compile and run on Java 8 (Minecraft 1.12.2)
- **Java only** — no Kotlin, Scala, or other JVM languages
- **No dependency updates** — library versions are pinned to the legacy toolchain; respect the
  comments in `forge-1.12.2/build.gradle`
- **No code for other Minecraft versions or platforms** — do not reintroduce Bukkit/Fabric/newer-Forge code
- **Small changes only** — one feature per change, no style/formatting-only churn
- **Apache License v2** — all code must be compatible