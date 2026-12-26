package dev.chromoly.core.ffi

import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Snapshot of dynamically grown resident Rust memory usage reported by `chromoly_resident_stats`.
 */
data class ResidentMemoryStats(
    val usedBytes: Long,
    val peakBytes: Long,
    val capBytes: Long,
    val rejectedAllocs: Long,
) {
    val utilizationPct: Double
        get() = if (capBytes > 0L) (usedBytes.toDouble() / capBytes.toDouble()) * 100.0 else 0.0
}

/**
 * Abstraction over the native Rust worker exports so runtime lifecycle tests can also
 * substitute an in-process loopback worker when the compiled cdylib is absent.
 */
interface NativeBridge : AutoCloseable {
    fun abiVersion(): Int

    fun verifyStructSizes()

    fun start(
        cmdRing: MemorySegment,
        cplRing: MemorySegment,
        slab: MemorySegment,
        maxResidentBytes: Long = ProtocolConstants.DEFAULT_MAX_RESIDENT_BYTES,
    ): MemorySegment

    /** Reads current resident Rust memory statistics for [handle]. */
    fun residentStats(handle: MemorySegment): ResidentMemoryStats =
        ResidentMemoryStats(usedBytes = 0L, peakBytes = 0L, capBytes = 0L, rejectedAllocs = 0L)

    /**
     * Waits up to [timeoutMs] for the worker thread to exit and joins it.
     * Returns `0` on clean join, `1` on timeout, or `-1` on error.
     */
    fun join(handle: MemorySegment, timeoutMs: Long): Int

    override fun close() = Unit
}

/**
 * Java FFM (`Linker.nativeLinker()`) binding to `chromoly_core` exports.
 *
 * Requires `--enable-native-access=ALL-UNNAMED` on Java 21+ to avoid restricted-method warnings.
 */
class ChromolyNative private constructor(
    private val abiVersionHandle: MethodHandle,
    private val structSizesHandle: MethodHandle,
    private val startHandle: MethodHandle,
    private val startWithConfigHandle: MethodHandle?,
    private val residentStatsHandle: MethodHandle?,
    private val joinHandle: MethodHandle,
) : NativeBridge {
    override fun abiVersion(): Int = abiVersionHandle.invokeExact() as Int

    override fun verifyStructSizes() {
        Arena.ofConfined().use { tmp ->
            val outHeader = tmp.allocate(ProtocolLayouts.LE_INT)
            val outSlot = tmp.allocate(ProtocolLayouts.LE_INT)
            val outRayInput = tmp.allocate(ProtocolLayouts.LE_INT)
            val outRayHit = tmp.allocate(ProtocolLayouts.LE_INT)

            val rc = structSizesHandle.invokeExact(
                outHeader,
                outSlot,
                outRayInput,
                outRayHit,
            ) as Int
            check(rc == 0) { "chromoly_struct_sizes failed with code $rc" }

            ProtocolLayouts.verifyNativeParity(
                rustHeaderSize = outHeader.get(ProtocolLayouts.LE_INT, 0L),
                rustSlotSize = outSlot.get(ProtocolLayouts.LE_INT, 0L),
                rustRayInputSize = outRayInput.get(ProtocolLayouts.LE_INT, 0L),
                rustRayHitSize = outRayHit.get(ProtocolLayouts.LE_INT, 0L),
            )
        }
    }

    override fun start(
        cmdRing: MemorySegment,
        cplRing: MemorySegment,
        slab: MemorySegment,
        maxResidentBytes: Long,
    ): MemorySegment {
        val handle = if (startWithConfigHandle != null) {
            startWithConfigHandle.invokeExact(
                cmdRing,
                cmdRing.byteSize(),
                cplRing,
                cplRing.byteSize(),
                slab,
                slab.byteSize(),
                maxResidentBytes,
            ) as MemorySegment
        } else {
            startHandle.invokeExact(
                cmdRing,
                cmdRing.byteSize(),
                cplRing,
                cplRing.byteSize(),
                slab,
                slab.byteSize(),
            ) as MemorySegment
        }
        check(handle != MemorySegment.NULL && handle.address() != 0L) {
            "chromoly_start returned null (invalid alignment, magic, version, or ring capacity)"
        }
        return handle
    }

    override fun residentStats(handle: MemorySegment): ResidentMemoryStats {
        val fn = residentStatsHandle ?: return super.residentStats(handle)
        if (handle == MemorySegment.NULL || handle.address() == 0L) {
            return super.residentStats(handle)
        }
        return Arena.ofConfined().use { tmp ->
            val outUsed = tmp.allocate(ProtocolLayouts.LE_LONG)
            val outPeak = tmp.allocate(ProtocolLayouts.LE_LONG)
            val outCap = tmp.allocate(ProtocolLayouts.LE_LONG)
            val outRejected = tmp.allocate(ProtocolLayouts.LE_LONG)

            val rc = fn.invokeExact(handle, outUsed, outPeak, outCap, outRejected) as Int
            if (rc != 0) {
                super.residentStats(handle)
            } else {
                ResidentMemoryStats(
                    usedBytes = outUsed.get(ProtocolLayouts.LE_LONG, 0L),
                    peakBytes = outPeak.get(ProtocolLayouts.LE_LONG, 0L),
                    capBytes = outCap.get(ProtocolLayouts.LE_LONG, 0L),
                    rejectedAllocs = outRejected.get(ProtocolLayouts.LE_LONG, 0L),
                )
            }
        }
    }

    override fun join(handle: MemorySegment, timeoutMs: Long): Int =
        joinHandle.invokeExact(handle, timeoutMs) as Int

    /**
     * Intentionally a no-op: `chromoly_core` hosts Rayon's process-wide thread pool, so
     * unloading the library via `FreeLibrary`/`dlclose` while parked worker threads exist
     * would cause a fatal access violation (`0xC0000005` / `SIGSEGV`). The shared data
     * `Arena` owning the rings and payload slab is still closed cleanly in `ChromolyRuntime`.
     */
    override fun close() = Unit

    companion object {
        private val loadedLibraries = ConcurrentHashMap<Path, ChromolyNative>()
        private val globalLookupArena: Arena = Arena.global()

        fun load(libraryPath: Path): ChromolyNative {
            val normalized = libraryPath.toAbsolutePath().normalize()
            return loadedLibraries.computeIfAbsent(normalized) { path ->
                val lookup = SymbolLookup.libraryLookup(path, globalLookupArena)
                val linker = Linker.nativeLinker()

                fun downcall(name: String, descriptor: FunctionDescriptor): MethodHandle {
                    val symbol = lookup.find(name).orElseThrow {
                        UnsatisfiedLinkError("Missing symbol '$name' in native library $path")
                    }
                    return linker.downcallHandle(symbol, descriptor)
                }

                fun optionalDowncall(name: String, descriptor: FunctionDescriptor): MethodHandle? =
                    lookup.find(name).map { symbol -> linker.downcallHandle(symbol, descriptor) }.orElse(null)

                val abiVersion = downcall(
                    "chromoly_abi_version",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT),
                )
                val structSizes = downcall(
                    "chromoly_struct_sizes",
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                    ),
                )
                val start = downcall(
                    "chromoly_start",
                    FunctionDescriptor.of(
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                    ),
                )
                val startWithConfig = optionalDowncall(
                    "chromoly_start_with_config",
                    FunctionDescriptor.of(
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG,
                    ),
                )
                val residentStats = optionalDowncall(
                    "chromoly_resident_stats",
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                    ),
                )
                val join = downcall(
                    "chromoly_join",
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                    ),
                )

                ChromolyNative(abiVersion, structSizes, start, startWithConfig, residentStats, join)
            }
        }
    }
}
