# Changelog

All notable changes to Chromoly will be documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/) and [Conventional Commits](https://www.conventionalcommits.org/).

## [1.1.0] - 2026-12-26

### Added
- **Universal Paper 1.21+ & Velocity 3.x Single JAR:** Added `src/main/resources/velocity-plugin.json` alongside `src/main/resources/paper-plugin.yml` so one drop-in `chromoly-1.1.0.jar` runs cleanly on both Paper 1.21+ (and forks) and Velocity 3.x.
- **Platform-Agnostic Core (`dev.chromoly.core.*`):** Extracted FFM bridge, `Arena.ofShared()` slab, SPSC rings, `FrameHeader`, `epoch_gen`, `SlabStagingBuffers`, embedded native extractor, built-in zero-dependency YAML-subset config parser, `RaycastService`, benchmark math, and `ChromolyEngine` lifecycle API (`start()`, `reload()`, `shutdown()`, `bumpEpoch()`, `status()`) with zero Bukkit, Paper, Velocity, Adventure, or SnakeYAML imports.
- **Velocity 3.x Entrypoint (`dev.chromoly.velocity.*`):** `ChromolyVelocityPlugin` initializes on `ProxyInitializeEvent`, runs a 50 ms drain task with synchronized SPSC access, performs bounded `MSG_SHUTDOWN`/`MSG_SHUTDOWN_ACK` shutdown on `ProxyShutdownEvent`, and registers Velocity `BrigadierCommand` for `/chromoly status`, `/chromoly reload`, and `/chromoly bench rays` with matching `chromoly.*` permissions and Spark-style MiniMessage cards.
- **Paper 1.21+ Entrypoint (`dev.chromoly.paper.*`):** Preserves all existing features (`status`, `reload`, `bench rays`, `bench entities`, `WorldUnloadEvent` epoch bump, granular LuckPerms nodes, and Spark-style MiniMessage cards) on top of `ChromolyEngine`.
- **Tests:** Added `DualPlatformIsolationTest` covering both descriptors, strict `dev.chromoly.core` import/bytecode isolation, pure-core YAML parsing, and live `ChromolyEngine` lifecycle round-trips.

## [1.0.0] - 2026-12-25

### Added
- **Single-JAR Distribution:** Gradle automatically compiles `rust-core` (`cargo build --release`) and bundles platform binaries under `natives/<os>-<arch>/` (with `-PnativesDir` and `-PskipRustBuild` support for multi-arch release packaging).
- **Embedded Native Extraction:** `NativeLibraryLoader` extracts the matching `natives/<os>-<arch>/<library>` resource into a versioned SHA-256-named path, verifies integrity, atomically replaces corrupted copies, reuses identical cached binaries safely on Windows, prunes older extracted versions, cleans up ephemeral temp files after shutdown, and loads via FFM `SymbolLookup.libraryLookup`.
- **Build & Packaging:** Gradle Kotlin DSL build targeting Java 21 toolchain, Kotlin 2.1, Shadow plugin (`com.gradleup.shadow`), Paper 1.21+ API (`paper-plugin.yml` with `api-version: "1.21"`), and `rust-core` Cargo `cdylib` (`bytemuck`, `rayon`).
- **Off-Heap Protocol & FFM:** Single process-wide `Arena.ofShared()` backing a cache-line-padded SPSC command/completion ring pair (`head` at offset 64, `tail` at offset 128) and partitioned payload slab using Kotlin FFM (`MemorySegment`, `ValueLayout`, `VarHandle`, `Linker`).
- **Wire Format:** 32-byte `#[repr(C)]` `FrameHeader` (`magic = 0x434D4C59`, `version = 1`), 64-byte `RingSlot`, and message IDs `MSG_BATCH_RAYCAST = 1`, `MSG_RESULT = 100`, `MSG_SHUTDOWN_ACK = 254`, `MSG_SHUTDOWN = 255`.
- **Epoch & Teardown Safety:** Atomic `epoch_gen` incremented on `WorldUnloadEvent` and `onDisable()` to reject stale completions without premature slab reuse; ordered shutdown waits for `MSG_SHUTDOWN_ACK` and joins the Rust worker thread before closing `Arena`.
- **Batched Raycasting MVP (`RaycastService`):** Writes flat 48-byte `RayInput` structs to the slab, executes in parallel via Rayon in Rust against a deterministic baseline floor plane (`y < 0`), and decodes flat 48-byte `RayHit` structs on tick drain.
- **High-Throughput Ring & Resident Memory Pool:** Bumped fixed SPSC rings to configurable power-of-two `runtime.ring-size-mb: 4` (`65,536` slots/direction, 8 MiB total, range `1..64` MiB; legacy `ring-capacity` still accepted), added auto-scaled resident Rust state pool with configurable hard cap (`runtime.max-resident-memory-mb: 128`, `chromoly_start_with_config`, `chromoly_resident_stats`, `STATUS_RESIDENT_LIMIT_EXCEEDED`), non-blocking `submitBatchAsync` / `submitEntityBatchAsync` + throttled `>80%` utilization / full-ring backpressure warnings, and live ring + resident RAM telemetry in `/chromoly status`.
- **Spark-Inspired Command Cards, Config & Granular Permissions:** Added `src/main/resources/config.yml` (`saveDefaultConfig()`) with restart-required `runtime` settings and hot-reloadable `benchmark` / `diagnostics` sections (including configurable MiniMessage `prefix`), `/chromoly reload` (bumping `epoch_gen` and reporting restart-required `runtime.*` diffs in amber without hot-swapping native code or resizing the Arena), multi-line Spark-inspired Adventure/MiniMessage cards, and granular LuckPerms nodes (`chromoly.*`, `chromoly.status`, `chromoly.bench`, `chromoly.reload`).
- **Split Benchmarks (`rays` & `entities`):** Split `/chromoly bench` into `/chromoly bench rays [raysPerTick] [ticks]` (static 512-AABB scene) and `/chromoly bench entities [entities] [raysPerTick] [ticks]` (deterministic seeded moving-entity hitbox snapshots via `MSG_BATCH_RAYCAST_ENTITIES = 2` and 56-byte `EntityAabb`, reporting Snapshot/Pack Time, Main-Thread Time, Async Round-Trip Time, net heap delta, and allocation rate separately), plus a two-line usage hint when run with no arguments.
- **Tooling & Docs:** `run-paper.ps1` launch script passing `--enable-native-access=ALL-UNNAMED` (and `--enable-preview` on Java 21), plus `README.md` covering single-JAR builds, multi-arch release bundling, Paper startup flags, and `JDK_JAVA_OPTIONS` fallback.
- **Tests:** Automated suites covering SPSC wrap-around (including `Long.MAX_VALUE` / `u64::MAX`), `epoch_gen` stale-frame rejection and safe shutdown, Rust/Kotlin struct size and layout parity, embedded native extraction / SHA-256 verification / live `SymbolLookup` round-trips, multi-AABB hit parity, benchmark math/parameter validation, config defaults/validation/restart-diff detection, and granular permission checks.

### Scope Notes
- Paper 1.21+ only. No Folia support or region-routing abstractions in v1.0.0.
- Kotlin 2.1 and Rust only (no `.java` source files).
