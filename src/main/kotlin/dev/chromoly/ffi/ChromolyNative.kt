package dev.chromoly.ffi

import dev.chromoly.protocol.ProtocolLayouts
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
    ): MemorySegment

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
    ): MemorySegment {
        val handle = startHandle.invokeExact(
            cmdRing,
            cmdRing.byteSize(),
            cplRing,
            cplRing.byteSize(),
            slab,
            slab.byteSize(),
        ) as MemorySegment
        check(handle != MemorySegment.NULL && handle.address() != 0L) {
            "chromoly_start returned null (invalid alignment, magic, version, or ring capacity)"
        }
        return handle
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
                val join = downcall(
                    "chromoly_join",
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                    ),
                )

                ChromolyNative(abiVersion, structSizes, start, join)
            }
        }
    }
}
