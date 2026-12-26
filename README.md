# Chromoly

Chromoly **v1.0.0** is a **universal single-JAR drop-in** plugin for **Paper 1.21+ (and forks)** and **Velocity 3.x**, backed by an off-heap Rust compute bridge using **Kotlin 2.1**, Java **FFM** (`java.lang.foreign`), and **Rust** (`bytemuck` + `rayon`).

> **Scope (v1.0.0):** Single JAR containing both `paper-plugin.yml` (`dev.chromoly.paper.ChromolyPaperPlugin`) and `velocity-plugin.json` (`dev.chromoly.velocity.ChromolyVelocityPlugin`). Zero `.java` source files are used. No Folia region-routing abstractions in v1.0.0.

## Architecture Overview

- **Platform Isolation:**
  - `dev.chromoly.core.*` — pure Kotlin/JDK/FFM engine (rings, slab, protocol, `epoch_gen`, native extractor, YAML-subset config parser, `RaycastService`, benchmark math, and `ChromolyEngine`) with **zero** Bukkit, Paper, Velocity, Adventure, or SnakeYAML imports.
  - `dev.chromoly.paper.*` — Paper 1.21+ entrypoint, `WorldUnloadEvent` epoch hook, Brigadier commands (`status`, `reload`, `bench rays`, `bench entities`), and MiniMessage cards.
  - `dev.chromoly.velocity.*` — Velocity 3.x entrypoint (`ProxyInitializeEvent` / `ProxyShutdownEvent`), 50 ms drain task with SPSC executor synchronization, Brigadier commands (`status`, `reload`, `bench rays`), and MiniMessage cards.

- **Single-JAR Distribution:** Gradle automatically compiles `rust-core` (`cargo build --release`) and embeds the platform `cdylib` inside the Shadow JAR under `natives/<os>-<arch>/`. At runtime, `ChromolyPlugin` extracts the matching binary to `plugins/Chromoly/natives/<os>-<arch>/<stem>-<version>-<sha256_16>.<ext>`, verifies its SHA-256 hash, prunes older extracted versions (best-effort), and loads it via FFM `SymbolLookup.libraryLookup`.
- **Memory & FFM:** A single process-wide `Arena.ofShared()` allocation backs both SPSC ring buffers and a pre-allocated off-heap payload slab, accessed via Kotlin FFM (`MemorySegment`, `ValueLayout`, `VarHandle`, `Linker`).
- **Topology:** One SPSC channel pair (`cmdRing`: JVM → Rust commands, `cplRing`: Rust → JVM completions). Paper's main tick thread is the sole producer on `cmdRing` and sole consumer on `cplRing`, drained once per tick.
- **Cache-line Isolation:** Ring `head` (offset `64`) and `tail` (offset `128`) indices are separated by 64-byte cache-line padding to eliminate false sharing.
- **Binary Header (`32` bytes, `#[repr(C)]`, little-endian):**
  - `magic`: `0x434D4C59` (`"CMLY"`)
  - `version`: `1`
  - `msg_type`: `u16`
  - `flags`: `u32`
  - `payload_len`: `u32`
  - `correlation_id`: `u64`
  - `epoch_gen`: `u64`
- **Message Types:**
  - `MSG_BATCH_RAYCAST = 1`
  - `MSG_RESULT = 100`
  - `MSG_SHUTDOWN_ACK = 254`
  - `MSG_SHUTDOWN = 255`
- **Epoch & Teardown Safety:**
  - Atomic `epoch_gen` increments on `WorldUnloadEvent` and `onDisable()`. Stale completions are dropped and their slab partitions are reclaimed only after Rust returns the completion frame.
  - On `onDisable()`: mark shutting down → increment `epoch_gen` → cancel pending futures → enqueue `MSG_SHUTDOWN` → wait for `MSG_SHUTDOWN_ACK` (bounded timeout) → join the Rust worker thread (`chromoly_join`) → close `Arena.ofShared()` **only** after a clean join.
- **v1.0.0 MVP Feature (`RaycastService`):** Writes flat 48-byte `RayInput` structs into disjoint slab partitions, executes parallel raycasting in Rust via **Rayon** against the deterministic baseline floor plane (`y < 0`), and writes flat 48-byte `RayHit` structs back into the slab.

## Prerequisites

- **JDK 21+** (Gradle toolchain targets Java 21)
- **Gradle 8.9+**
- **Rust toolchain (`cargo`, `rustc`)** with MSVC (Windows) or GCC/Clang (Linux/macOS)

## Embedded Native Layout

Official release JARs bundle both **`linux-x86_64`** (`libchromoly_core.so`, built on `ubuntu-22.04` for broad glibc compatibility) and **`windows-x86_64`** (`chromoly_core.dll`) via [`.github/workflows/build.yml`](.github/workflows/build.yml), so the single JAR works out of the box on Linux Paper servers and Windows local testing.

| Platform (`<os>-<arch>`) | Embedded JAR Resource Path | Bundled in Release JAR |
|---|---|---|
| Windows x86_64 | `natives/windows-x86_64/chromoly_core.dll` | Yes |
| Linux x86_64 | `natives/linux-x86_64/libchromoly_core.so` | Yes (`ubuntu-22.04`) |
| Linux aarch64 | `natives/linux-aarch64/libchromoly_core.so` | Build on host / `-PnativesDir` |
| macOS aarch64 | `natives/macos-aarch64/libchromoly_core.dylib` | Build on host / `-PnativesDir` |
| macOS x86_64 | `natives/macos-x86_64/libchromoly_core.dylib` | Build on host / `-PnativesDir` |

If a matching native binary is missing for the detected `<os>-<arch>` platform, Chromoly logs a single-line error naming that platform and disables cleanly without throwing an unhandled exception.

At runtime, `NativeLibraryLoader` checks in order:
1. `-Dchromoly.native.path=/path/to/lib` (explicit override)
2. Embedded resource `natives/<os>-<arch>/<library>` inside the Shadow JAR (SHA-256 verified, versioned filename, atomic move, safe reuse when unchanged)
3. Local development fallbacks (`plugins/Chromoly/native/<lib>`, `plugins/Chromoly/<lib>`, `rust-core/target/release/<lib>`)

## Single-JAR Build & Deploy (Windows PowerShell)

`gradle build` automatically runs `buildRustCore` (`cargo build --release`), stages `chromoly_core.dll` into `natives/windows-x86_64/`, runs all tests against the embedded native binary, and produces a **single drop-in JAR**:

```powershell
# 1. Build rust-core + embed into Shadow JAR + run tests
gradle clean build

# 2. Drop the single plugin JAR into your Paper test server
New-Item -ItemType Directory -Force -Path ".\run\plugins" | Out-Null
Copy-Item ".\build\libs\chromoly-1.0.0.jar" ".\run\plugins\" -Force
```

> **Tip:** To inspect the embedded native entry inside the JAR:
> ```powershell
> jar tf .\build\libs\chromoly-1.0.0.jar | Select-String "natives/"
> ```

### Multi-Arch Native Bundling (Releases)

To produce a universal release JAR containing binaries built across multiple OS/architecture CI runners:

1. Collect each runner's compiled `cdylib` into a single folder matching the `natives/<os>-<arch>/` layout:
   ```text
   dist-natives/
   ├── windows-x86_64/chromoly_core.dll
   ├── linux-x86_64/libchromoly_core.so
   ├── linux-aarch64/libchromoly_core.so
   └── macos-aarch64/libchromoly_core.dylib
   ```
2. Build the Shadow JAR bundling all collected binaries (skipping the local Cargo build if packaging on a runner without Rust or cross-targets):
   ```powershell
   gradle clean shadowJar -PskipRustBuild=true "-PnativesDir=.\dist-natives"
   ```
   *(Alternatively, omit `-PskipRustBuild=true` to also compile and bundle the current host platform automatically.)*

You can also place prebuilt binaries directly under `src/main/resources/natives/<os>-<arch>/` (ignored by Git via `.gitignore` rules on `*.dll`, `*.so`, `*.dylib`).

## Starting Paper 1.21+ or Velocity 3.x

Drop the **same single JAR** (`chromoly-1.0.0.jar`) into either Paper's `plugins/` folder or Velocity's `plugins/` folder.

Pass `--enable-native-access=ALL-UNNAMED` so Java 21+ does not log restricted-method warnings when calling `Linker.nativeLinker()`. On **Java 21**, also pass `--enable-preview` because FFM (`java.lang.foreign`) was finalized in Java 22 (JEP 454).

Use the included PowerShell launcher for Paper (which adds `--enable-preview` automatically when Java 21 is detected):

```powershell
.\run-paper.ps1 -ServerDir ".\run" -PaperJar "paper-1.21.jar" -Memory "2G"
```

Or launch manually (Paper or Velocity):

```powershell
# Java 21
java -Xms2G -Xmx2G --enable-preview --enable-native-access=ALL-UNNAMED -jar paper-1.21.jar --nogui

# Java 22+ (Paper or Velocity)
java -Xms2G -Xmx2G --enable-native-access=ALL-UNNAMED -jar velocity-3.4.0.jar
```

#### `JDK_JAVA_OPTIONS` Fallback

If your host or panel does not allow editing the `java` command line directly, set `JDK_JAVA_OPTIONS` in the environment before starting Paper:

```powershell
# Windows PowerShell
$env:JDK_JAVA_OPTIONS = "--enable-native-access=ALL-UNNAMED"
# (On Java 21, append --enable-preview)
```

```bash
# Linux / macOS
export JDK_JAVA_OPTIONS="--enable-native-access=ALL-UNNAMED"
# or directly on the command line:
java -Xms2G -Xmx2G --enable-native-access=ALL-UNNAMED -jar paper-1.21.jar --nogui
```

## Running Tests

```powershell
# Kotlin/Gradle tests (SPSC wrap-around, epoch_gen rejection, layout parity, embedded extraction, benchmark math/validation)
gradle test

# Rust core tests (layout assertions, u64::MAX wrap-around, Rayon raycaster, worker shutdown)
gradle testRustCore
```

`EmbeddedNativeExtractionTest` and `StructLayoutParityTest` automatically verify extraction, SHA-256 integrity, reuse/repair safety, stale-file pruning, and live `SymbolLookup.libraryLookup` round-trips against the embedded `natives/<os>-<arch>/` binary.

To override the native library path during development or testing:

```powershell
gradle test "-Dchromoly.native.path=C:\path\to\chromoly_core.dll"
```

## Commands, Permissions & Config

Registered via Paper 1.21+ **Brigadier** (`LifecycleEvents.COMMANDS`) with **Spark-inspired multi-line Adventure/MiniMessage cards** and granular LuckPerms permissions (`default: op` in `paper-plugin.yml`):

| Command | Permission | Description |
|---|---|---|
| `/chromoly` (alias `/cml`) | any `chromoly.*` node | Shows an indented help card of permitted subcommands. |
| `/chromoly status` | `chromoly.status` | Multi-line health card: state, `epoch_gen`, batches, slab/ring sizing, and native access. |
| `/chromoly bench` | `chromoly.bench` | Shows a two-line usage hint for `rays` and `entities` benchmark subcommands. |
| `/chromoly bench rays [raysPerTick] [ticks]` | `chromoly.bench` | Static 512-AABB raycast benchmark (defaults from `config.yml`: `4096`, `100`). |
| `/chromoly bench entities [entities] [raysPerTick] [ticks]` | `chromoly.bench` | Moving-entity hitbox snapshot benchmark (defaults: `512` entities, `4096` rays/tick, `100` ticks). |
| `/chromoly reload` | `chromoly.reload` | Hot-reloads `benchmark` and `diagnostics`, bumps `epoch_gen`, and flags changed `runtime.*` keys as restart-required. |

`chromoly.*` (`default: op`) grants `chromoly.status`, `chromoly.bench`, and `chromoly.reload`.

- **Benchmark metrics:**
  1. **JVM Baseline:** pure Kotlin main-thread slab intersection (`System.gc()` when `gc-before-phase: true`), Main-Thread avg/p99 (ms and `% of 50 ms` Paper tick budget), net heap delta, and allocation rate (`MB/tick` and `MB/s`), plus Snapshot/Pack Time on `entities`.
  2. **Chromoly Rust (FFM + Rayon):** same ray batches submitted via `RaycastService` (`MSG_BATCH_RAYCAST` / `MSG_BATCH_RAYCAST_ENTITIES`) into `chromoly_core`, Snapshot/Pack Time (on `entities`), Main-Thread Time (`submit` + non-empty `drainCompletions`), and Async Round-Trip Time reported separately (vs. the 50 ms budget), plus net heap delta and allocation rate (`MB/tick` and `MB/s`).

- **Configuration (`plugins/Chromoly/config.yml`):** generated automatically via `saveDefaultConfig()`.
  - `runtime` (*restart required* — fixed at startup, never hot-swapped or resized live): `slab-size-mb` (`16`), `ring-size-mb` (`4` MiB per direction = `65,536` × 64-byte slots; power of two in `1..64`), `max-resident-memory-mb` (`128` MiB hard cap for auto-scaled resident Rust state), `worker-shutdown-timeout-ms` (`2000`).
  - `benchmark` (*hot-reloadable*): `default-rays-per-tick` (`4096`), `default-ticks` (`100`), `default-aabb-count` (`512`), `gc-before-phase` (`true`).
  - `diagnostics` (*hot-reloadable*): `warn-missing-native-access` (`true`), `prefix` (`<dark_gray>[</dark_gray><aqua>◆</aqua><dark_gray>]</dark_gray>`).
- **Backpressure & Telemetry:** All submits are strictly non-blocking (`submitBatchAsync` / `submitEntityBatchAsync`). Fixed rings emit throttled warnings at `>80%` utilization or when full; `/chromoly status` surfaces live command/verdict ring utilization, peak %, full-ring drops, and resident Rust memory usage (`used / cap MB`, peak, and cap rejections).

Both `jar` and `shadowJar` also include `Enable-Native-Access: ALL-UNNAMED` in `META-INF/MANIFEST.MF`, and `ChromolyPlugin.onEnable()` logs a one-line diagnostic tip (when `diagnostics.warn-missing-native-access: true`) if native access is not enabled for `ALL-UNNAMED`.

## Git & Release Conventions

- Follow **Conventional Commits** (`feat:`, `fix:`, `chore:`, `test:`, `docs:`).
- Tag releases using semantic versioning (`vX.Y.Z`, starting with `v1.0.0`).
- See [CHANGELOG.md](CHANGELOG.md) for release notes.
