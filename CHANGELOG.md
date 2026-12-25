# Changelog

All notable changes to Chromoly will be documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/) and [Conventional Commits](https://www.conventionalcommits.org/).

## [1.0.0] - 2026-12-25

### Added
- **Single-JAR Distribution:** Gradle automatically compiles `rust-core` (`cargo build --release`) and bundles platform binaries under `natives/<os>-<arch>/` (with `-PnativesDir` and `-PskipRustBuild` support for multi-arch release packaging).
- **Embedded Native Extraction:** `NativeLibraryLoader` extracts the matching `natives/<os>-<arch>/<library>` resource into a versioned SHA-256-named path, verifies integrity, atomically replaces corrupted copies, reuses identical cached binaries safely on Windows, prunes older extracted versions, cleans up ephemeral temp files after shutdown, and loads via FFM `SymbolLookup.libraryLookup`.
- **Build & Packaging:** Gradle Kotlin DSL build targeting Java 21 toolchain, Kotlin 2.1, Shadow plugin (`com.gradleup.shadow`), Paper 1.21+ API (`paper-plugin.yml` with `api-version: "1.21"`), and `rust-core` Cargo `cdylib` (`bytemuck`, `rayon`).
- **Off-Heap Protocol & FFM:** Single process-wide `Arena.ofShared()` backing a cache-line-padded SPSC command/completion ring pair (`head` at offset 64, `tail` at offset 128) and partitioned payload slab using Kotlin FFM (`MemorySegment`, `ValueLayout`, `VarHandle`, `Linker`).
- **Wire Format:** 32-byte `#[repr(C)]` `FrameHeader` (`magic = 0x434D4C59`, `version = 1`), 64-byte `RingSlot`, and message IDs `MSG_BATCH_RAYCAST = 1`, `MSG_RESULT = 100`, `MSG_SHUTDOWN_ACK = 254`, `MSG_SHUTDOWN = 255`.
- **Epoch & Teardown Safety:** Atomic `epoch_gen` incremented on `WorldUnloadEvent` and `onDisable()` to reject stale completions without premature slab reuse; ordered shutdown waits for `MSG_SHUTDOWN_ACK` and joins the Rust worker thread before closing `Arena`.
- **Batched Raycasting MVP (`RaycastService`):** Writes flat 48-byte `RayInput` structs to the slab, executes in parallel via Rayon in Rust against a deterministic baseline floor plane (`y < 0`), and decodes flat 48-byte `RayHit` structs on tick drain.
- **Spark-Inspired Command Cards, Config & Granular Permissions:** Added `src/main/resources/config.yml` (`saveDefaultConfig()`) with restart-required `runtime` settings (`slab-size-mb: 16`, `ring-capacity: 4096`, `worker-shutdown-timeout-ms: 2000`) and hot-reloadable `benchmark` / `diagnostics` sections (including configurable MiniMessage `prefix`), `/chromoly reload` (bumping `epoch_gen` and reporting restart-required `runtime.*` diffs in amber without hot-swapping native code or resizing the Arena), multi-line Spark-inspired Adventure/MiniMessage cards, and granular LuckPerms nodes (`chromoly.*`, `chromoly.status`, `chromoly.bench`, `chromoly.reload`).
- **Admin Benchmark Command & Native-Access Guard:** Added Paper 1.21+ Brigadier `/chromoly bench [raysPerTick] [ticks]` (defaults: `4096`, `100`) comparing pure-Kotlin JVM baseline vs. Chromoly Rust (FFM + Rayon) on a deterministic 512-AABB multi-entity slab scene (`FLAG_SCENE_MULTI_AABB`) — running `System.gc()` before each phase and reporting Main-Thread Time separately from Async Round-Trip Time (avg/p99 ms vs. the 50 ms Paper tick budget), net heap delta, and allocation rate (`MB/tick`, `MB/s`) — plus `/chromoly status`, `Enable-Native-Access: ALL-UNNAMED` JAR manifest attribute, and startup `NativeAccessCheck`.
- **Tooling & Docs:** `run-paper.ps1` launch script passing `--enable-native-access=ALL-UNNAMED` (and `--enable-preview` on Java 21), plus `README.md` covering single-JAR builds, multi-arch release bundling, Paper startup flags, and `JDK_JAVA_OPTIONS` fallback.
- **Tests:** Automated suites covering SPSC wrap-around (including `Long.MAX_VALUE` / `u64::MAX`), `epoch_gen` stale-frame rejection and safe shutdown, Rust/Kotlin struct size and layout parity, embedded native extraction / SHA-256 verification / live `SymbolLookup` round-trips, multi-AABB hit parity, benchmark math/parameter validation, config defaults/validation/restart-diff detection, and granular permission checks.

### Scope Notes
- Paper 1.21+ only. No Folia support or region-routing abstractions in v1.0.0.
- Kotlin 2.1 and Rust only (no `.java` source files).
