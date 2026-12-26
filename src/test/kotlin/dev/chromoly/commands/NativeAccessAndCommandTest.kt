package dev.chromoly.core.commands

import dev.chromoly.core.compute.BenchmarkConfig
import dev.chromoly.core.compute.BlockFace
import dev.chromoly.core.compute.ChromolyRuntime
import dev.chromoly.core.compute.JvmAabbScene
import dev.chromoly.core.compute.RayInput
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.core.compute.RaycastService
import dev.chromoly.core.ffi.ChromolyNative
import dev.chromoly.core.ffi.NativeAccessCheck
import dev.chromoly.core.ffi.NativeLibraryLoader
import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.paper.PaperCardFormatter
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeAccessAndCommandTest {
    @Test
    fun `native access flag detection handles exact and comma-separated forms`() {
        assertTrue(NativeAccessCheck.hasAllUnnamedFlag(listOf("--enable-native-access=ALL-UNNAMED")))
        assertTrue(NativeAccessCheck.hasAllUnnamedFlag(listOf("--enable-native-access=foo.bar,ALL-UNNAMED")))
        assertFalse(NativeAccessCheck.hasAllUnnamedFlag(listOf("--enable-native-access=foo.bar")))
        assertFalse(NativeAccessCheck.hasAllUnnamedFlag(listOf("-Xmx2G", "--enable-preview")))
    }

    @Test
    fun `benchmark config validates defaults and bounds`() {
        val defaults = BenchmarkConfig.validate(
            BenchmarkConfig.DEFAULT_RAYS_PER_TICK,
            BenchmarkConfig.DEFAULT_TICKS,
        )
        assertEquals(4096, defaults.raysPerTick)
        assertEquals(100, defaults.ticks)

        assertThrows<IllegalArgumentException> { BenchmarkConfig.validate(0, 10) }
        assertThrows<IllegalArgumentException> { BenchmarkConfig.validate(-5, 10) }
        assertThrows<IllegalArgumentException> {
            BenchmarkConfig.validate(BenchmarkConfig.MAX_RAYS_PER_TICK + 1, 10)
        }
        assertThrows<IllegalArgumentException> { BenchmarkConfig.validate(128, 0) }
        assertThrows<IllegalArgumentException> {
            BenchmarkConfig.validate(128, BenchmarkConfig.MAX_TICKS + 1)
        }
    }

    @Test
    fun `benchmark stats compute exact main-thread, round-trip, 50ms budget pct, and allocation rate`() {
        val config = BenchmarkConfig(raysPerTick = 10, ticks = 100)
        val mainSamples = LongArray(100) { i -> (i + 1) * 500_000L } // 0.5ms..50ms
        val rtSamples = LongArray(100) { i -> (i + 1) * 1_000_000L } // 1ms..100ms (total = 5050ms = 5.05s)
        val stats = RaycastBenchmarkRunner.computeStats(
            label = "Test",
            config = config,
            mainThreadSamplesNanos = mainSamples,
            roundTripSamplesNanos = rtSamples,
            hits = 500L,
            misses = 500L,
            heapDeltaBytes = 2L * 1024L * 1024L,
            allocatedBytes = 10L * 1024L * 1024L,
        )

        assertTrue(abs(stats.avgMainMs - 25.25) < 1e-6)
        assertTrue(abs(stats.p99MainMs - 49.5) < 1e-6)
        assertTrue(abs(stats.avgMainBudgetPct - 50.5) < 1e-6)
        assertTrue(abs(stats.p99MainBudgetPct - 99.0) < 1e-6)
        assertTrue(abs(stats.avgRoundTripMs - 50.5) < 1e-6)
        assertTrue(abs(stats.p99RoundTripMs - 99.0) < 1e-6)
        assertTrue(abs(stats.avgRoundTripBudgetPct - 101.0) < 1e-6)
        assertTrue(abs(stats.p99RoundTripBudgetPct - 198.0) < 1e-6)
        assertTrue(abs(stats.allocMbPerTick - 0.1) < 1e-6)
        assertTrue(abs(stats.allocMbPerSec - (10.0 / 5.05)) < 1e-6)
        assertEquals(1000L, stats.totalRays)

        val formatted = stats.formatLine()
        assertTrue(formatted.contains("main avg=25.250 ms (50.5% of 50 ms)"), formatted)
        assertTrue(formatted.contains("main p99=49.500 ms (99.0% of 50 ms)"), formatted)
        assertTrue(formatted.contains("rt avg=50.500 ms (101.0%)"), formatted)
        assertTrue(formatted.contains("rt p99=99.000 ms (198.0%)"), formatted)
        assertTrue(formatted.contains("heap=+2.00 MB"), formatted)
        assertTrue(formatted.contains("alloc=0.100 MB/tick (1.98 MB/s)"), formatted)

        val allCard = PaperCardFormatter.benchmarkLines(stats, PaperCardFormatter.EMERALD, true)
            .joinToString("\n") { PlainTextComponentSerializer.plainText().serialize(it) }
        assertTrue(allCard.contains("Test"), allCard)
        assertTrue(allCard.contains("25.250 ms"), allCard)
        assertTrue(allCard.contains("50.500 ms"), allCard)
        assertTrue(allCard.contains("0.100 MB/tick"), allCard)
    }

    @Test
    fun `jvm multi-AABB scene returns closest targetId, tHit, and face normal`() {
        assertEquals(512, JvmAabbScene.boxes.size)

        // Box 16: cx = 0.5, cz = 4.0, x in [0.125, 0.875], y in [0.0, 1.75], z in [3.625, 4.375]
        val hit = JvmAabbScene.raycastSingle(
            RayInput(0.5, 0.875, 0.0, 0f, 0f, 1f, 64f, rayId = 7),
        )
        assertTrue(hit.hit)
        assertEquals(16, hit.blockX)
        assertEquals(BlockFace.NORTH, hit.face)
        assertTrue(abs(hit.distance - 3.625f) < 1e-4f)

        val miss = JvmAabbScene.raycastSingle(
            RayInput(0.5, 0.875, 0.0, 0f, 0f, -1f, 64f, rayId = 8),
        )
        assertFalse(miss.hit)
        assertEquals(-1, miss.blockX)
    }

    @Test
    fun `multi-AABB raycast hits match exactly between Kotlin baseline and Rust Rayon kernel`() {
        val resolved = NativeLibraryLoader.resolveAndExtract(version = "1.0.0")
        assumeTrue(resolved != null, "Skipping multi-AABB parity test (no native library).")

        val batch = RaycastBenchmarkRunner.buildRayBatch(raysPerTick = 512, tickIndex = 1)
        val jvmHits = JvmAabbScene.raycastBatch(batch)

        val runtime = ChromolyRuntime(ChromolyNative.load(resolved!!.path))
        runtime.start()
        try {
            val service = RaycastService(runtime)
            val future = service.submitBatch(batch, flags = ProtocolConstants.FLAG_SCENE_MULTI_AABB)
            val deadline = System.currentTimeMillis() + 5_000L
            while (!future.isDone && System.currentTimeMillis() < deadline) {
                runtime.drainCompletions()
                Thread.onSpinWait()
            }
            assertTrue(future.isDone, "Timed out waiting for Rust multi-AABB batch completion")

            val rustHits = future.get()
            assertEquals(jvmHits.size, rustHits.size)
            var hitCount = 0
            var missCount = 0
            for (i in jvmHits.indices) {
                val j = jvmHits[i]
                val r = rustHits[i]
                assertEquals(j.rayId, r.rayId, "rayId mismatch at index $i")
                assertEquals(j.hit, r.hit, "hit flag mismatch at index $i")
                assertEquals(j.blockX, r.blockX, "targetId mismatch at index $i")
                assertEquals(j.face, r.face, "hit normal/face mismatch at index $i")
                assertTrue(
                    abs(j.distance - r.distance) < 1e-4f,
                    "tHit mismatch at index $i: jvm=${j.distance}, rust=${r.distance}",
                )
                if (j.hit) hitCount++ else missCount++
            }
            assertTrue(hitCount > 0, "Expected non-zero AABB hits in benchmark batch")
            assertTrue(missCount > 0, "Expected non-zero AABB misses in benchmark batch")
        } finally {
            assertTrue(runtime.shutdown(2_000L))
            NativeLibraryLoader.cleanup(resolved)
        }
    }
}
