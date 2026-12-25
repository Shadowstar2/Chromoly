# Chromoly

Chromoly **v1.0.0** is an off-heap Rust compute bridge for **Paper 1.21+** built with **Kotlin 2.1**, Java **FFM** (`java.lang.foreign`), and **Rust** (`bytemuck` + `rayon`).

> **Scope (v1.0.0):** Paper 1.21+ only. Folia support and region-routing abstractions are intentionally out of scope for v1.0.0. Zero `.java` source files are used.

## Architecture Overview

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

## Native Library Naming & Placement

Place the compiled `rust-core` cdylib in `plugins/Chromoly/native/` (or directly in `plugins/Chromoly/`), or override its path with `-Dchromoly.native.path=<path>`:

| Operating System | Artifact Filename | Default Server Path |
|---|---|---|
| Windows | `chromoly_core.dll` | `plugins\Chromoly\native\chromoly_core.dll` |
| Linux | `libchromoly_core.so` | `plugins/Chromoly/native/libchromoly_core.so` |
| macOS | `libchromoly_core.dylib` | `plugins/Chromoly/native/libchromoly_core.dylib` |

## Build & Deploy (Windows PowerShell)

```powershell
# 1. Build the Rust cdylib (release mode)
Push-Location rust-core
cargo build --release
Pop-Location

# 2. Build the shaded Kotlin plugin jar
gradle clean build

# 3. Copy the plugin jar and native library to your Paper test server
New-Item -ItemType Directory -Force -Path ".\run\plugins\Chromoly\native" | Out-Null
Copy-Item ".\build\libs\chromoly-1.0.0.jar" ".\run\plugins\" -Force
Copy-Item ".\rust-core\target\release\chromoly_core.dll" ".\run\plugins\Chromoly\native\" -Force
```

Optional Gradle convenience tasks are also registered:
- `gradle buildRustCore`
- `gradle testRustCore`

## Starting Paper 1.21+

Pass `--enable-native-access=ALL-UNNAMED` so Java 21+ does not log restricted-method warnings when calling `Linker.nativeLinker()`. On **Java 21**, also pass `--enable-preview` because FFM (`java.lang.foreign`) was finalized in Java 22 (JEP 454).

Use the included PowerShell launcher (which adds `--enable-preview` automatically when Java 21 is detected):

```powershell
.\run-paper.ps1 -ServerDir ".\run" -PaperJar "paper-1.21.jar" -Memory "2G"
```

Or launch manually:

```powershell
# Java 21
java -Xms2G -Xmx2G --enable-preview --enable-native-access=ALL-UNNAMED -jar paper-1.21.jar --nogui

# Java 22+
java -Xms2G -Xmx2G --enable-native-access=ALL-UNNAMED -jar paper-1.21.jar --nogui
```

## Running Tests

```powershell
# Kotlin/Gradle tests (SPSC wrap-around, epoch_gen rejection, layout parity)
gradle test

# Rust core tests (layout assertions, u64::MAX wrap-around, Rayon raycaster, worker shutdown)
Push-Location rust-core
cargo test
Pop-Location
```

If `rust-core/target/release/chromoly_core.dll` (or `.so` / `.dylib`) is built, `StructLayoutParityTest` automatically executes the live FFM ABI parity and end-to-end Rayon raycast round-trip test. You can also point directly to a binary:

```powershell
gradle test "-Dchromoly.native.path=C:\path\to\chromoly_core.dll"
```

## Git & Release Conventions

- Follow **Conventional Commits** (`feat:`, `fix:`, `chore:`, `test:`, `docs:`).
- Tag releases using semantic versioning (`vX.Y.Z`, starting with `v1.0.0`).
- See [CHANGELOG.md](CHANGELOG.md) for release notes.
