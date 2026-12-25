package dev.chromoly.commands

import dev.chromoly.compute.BlockFace
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RayInput
import dev.chromoly.compute.RaycastService
import dev.chromoly.ffi.ChromolyNative
import dev.chromoly.ffi.NativeAccessCheck
import dev.chromoly.ffi.NativeLibraryLoader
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
    fun `benchmark stats compute exact average and nearest-rank p99`() {
        val config = BenchmarkConfig(raysPerTick = 10, ticks = 100)
        val samples = LongArray(100) { i -> (i + 1) * 1_000_000L } // 1ms..100ms
        val stats = RaycastBenchmarkRunner.computeStats(
            label = "Test",
            config = config,
            samplesNanos = samples,
            hits = 500L,
            misses = 500L,
            heapDeltaBytes = 2L * 1024L * 1024L,
        )

        assertTrue(abs(stats.avgTickMs - 50.5) < 1e-6)
        assertTrue(abs(stats.p99TickMs - 99.0) < 1e-6)
        assertEquals(1000L, stats.totalRays)
        assertTrue(stats.formatLine().contains("avg=50.500 ms"))
        assertTrue(stats.formatLine().contains("p99=99.000 ms"))
        assertTrue(stats.formatLine().contains("+2.00 MiB"))
    }

    @Test
    fun `jvm floor raycaster matches expected hits, misses, and edge cases`() {
        val down = JvmFloorRaycaster.raycastSingle(
            RayInput(2.5, 10.0, -3.25, 0f, -1f, 0f, 20f, rayId = 1),
        )
        assertTrue(down.hit)
        assertEquals(BlockFace.UP, down.face)
        assertTrue(abs(down.distance - 10f) < 1e-4f)
        assertEquals(2, down.blockX)
        assertEquals(-1, down.blockY)
        assertEquals(-4, down.blockZ)

        val up = JvmFloorRaycaster.raycastSingle(
            RayInput(0.0, 5.0, 0.0, 0f, 1f, 0f, 50f, rayId = 2),
        )
        assertFalse(up.hit)

        val zeroDir = JvmFloorRaycaster.raycastSingle(
            RayInput(0.0, 5.0, 0.0, 0f, 0f, 0f, 50f, rayId = 3),
        )
        assertFalse(zeroDir.hit)

        val negativeRange = JvmFloorRaycaster.raycastSingle(
            RayInput(0.0, 5.0, 0.0, 0f, -1f, 0f, -1f, rayId = 4),
        )
        assertFalse(negativeRange.hit)

        val insideFloor = JvmFloorRaycaster.raycastSingle(
            RayInput(1.2, -2.5, 3.7, 0f, 1f, 0f, 10f, rayId = 5),
        )
        assertTrue(insideFloor.hit)
        assertEquals(0f, insideFloor.distance)
        assertEquals(-3, insideFloor.blockY)
    }

    @Test
    fun `jvm baseline and rust kernel agree on identical benchmark batch`() {
        val resolved = NativeLibraryLoader.resolveAndExtract(version = "1.0.0")
        assumeTrue(resolved != null, "Skipping JVM-vs-Rust parity benchmark test (no native library).")

        val config = BenchmarkConfig(raysPerTick = 256, ticks = 2)
        val batches = (0 until config.ticks).map { RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, it) }
        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(config, batches)

        val runtime = ChromolyRuntime(ChromolyNative.load(resolved!!.path))
        runtime.start()
        try {
            val rustStats = RaycastBenchmarkRunner.runRustBenchmark(config, batches, RaycastService(runtime))
            assertEquals(jvmStats.hits, rustStats.hits)
            assertEquals(jvmStats.misses, rustStats.misses)
            assertEquals(config.raysPerTick.toLong() * config.ticks, rustStats.hits + rustStats.misses)
        } finally {
            assertTrue(runtime.shutdown(2_000L))
            NativeLibraryLoader.cleanup(resolved)
        }
    }
}
