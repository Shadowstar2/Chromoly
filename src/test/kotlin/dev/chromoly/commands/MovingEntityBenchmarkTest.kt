package dev.chromoly.core.commands

import dev.chromoly.core.compute.ChromolyRuntime
import dev.chromoly.core.compute.EntityBenchmarkConfig
import dev.chromoly.core.compute.EntityBenchmarkRunner
import dev.chromoly.core.compute.EntitySnapshotArrays
import dev.chromoly.core.compute.JvmDynamicEntityRaycaster
import dev.chromoly.core.compute.MovingEntitySimulation
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.core.compute.RaycastService
import dev.chromoly.core.ffi.ChromolyNative
import dev.chromoly.core.ffi.NativeLibraryLoader
import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import dev.chromoly.paper.PaperCardFormatter
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MovingEntityBenchmarkTest {
    @Test
    fun `entity aabb layout matches rust repr(C) contract`() {
        assertEquals(56L, ProtocolConstants.ENTITY_AABB_SIZE)
        assertEquals(56L, ProtocolLayouts.ENTITY_AABB.byteSize())
        assertEquals(8L, ProtocolLayouts.ENTITY_AABB.byteAlignment())
        assertEquals(0L, ProtocolLayouts.ENTITY_MIN_X)
        assertEquals(8L, ProtocolLayouts.ENTITY_MIN_Y)
        assertEquals(16L, ProtocolLayouts.ENTITY_MIN_Z)
        assertEquals(24L, ProtocolLayouts.ENTITY_MAX_X)
        assertEquals(32L, ProtocolLayouts.ENTITY_MAX_Y)
        assertEquals(40L, ProtocolLayouts.ENTITY_MAX_Z)
        assertEquals(48L, ProtocolLayouts.ENTITY_TARGET_ID)
        assertEquals(52L, ProtocolLayouts.ENTITY_ACTIVE)
    }

    @Test
    fun `moving entity simulation is deterministic, wraps within bounds, and toggles active flags`() {
        val simA = MovingEntitySimulation(entityCount = 64, seed = 12345L)
        val simB = MovingEntitySimulation(entityCount = 64, seed = 12345L)
        val snapA = EntitySnapshotArrays(64)
        val snapB = EntitySnapshotArrays(64)

        val initialActive = simA.active.copyOf()
        var toggledCount = 0

        for (tick in 0 until 25) {
            simA.step()
            simB.step()
            simA.snapshotInto(snapA)
            simB.snapshotInto(snapB)

            for (i in 0 until 64) {
                assertEquals(snapA.minX[i], snapB.minX[i])
                assertEquals(snapA.minY[i], snapB.minY[i])
                assertEquals(snapA.minZ[i], snapB.minZ[i])
                assertEquals(snapA.maxX[i], snapB.maxX[i])
                assertEquals(snapA.maxY[i], snapB.maxY[i])
                assertEquals(snapA.maxZ[i], snapB.maxZ[i])
                assertEquals(snapA.active[i], snapB.active[i])

                assertTrue(simA.posX[i] >= MovingEntitySimulation.MIN_X && simA.posX[i] < MovingEntitySimulation.MAX_X)
                assertTrue(simA.posY[i] >= MovingEntitySimulation.MIN_Y && simA.posY[i] < MovingEntitySimulation.MAX_Y)
                assertTrue(simA.posZ[i] >= MovingEntitySimulation.MIN_Z && simA.posZ[i] < MovingEntitySimulation.MAX_Z)

                if (simA.active[i] != initialActive[i]) {
                    toggledCount++
                }
            }
        }
        assertTrue(toggledCount > 0, "Expected active/alive flags to toggle deterministically over 25 ticks")
    }

    @Test
    fun `entity benchmark config validates bounds and flags heavy workloads`() {
        val defaults = EntityBenchmarkConfig.validate(
            EntityBenchmarkConfig.DEFAULT_ENTITIES,
            EntityBenchmarkConfig.DEFAULT_RAYS_PER_TICK,
            EntityBenchmarkConfig.DEFAULT_TICKS,
        )
        assertEquals(512, defaults.entities)
        assertEquals(4096, defaults.raysPerTick)
        assertEquals(100, defaults.ticks)
        assertFalse(defaults.isHeavyWorkload())

        val heavy = EntityBenchmarkConfig.validate(entities = 2048, raysPerTick = 8192, ticks = 100)
        assertTrue(heavy.isHeavyWorkload())

        assertThrows<IllegalArgumentException> { EntityBenchmarkConfig.validate(0, 1024, 10) }
        assertThrows<IllegalArgumentException> {
            EntityBenchmarkConfig.validate(EntityBenchmarkConfig.MAX_ENTITIES + 1, 1024, 10)
        }
        assertThrows<IllegalArgumentException> { EntityBenchmarkConfig.validate(512, 0, 10) }
        assertThrows<IllegalArgumentException> {
            EntityBenchmarkConfig.validate(512, EntityBenchmarkConfig.MAX_RAYS_PER_TICK + 1, 10)
        }
        assertThrows<IllegalArgumentException> { EntityBenchmarkConfig.validate(512, 1024, 0) }
        assertThrows<IllegalArgumentException> {
            EntityBenchmarkConfig.validate(512, 1024, EntityBenchmarkConfig.MAX_TICKS + 1)
        }
    }

    @Test
    fun `entity benchmark stats render separate snapshot, main-thread, round-trip, and memory lines`() {
        val cfg = EntityBenchmarkConfig(entities = 128, raysPerTick = 512, ticks = 10)
        val stats = EntityBenchmarkRunner.computeStats(
            label = "Chromoly Rust",
            config = cfg,
            snapshotSamplesNanos = LongArray(10) { 200_000L },
            mainSamplesNanos = LongArray(10) { 500_000L },
            roundTripSamplesNanos = LongArray(10) { 2_000_000L },
            hits = 400L,
            misses = 112L,
            heapDeltaBytes = 512L * 1024L,
            allocatedBytes = 1024L * 1024L,
        )
        assertTrue(abs(stats.avgSnapshotMs - 0.2) < 1e-6)
        assertTrue(abs(stats.avgMainMs - 0.5) < 1e-6)
        assertTrue(abs(stats.avgRoundTripMs - 2.0) < 1e-6)
        assertTrue(abs(stats.allocMbPerTick - 0.1) < 1e-6)

        val plain = PlainTextComponentSerializer.plainText()
        val lines = dev.chromoly.paper.PaperCardFormatter.entityBenchmarkLines(
            stats,
            dev.chromoly.paper.PaperCardFormatter.EMERALD,
            includeSeparateRoundTrip = true,
        ).map { plain.serialize(it) }
        assertEquals(5, lines.size)
        assertTrue(lines[1].contains("Snapshot/pack:"))
        assertTrue(lines[2].contains("Main-thread:"))
        assertTrue(lines[3].contains("Round-trip:"))
        assertTrue(lines[4].contains("Memory:"))
    }

    @Test
    fun `moving entity raycasts match exactly between Kotlin baseline and Rust Rayon`() {
        val resolved = NativeLibraryLoader.resolveAndExtract(version = "1.0.0")
        assumeTrue(resolved != null, "Skipping moving-entity FFM parity test (no native library).")

        val sim = MovingEntitySimulation(entityCount = 256, seed = 999L)
        val snap = EntitySnapshotArrays(256)
        val rays = RaycastBenchmarkRunner.buildRayBatch(raysPerTick = 512, tickIndex = 0)

        val runtime = ChromolyRuntime(ChromolyNative.load(resolved!!.path))
        runtime.start()
        try {
            val service = RaycastService(runtime)
            var totalHits = 0
            var totalMisses = 0

            for (tick in 0 until 3) {
                sim.step()
                sim.snapshotInto(snap)
                val jvmHits = JvmDynamicEntityRaycaster.raycastBatch(rays, snap)

                val future = service.submitEntityBatch(rays, sim.entityCount) { seg, off ->
                    sim.packIntoSegment(seg, off, service.stagingBuffers)
                }
                val deadline = System.currentTimeMillis() + 5_000L
                while (!future.isDone && System.currentTimeMillis() < deadline) {
                    runtime.drainCompletions()
                    Thread.onSpinWait()
                }
                assertTrue(future.isDone, "Timed out waiting for Rust entity batch on tick $tick")

                val rustHits = future.get()
                assertEquals(jvmHits.size, rustHits.size)
                for (i in jvmHits.indices) {
                    val j = jvmHits[i]
                    val r = rustHits[i]
                    assertEquals(j.rayId, r.rayId, "rayId mismatch at tick=$tick idx=$i")
                    assertEquals(j.hit, r.hit, "hit flag mismatch at tick=$tick idx=$i")
                    assertEquals(j.blockX, r.blockX, "targetId mismatch at tick=$tick idx=$i")
                    assertEquals(j.face, r.face, "face normal mismatch at tick=$tick idx=$i")
                    assertTrue(
                        abs(j.distance - r.distance) < 1e-4f,
                        "tHit mismatch at tick=$tick idx=$i: jvm=${j.distance}, rust=${r.distance}",
                    )
                    if (j.hit) totalHits++ else totalMisses++
                }
            }
            assertTrue(totalHits > 0, "Expected at least one moving-entity hit")
            assertTrue(totalMisses > 0, "Expected at least one moving-entity miss")
        } finally {
            assertTrue(runtime.shutdown(2_000L))
            NativeLibraryLoader.cleanup(resolved)
        }
    }
}
