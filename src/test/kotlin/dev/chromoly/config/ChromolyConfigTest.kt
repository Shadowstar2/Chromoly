package dev.chromoly.core.config

import dev.chromoly.core.compute.BenchmarkConfig
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.paper.ChromolyPaperCommand
import dev.chromoly.paper.PaperCardFormatter
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChromolyConfigTest {
    @Test
    fun `bundled config yml parses cleanly with expected defaults`() {
        val stream = javaClass.classLoader.getResourceAsStream("config.yml")
        requireNotNull(stream) { "config.yml missing from test classpath" }
        val text = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        val cfg = ChromolyConfig.fromYaml(text)

        assertEquals(16, cfg.runtime.slabSizeMb)
        assertEquals(4, cfg.runtime.ringSizeMb)
        assertEquals(65_536, cfg.runtime.ringCapacity)
        assertEquals(128, cfg.runtime.maxResidentMemoryMb)
        assertEquals(128L * 1024L * 1024L, cfg.runtime.maxResidentBytes)
        assertEquals(2000L, cfg.runtime.workerShutdownTimeoutMs)
        assertEquals(16L * 1024L * 1024L, cfg.runtime.slabBytes)

        assertEquals(4096, cfg.benchmark.defaultRaysPerTick)
        assertEquals(100, cfg.benchmark.defaultTicks)
        assertEquals(512, cfg.benchmark.defaultAabbCount)
        assertTrue(cfg.benchmark.gcBeforePhase)

        assertTrue(cfg.diagnostics.warnMissingNativeAccess)
        assertEquals(
            "<dark_gray>[</dark_gray><aqua>◆</aqua><dark_gray>]</dark_gray>",
            cfg.diagnostics.prefix,
        )
    }

    @Test
    fun `legacy ring-capacity key maps cleanly to ring-size-mb`() {
        val cfg = ChromolyConfig.fromYaml(
            """
            runtime:
              ring-capacity: 131072 # 8 MiB
            """.trimIndent(),
        )
        assertEquals(8, cfg.runtime.ringSizeMb)
        assertEquals(131_072, cfg.runtime.ringCapacity)
    }

    @Test
    fun `runtime validation enforces power-of-two ring size and safe bounds`() {
        assertTrue(RuntimeConfig.isPowerOfTwo(1))
        assertTrue(RuntimeConfig.isPowerOfTwo(4))
        assertTrue(RuntimeConfig.isPowerOfTwo(64))
        assertFalse(RuntimeConfig.isPowerOfTwo(0))
        assertFalse(RuntimeConfig.isPowerOfTwo(-4))
        assertFalse(RuntimeConfig.isPowerOfTwo(3))
        assertFalse(RuntimeConfig.isPowerOfTwo(6))

        assertThrows<IllegalArgumentException> { RuntimeConfig(ringSizeMb = 3).validate() }
        assertThrows<IllegalArgumentException> { RuntimeConfig(ringSizeMb = 128).validate() }
        assertThrows<IllegalArgumentException> { RuntimeConfig(slabSizeMb = 0).validate() }
        assertThrows<IllegalArgumentException> { RuntimeConfig(maxResidentMemoryMb = 0).validate() }
        assertThrows<IllegalArgumentException> { RuntimeConfig(maxResidentMemoryMb = 32_768).validate() }
        assertThrows<IllegalArgumentException> { RuntimeConfig(workerShutdownTimeoutMs = 50L).validate() }
        assertThrows<IllegalArgumentException> { DiagnosticsConfig(prefix = "   ").validate() }
    }

    @Test
    fun `restart-required diff detection ignores hot-reloadable fields and flags runtime changes`() {
        val startup = RuntimeConfig(
            slabSizeMb = 16,
            ringSizeMb = 4,
            maxResidentMemoryMb = 128,
            workerShutdownTimeoutMs = 2000L,
        )
        assertTrue(startup.diffKeys(startup.copy()).isEmpty())

        val changedAll = RuntimeConfig(
            slabSizeMb = 32,
            ringSizeMb = 8,
            maxResidentMemoryMb = 256,
            workerShutdownTimeoutMs = 5000L,
        )
        assertEquals(
            listOf(
                "runtime.slab-size-mb",
                "runtime.ring-size-mb",
                "runtime.max-resident-memory-mb",
                "runtime.worker-shutdown-timeout-ms",
            ),
            startup.diffKeys(changedAll),
        )

        val changedRingOnly = startup.copy(ringSizeMb = 8)
        assertEquals(listOf("runtime.ring-size-mb"), startup.diffKeys(changedRingOnly))
    }

    @Test
    fun `granular command permissions match LuckPerms nodes`() {
        assertTrue(ChromolyPaperCommand.hasAnyPermission { it == ChromolyPaperCommand.PERM_WILDCARD })
        assertTrue(ChromolyPaperCommand.hasAnyPermission { it == ChromolyPaperCommand.PERM_STATUS })
        assertTrue(ChromolyPaperCommand.hasAnyPermission { it == ChromolyPaperCommand.PERM_BENCH })
        assertTrue(ChromolyPaperCommand.hasAnyPermission { it == ChromolyPaperCommand.PERM_RELOAD })
        assertFalse(ChromolyPaperCommand.hasAnyPermission { it == "chromoly.other" })
        assertFalse(ChromolyPaperCommand.hasAnyPermission { false })
    }

    @Test
    fun `spark-style card lines render cleanly without pipe separators`() {
        val stats = RaycastBenchmarkRunner.computeStats(
            label = "Chromoly Rust",
            config = BenchmarkConfig(raysPerTick = 4096, ticks = 100),
            mainThreadSamplesNanos = longArrayOf(500_000L, 1_000_000L),
            roundTripSamplesNanos = longArrayOf(2_000_000L, 4_000_000L),
            hits = 100L,
            misses = 100L,
            heapDeltaBytes = 512L * 1024L,
            allocatedBytes = 1024L * 1024L,
        )
        val plain = PlainTextComponentSerializer.plainText()
        val lines = PaperCardFormatter.benchmarkLines(stats, PaperCardFormatter.EMERALD, includeSeparateRoundTrip = true)
            .map { plain.serialize(it) }

        assertEquals(4, lines.size)
        assertTrue(lines.none { it.contains("|") && it.contains("│") })
        assertTrue(lines[0].contains("Chromoly Rust"))
        assertTrue(lines[1].contains("Main-thread:"))
        assertTrue(lines[2].contains("Round-trip:"))
        assertTrue(lines[3].contains("Memory:"))
    }
}
