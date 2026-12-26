package dev.chromoly.core.compute

import dev.chromoly.core.compute.MovingEntitySimulation
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.core.ffi.ChromolyNative
import dev.chromoly.core.ffi.NativeBridge
import dev.chromoly.core.ffi.NativeLibraryLoader
import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BackpressureAndResidentStatsTest {
    private class StubBridge : NativeBridge {
        override fun abiVersion(): Int = ProtocolConstants.PROTOCOL_VERSION.toInt()
        override fun verifyStructSizes() = ProtocolLayouts.verifyNativeParity(32, 64, 48, 48)
        override fun start(
            cmdRing: MemorySegment,
            cplRing: MemorySegment,
            slab: MemorySegment,
            maxResidentBytes: Long,
        ): MemorySegment = MemorySegment.ofAddress(0x2222L)
        override fun join(handle: MemorySegment, timeoutMs: Long): Int = 0
    }

    private class CapturingHandler : Handler() {
        val warnings = ArrayList<String>()
        override fun publish(record: LogRecord) {
            warnings.add(record.message)
        }
        override fun flush() = Unit
        override fun close() = Unit
    }

    @Test
    fun `high utilization warnings are throttled and full ring rejects non-blockingly`() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val logger = Logger.getLogger("ChromolyBackpressureTest").apply { useParentHandlers = false }
        val handler = CapturingHandler()
        logger.addHandler(handler)

        val runtime = ChromolyRuntime(
            bridge = StubBridge(),
            logger = logger,
            ringCapacity = 4,
            slabBytes = 4_096L,
            maxInFlight = 8,
            highUtilizationThreshold = 0.75,
            warnIntervalNanos = 5_000_000_000L,
            nanoTimeProvider = { fakeClock.get() },
        )
        runtime.start()
        val service = RaycastService(runtime)
        val ray = RayInput(0.0, 1.0, 0.0, 0f, -1f, 0f, 10f, rayId = 1)

        // Fill 3/4 (75%) -> triggers first high-utilization warning.
        service.submitBatchAsync(listOf(ray))
        service.submitBatchAsync(listOf(ray))
        service.submitBatchAsync(listOf(ray))
        assertEquals(1, handler.warnings.count { it.contains("utilization high") })

        // Fill 4/4 (100%) within throttle window -> no duplicate high-util warning yet.
        service.submitBatchAsync(listOf(ray))
        assertEquals(1, handler.warnings.count { it.contains("utilization high") })

        // 5th submit must fail immediately (non-blocking) and reclaim its slab partition.
        val slabFreeBefore = runtime.slab.availableSlots()
        val rejectedFuture = service.submitBatchAsync(listOf(ray))
        assertTrue(rejectedFuture.isCompletedExceptionally)
        assertEquals(1L, runtime.fullRingDrops())
        assertEquals(slabFreeBefore, runtime.slab.availableSlots())

        val ringStats = runtime.ringStats()
        assertEquals(4L, ringStats.cmdUsed)
        assertEquals(4, ringStats.cmdCapacity)
        assertEquals(100.0, ringStats.cmdUtilizationPct)
        assertEquals(100.0, ringStats.cmdPeakPct)
        assertEquals(1L, ringStats.fullRingDrops)

        // Advance past throttle window and trigger another full-ring drop -> logs second FULL warning.
        fakeClock.addAndGet(6_000_000_000L)
        val rejected2 = service.submitBatchAsync(listOf(ray))
        assertTrue(rejected2.isCompletedExceptionally)
        assertEquals(2L, runtime.fullRingDrops())
        assertEquals(2, handler.warnings.count { it.contains("FULL") })

        logger.removeHandler(handler)
    }

    @Test
    fun `live rust resident pool reports stats and rejects cleanly above hard cap`() {
        val resolved = NativeLibraryLoader.resolveAndExtract(version = "1.0.0")
        assumeTrue(resolved != null, "Skipping live resident pool test (no native library).")

        // Static scene uses 512 * 56 = 28,672 bytes; leave tight ceiling of 30,000 bytes
        // so staging 64 EntityAabbs (3,584 bytes) exceeds the cap cleanly.
        val tightCapBytes = 30_000L
        val runtime = ChromolyRuntime(
            bridge = ChromolyNative.load(resolved!!.path),
            ringCapacity = 64,
            slabBytes = 512L * 1024L,
            maxInFlight = 4,
            maxResidentBytes = tightCapBytes,
        )
        runtime.start()
        try {
            val initialStats = runtime.residentMemoryStats()
            assertEquals(tightCapBytes, initialStats.capBytes)
            assertTrue(initialStats.usedBytes > 0L)
            assertTrue(initialStats.usedBytes <= tightCapBytes)
            assertEquals(0L, initialStats.rejectedAllocs)

            val sim = MovingEntitySimulation(entityCount = 64, seed = 42L)
            val rays = RaycastBenchmarkRunner.buildRayBatch(raysPerTick = 8, tickIndex = 0)
            val service = RaycastService(runtime)

            val future = service.submitEntityBatchAsync(rays, sim.entityCount) { seg, off ->
                sim.packIntoSegment(seg, off, service.stagingBuffers)
            }
            val deadline = System.currentTimeMillis() + 2_000L
            while (!future.isDone && System.currentTimeMillis() < deadline) {
                runtime.drainCompletions()
                Thread.onSpinWait()
            }
            assertTrue(future.isDone)
            assertFailsWith<ExecutionException> { future.get() }

            val afterStats = runtime.residentMemoryStats()
            assertEquals(1L, afterStats.rejectedAllocs)
            assertTrue(afterStats.peakBytes <= tightCapBytes)
        } finally {
            assertTrue(runtime.shutdown(2_000L))
            NativeLibraryLoader.cleanup(resolved)
        }
    }
}
