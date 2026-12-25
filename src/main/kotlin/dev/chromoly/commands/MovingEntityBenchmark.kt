package dev.chromoly.commands

import dev.chromoly.compute.BlockFace
import dev.chromoly.compute.RayHit
import dev.chromoly.compute.RayInput
import dev.chromoly.compute.RaycastService
import dev.chromoly.protocol.ProtocolConstants
import dev.chromoly.protocol.ProtocolLayouts
import net.kyori.adventure.text.Component
import java.lang.foreign.MemorySegment
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Validated parameters for `/chromoly bench entities [entities] [raysPerTick] [ticks]`.
 */
data class EntityBenchmarkConfig(
    val entities: Int = DEFAULT_ENTITIES,
    val raysPerTick: Int = DEFAULT_RAYS_PER_TICK,
    val ticks: Int = DEFAULT_TICKS,
) {
    val totalRays: Long
        get() = raysPerTick.toLong() * ticks.toLong()

    val totalSlabTests: Long
        get() = totalRays * entities.toLong()

    /** Returns `true` when the workload is large enough to warrant an amber stall warning. */
    fun isHeavyWorkload(): Boolean =
        totalSlabTests > HEAVY_SLAB_TEST_THRESHOLD ||
            raysPerTick > HEAVY_RAYS_THRESHOLD ||
            ticks > HEAVY_TICKS_THRESHOLD

    companion object {
        const val DEFAULT_ENTITIES: Int = 512
        const val DEFAULT_RAYS_PER_TICK: Int = 4096
        const val DEFAULT_TICKS: Int = 100

        const val MIN_ENTITIES: Int = 1
        const val MAX_ENTITIES: Int = 4096

        const val MIN_RAYS_PER_TICK: Int = 1
        const val MAX_RAYS_PER_TICK: Int = 65_536

        const val MIN_TICKS: Int = 1
        const val MAX_TICKS: Int = 2_000

        const val HEAVY_SLAB_TEST_THRESHOLD: Long = 500_000_000L
        const val HEAVY_RAYS_THRESHOLD: Int = 16_384
        const val HEAVY_TICKS_THRESHOLD: Int = 500

        fun validate(entities: Int, raysPerTick: Int, ticks: Int): EntityBenchmarkConfig {
            require(entities in MIN_ENTITIES..MAX_ENTITIES) {
                "entities must be between $MIN_ENTITIES and $MAX_ENTITIES (got $entities)"
            }
            require(raysPerTick in MIN_RAYS_PER_TICK..MAX_RAYS_PER_TICK) {
                "raysPerTick must be between $MIN_RAYS_PER_TICK and $MAX_RAYS_PER_TICK (got $raysPerTick)"
            }
            require(ticks in MIN_TICKS..MAX_TICKS) {
                "ticks must be between $MIN_TICKS and $MAX_TICKS (got $ticks)"
            }
            return EntityBenchmarkConfig(entities = entities, raysPerTick = raysPerTick, ticks = ticks)
        }
    }
}

/**
 * Deterministic SplitMix64 PRNG using exact Long arithmetic (zero heap allocations).
 */
internal class SplitMix64(private var state: Long) {
    fun nextLong(): Long {
        state += -0x61c8864680b583ebL
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    /** Returns a deterministic value in `[0.0, 1.0)` snapped to 1/16 increments. */
    fun nextUnitSixteenths(): Double = ((nextLong() ushr 60) and 0xFL).toDouble() / 16.0

    /** Returns a deterministic integer in `[0, bound)`. */
    fun nextInt(bound: Int): Int = ((nextLong() ushr 33) % bound.toLong()).toInt()
}

/**
 * Flat SoA (Structure-of-Arrays) snapshot buffer for the pure Kotlin baseline raycaster.
 * Never touches live Bukkit `Entity` instances off-thread.
 */
class EntitySnapshotArrays(val count: Int) {
    val minX = DoubleArray(count)
    val minY = DoubleArray(count)
    val minZ = DoubleArray(count)
    val maxX = DoubleArray(count)
    val maxY = DoubleArray(count)
    val maxZ = DoubleArray(count)
    val targetId = IntArray(count)
    val active = BooleanArray(count)
}

/**
 * Deterministic seeded moving-entity hitbox simulation stored purely in flat primitive
 * arrays (position, velocity, extents, wrap bounds, active/alive flag).
 */
class MovingEntitySimulation(
    val entityCount: Int,
    seed: Long = DEFAULT_SEED,
) {
    val posX = DoubleArray(entityCount)
    val posY = DoubleArray(entityCount)
    val posZ = DoubleArray(entityCount)
    val velX = DoubleArray(entityCount)
    val velY = DoubleArray(entityCount)
    val velZ = DoubleArray(entityCount)
    val halfW = DoubleArray(entityCount)
    val height = DoubleArray(entityCount)
    val active = BooleanArray(entityCount)
    val entityId = IntArray(entityCount)

    private var tickCounter = 0

    init {
        require(entityCount > 0) { "entityCount must be positive (got $entityCount)" }
        val rng = SplitMix64(seed)
        for (i in 0 until entityCount) {
            entityId[i] = i
            posX[i] = MIN_X + rng.nextUnitSixteenths() * (MAX_X - MIN_X)
            posY[i] = MIN_Y + rng.nextUnitSixteenths() * (MAX_Y - MIN_Y)
            posZ[i] = MIN_Z + rng.nextUnitSixteenths() * (MAX_Z - MIN_Z)

            velX[i] = (rng.nextInt(5) - 2) * 0.25
            velY[i] = (rng.nextInt(3) - 1) * 0.125
            velZ[i] = (rng.nextInt(5) - 2) * 0.25

            halfW[i] = if ((i and 3) == 0) 0.5 else 0.375
            height[i] = if ((i and 1) == 0) 1.75 else 1.5
            active[i] = (i % 10) != 9 // 90% active, 10% inactive/dead initially
        }
    }

    /** Advances all entities one tick, wrapping smoothly inside bounds and cycling alive flags. */
    fun step() {
        tickCounter++
        val spanX = MAX_X - MIN_X
        val spanY = MAX_Y - MIN_Y
        val spanZ = MAX_Z - MIN_Z
        for (i in 0 until entityCount) {
            posX[i] = wrap(posX[i] + velX[i], MIN_X, MAX_X, spanX)
            posY[i] = wrap(posY[i] + velY[i], MIN_Y, MAX_Y, spanY)
            posZ[i] = wrap(posZ[i] + velZ[i], MIN_Z, MAX_Z, spanZ)
            // Deterministically toggle a small subset of entities alive/dead every tick.
            if (((i + tickCounter) % 20) == 0) {
                active[i] = !active[i]
            }
        }
    }

    /** Packs current entity hitboxes into a flat JVM [EntitySnapshotArrays] buffer. */
    fun snapshotInto(out: EntitySnapshotArrays) {
        for (i in 0 until entityCount) {
            val hw = halfW[i]
            val px = posX[i]
            val py = posY[i]
            val pz = posZ[i]
            out.minX[i] = px - hw
            out.maxX[i] = px + hw
            out.minY[i] = py
            out.maxY[i] = py + height[i]
            out.minZ[i] = pz - hw
            out.maxZ[i] = pz + hw
            out.targetId[i] = entityId[i]
            out.active[i] = active[i]
        }
    }

    /** Packs current entity hitboxes directly as flat 56-byte `EntityAabb` structs in off-heap memory. */
    fun packIntoSegment(segment: MemorySegment, baseOffset: Long) {
        var cursor = baseOffset
        for (i in 0 until entityCount) {
            val hw = halfW[i]
            val px = posX[i]
            val py = posY[i]
            val pz = posZ[i]
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MIN_X, px - hw)
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MIN_Y, py)
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MIN_Z, pz - hw)
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MAX_X, px + hw)
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MAX_Y, py + height[i])
            segment.set(ProtocolLayouts.LE_DOUBLE, cursor + ProtocolLayouts.ENTITY_MAX_Z, pz + hw)
            segment.set(ProtocolLayouts.LE_INT, cursor + ProtocolLayouts.ENTITY_TARGET_ID, entityId[i])
            segment.set(ProtocolLayouts.LE_BYTE, cursor + ProtocolLayouts.ENTITY_ACTIVE, if (active[i]) 1 else 0)
            segment.set(ProtocolLayouts.LE_BYTE, cursor + 53L, 0)
            segment.set(ProtocolLayouts.LE_BYTE, cursor + 54L, 0)
            segment.set(ProtocolLayouts.LE_BYTE, cursor + 55L, 0)
            cursor += ProtocolConstants.ENTITY_AABB_SIZE
        }
    }

    private fun wrap(value: Double, min: Double, max: Double, span: Double): Double = when {
        value < min -> value + span
        value >= max -> value - span
        else -> value
    }

    companion object {
        const val DEFAULT_SEED: Long = 0x434D4C59_5F454E54L // "CMLY_ENT"
        const val MIN_X: Double = -40.0
        const val MAX_X: Double = 40.0
        const val MIN_Y: Double = 0.0
        const val MAX_Y: Double = 6.0
        const val MIN_Z: Double = 4.0
        const val MAX_Z: Double = 44.0
    }
}

/**
 * Pure Kotlin slab raycaster operating over a flat [EntitySnapshotArrays] snapshot.
 * Matches Rust's `raycast_dynamic_entities_single` bit-for-bit.
 */
object JvmDynamicEntityRaycaster {
    private const val DOUBLE_EPSILON: Double = 2.220446049250313E-16

    fun raycastSingle(input: RayInput, snap: EntitySnapshotArrays): RayHit {
        val miss = RayHit(
            hitX = 0.0,
            hitY = 0.0,
            hitZ = 0.0,
            distance = 0f,
            rayId = input.rayId,
            blockX = -1,
            blockY = 0,
            blockZ = 0,
            face = BlockFace.NONE,
            hit = false,
        )

        if (!input.maxDistance.isFinite() || input.maxDistance <= 0f) return miss
        if (!input.originX.isFinite() || !input.originY.isFinite() || !input.originZ.isFinite()) return miss

        val dx = input.dirX.toDouble()
        val dy = input.dirY.toDouble()
        val dz = input.dirZ.toDouble()
        val lenSq = dx * dx + dy * dy + dz * dz
        if (!lenSq.isFinite() || lenSq <= DOUBLE_EPSILON) return miss

        val invLen = 1.0 / sqrt(lenSq)
        val ndx = dx * invLen
        val ndy = dy * invLen
        val ndz = dz * invLen

        val ox = input.originX
        val oy = input.originY
        val oz = input.originZ

        var bestT = input.maxDistance.toDouble()
        var bestTarget = -1
        var bestFace = BlockFace.NONE

        val n = snap.count
        for (i in 0 until n) {
            if (!snap.active[i]) continue

            val bMinX = snap.minX[i]
            val bMaxX = snap.maxX[i]
            val bMinY = snap.minY[i]
            val bMaxY = snap.maxY[i]
            val bMinZ = snap.minZ[i]
            val bMaxZ = snap.maxZ[i]

            var tMin = 0.0
            var tMax = bestT
            var hitFace = BlockFace.NONE
            var hitBox = true

            if (ndx == 0.0) {
                if (ox < bMinX || ox > bMaxX) hitBox = false
            } else {
                val inv = 1.0 / ndx
                val t1 = (bMinX - ox) * inv
                val t2 = (bMaxX - ox) * inv
                val near: Double
                val far: Double
                val face: BlockFace
                if (t1 <= t2) {
                    near = t1; far = t2; face = BlockFace.WEST
                } else {
                    near = t2; far = t1; face = BlockFace.EAST
                }
                if (near > tMin) {
                    tMin = near; hitFace = face
                }
                if (far < tMax) tMax = far
                if (tMin > tMax) hitBox = false
            }

            if (hitBox) {
                if (ndy == 0.0) {
                    if (oy < bMinY || oy > bMaxY) hitBox = false
                } else {
                    val inv = 1.0 / ndy
                    val t1 = (bMinY - oy) * inv
                    val t2 = (bMaxY - oy) * inv
                    val near: Double
                    val far: Double
                    val face: BlockFace
                    if (t1 <= t2) {
                        near = t1; far = t2; face = BlockFace.DOWN
                    } else {
                        near = t2; far = t1; face = BlockFace.UP
                    }
                    if (near > tMin) {
                        tMin = near; hitFace = face
                    }
                    if (far < tMax) tMax = far
                    if (tMin > tMax) hitBox = false
                }
            }

            if (hitBox) {
                if (ndz == 0.0) {
                    if (oz < bMinZ || oz > bMaxZ) hitBox = false
                } else {
                    val inv = 1.0 / ndz
                    val t1 = (bMinZ - oz) * inv
                    val t2 = (bMaxZ - oz) * inv
                    val near: Double
                    val far: Double
                    val face: BlockFace
                    if (t1 <= t2) {
                        near = t1; far = t2; face = BlockFace.NORTH
                    } else {
                        near = t2; far = t1; face = BlockFace.SOUTH
                    }
                    if (near > tMin) {
                        tMin = near; hitFace = face
                    }
                    if (far < tMax) tMax = far
                    if (tMin > tMax) hitBox = false
                }
            }

            if (hitBox && tMax >= 0.0 && tMin >= 0.0 && tMin <= bestT) {
                if (bestTarget == -1 || tMin < bestT) {
                    bestT = tMin
                    bestTarget = snap.targetId[i]
                    bestFace = hitFace
                }
            }
        }

        if (bestTarget < 0) return miss

        return RayHit(
            hitX = ox + ndx * bestT,
            hitY = oy + ndy * bestT,
            hitZ = oz + ndz * bestT,
            distance = bestT.toFloat(),
            rayId = input.rayId,
            blockX = bestTarget,
            blockY = 0,
            blockZ = 0,
            face = bestFace,
            hit = true,
        )
    }

    fun raycastBatch(inputs: List<RayInput>, snap: EntitySnapshotArrays): List<RayHit> {
        val out = ArrayList<RayHit>(inputs.size)
        for (i in inputs.indices) {
            out.add(raycastSingle(inputs[i], snap))
        }
        return out
    }
}

/**
 * Aggregate metrics for `/chromoly bench entities`, including Snapshot/Pack Time
 * reported separately from Main-Thread Time and Async Round-Trip Time.
 */
data class EntityBenchmarkStats(
    val label: String,
    val config: EntityBenchmarkConfig,
    val hits: Long,
    val misses: Long,
    val avgSnapshotMs: Double,
    val p99SnapshotMs: Double,
    val avgMainMs: Double,
    val p99MainMs: Double,
    val avgRoundTripMs: Double,
    val p99RoundTripMs: Double,
    val totalDurationMs: Double,
    val heapDeltaBytes: Long,
    val allocatedBytes: Long,
) {
    val avgMainBudgetPct: Double
        get() = (avgMainMs / BenchmarkStats.PAPER_TICK_BUDGET_MS) * 100.0
    val p99MainBudgetPct: Double
        get() = (p99MainMs / BenchmarkStats.PAPER_TICK_BUDGET_MS) * 100.0
    val avgRoundTripBudgetPct: Double
        get() = (avgRoundTripMs / BenchmarkStats.PAPER_TICK_BUDGET_MS) * 100.0
    val p99RoundTripBudgetPct: Double
        get() = (p99RoundTripMs / BenchmarkStats.PAPER_TICK_BUDGET_MS) * 100.0
    val allocMbPerTick: Double
        get() = if (config.ticks > 0) (allocatedBytes / BenchmarkStats.BYTES_PER_MB) / config.ticks else 0.0
    val allocMbPerSec: Double
        get() = if (totalDurationMs > 0.0) {
            (allocatedBytes / BenchmarkStats.BYTES_PER_MB) / (totalDurationMs / 1000.0)
        } else {
            0.0
        }

    fun toCardLines(highlightColor: String, includeSeparateRoundTrip: Boolean): List<Component> {
        val heapMb = heapDeltaBytes / BenchmarkStats.BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val mainAvgColor = budgetColor(avgMainBudgetPct)
        val mainP99Color = budgetColor(p99MainBudgetPct)
        val rtAvgColor = budgetColor(avgRoundTripBudgetPct)
        val rtP99Color = budgetColor(p99RoundTripBudgetPct)
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE

        val lines = ArrayList<Component>(5)
        lines.add(ChromolyPalette.render("  <$highlightColor><b>$label</b></$highlightColor>"))
        lines.add(
            ChromolyPalette.render(
                "    <$s>Snapshot/pack:</$s> <$w>${"%.3f".format(avgSnapshotMs)} ms</$w> <$s>avg</$s>" +
                    " <$d>·</$d> <$w>${"%.3f".format(p99SnapshotMs)} ms</$w> <$s>p99</$s>",
            ),
        )
        lines.add(
            ChromolyPalette.render(
                "    <$s>Main-thread:</$s> <$w>${"%.3f".format(avgMainMs)} ms</$w> <$mainAvgColor>(${"%.1f".format(avgMainBudgetPct)}% of 50 ms)</$mainAvgColor>" +
                    " <$d>·</$d> <$w>${"%.3f".format(p99MainMs)} ms</$w> <$s>p99</$s> <$mainP99Color>(${"%.1f".format(p99MainBudgetPct)}%)</$mainP99Color>",
            ),
        )
        if (includeSeparateRoundTrip) {
            lines.add(
                ChromolyPalette.render(
                    "    <$s>Round-trip:</$s> <$w>${"%.3f".format(avgRoundTripMs)} ms</$w> <$rtAvgColor>(${"%.1f".format(avgRoundTripBudgetPct)}% of 50 ms)</$rtAvgColor>" +
                        " <$d>·</$d> <$w>${"%.3f".format(p99RoundTripMs)} ms</$w> <$s>p99</$s> <$rtP99Color>(${"%.1f".format(p99RoundTripBudgetPct)}%)</$rtP99Color>",
                ),
            )
        }
        lines.add(
            ChromolyPalette.render(
                "    <$s>Memory:</$s> <$w>${sign}${"%.2f".format(heapMb)} MB</$w> <$s>net</$s>" +
                    " <$d>·</$d> <$w>${"%.3f".format(allocMbPerTick)} MB/tick</$w> <$s>(${"%.2f".format(allocMbPerSec)} MB/s)</$s>",
            ),
        )
        return lines
    }

    private fun budgetColor(pct: Double): String = when {
        pct < 25.0 -> ChromolyPalette.EMERALD
        pct < 80.0 -> ChromolyPalette.WHITE
        else -> ChromolyPalette.AMBER
    }
}

/**
 * Runs deterministic moving-entity hitbox benchmarks for both pure Kotlin and Chromoly Rust.
 */
object EntityBenchmarkRunner {
    private fun meanAndP99Ms(samplesNanos: LongArray): Triple<Double, Double, Double> {
        var sum = 0.0
        for (ns in samplesNanos) {
            sum += ns.toDouble()
        }
        val totalMs = sum / 1_000_000.0
        val avgMs = totalMs / samplesNanos.size
        val sorted = samplesNanos.clone()
        sorted.sort()
        val p99Idx = (ceil(sorted.size * 0.99).toInt() - 1).coerceIn(0, sorted.lastIndex)
        val p99Ms = sorted[p99Idx] / 1_000_000.0
        return Triple(avgMs, p99Ms, totalMs)
    }

    fun computeStats(
        label: String,
        config: EntityBenchmarkConfig,
        snapshotSamplesNanos: LongArray,
        mainSamplesNanos: LongArray,
        roundTripSamplesNanos: LongArray,
        hits: Long,
        misses: Long,
        heapDeltaBytes: Long,
        allocatedBytes: Long,
    ): EntityBenchmarkStats {
        val (avgSnap, p99Snap, _) = meanAndP99Ms(snapshotSamplesNanos)
        val (avgMain, p99Main, _) = meanAndP99Ms(mainSamplesNanos)
        val (avgRt, p99Rt, totalRt) = meanAndP99Ms(roundTripSamplesNanos)
        return EntityBenchmarkStats(
            label = label,
            config = config,
            hits = hits,
            misses = misses,
            avgSnapshotMs = avgSnap,
            p99SnapshotMs = p99Snap,
            avgMainMs = avgMain,
            p99MainMs = p99Main,
            avgRoundTripMs = avgRt,
            p99RoundTripMs = p99Rt,
            totalDurationMs = totalRt,
            heapDeltaBytes = heapDeltaBytes,
            allocatedBytes = allocatedBytes,
        )
    }

    fun runJvmBaseline(
        config: EntityBenchmarkConfig,
        batches: List<List<RayInput>>,
        gcBeforePhase: Boolean = true,
        seed: Long = MovingEntitySimulation.DEFAULT_SEED,
    ): EntityBenchmarkStats {
        if (gcBeforePhase) {
            RaycastBenchmarkRunner.runPrePhaseGc()
        }

        val sim = MovingEntitySimulation(config.entities, seed = seed)
        val snap = EntitySnapshotArrays(config.entities)
        val snapSamples = LongArray(batches.size)
        val mainSamples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L
        var allocatedBytes = 0L

        val heapStart = RaycastBenchmarkRunner.usedHeapBytes()
        for (tick in batches.indices) {
            val tickHeapBefore = RaycastBenchmarkRunner.usedHeapBytes()
            val tStart = System.nanoTime()
            sim.step()
            sim.snapshotInto(snap)
            val snapNanos = System.nanoTime() - tStart

            val results = JvmDynamicEntityRaycaster.raycastBatch(batches[tick], snap)
            val totalNanos = System.nanoTime() - tStart
            val tickHeapDelta = RaycastBenchmarkRunner.usedHeapBytes() - tickHeapBefore
            if (tickHeapDelta > 0L) {
                allocatedBytes += tickHeapDelta
            }
            snapSamples[tick] = snapNanos
            mainSamples[tick] = totalNanos
            for (r in results) {
                if (r.hit) hits++ else misses++
            }
        }
        val heapDelta = RaycastBenchmarkRunner.usedHeapBytes() - heapStart

        return computeStats(
            label = "JVM Baseline",
            config = config,
            snapshotSamplesNanos = snapSamples,
            mainSamplesNanos = mainSamples,
            roundTripSamplesNanos = mainSamples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }

    fun runRustBenchmark(
        config: EntityBenchmarkConfig,
        batches: List<List<RayInput>>,
        service: RaycastService,
        gcBeforePhase: Boolean = true,
        timeoutPerTickMs: Long = 5_000L,
        seed: Long = MovingEntitySimulation.DEFAULT_SEED,
    ): EntityBenchmarkStats {
        val maxRays = service.maxRaysPerEntityBatch(config.entities)
        require(maxRays >= 1) {
            "Entity snapshot (${config.entities} entities × ${ProtocolConstants.ENTITY_AABB_SIZE} B) exceeds slab partition capacity."
        }
        if (gcBeforePhase) {
            RaycastBenchmarkRunner.runPrePhaseGc()
        }

        val sim = MovingEntitySimulation(config.entities, seed = seed)
        val snapSamples = LongArray(batches.size)
        val mainSamples = LongArray(batches.size)
        val rtSamples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L
        var allocatedBytes = 0L

        val heapStart = RaycastBenchmarkRunner.usedHeapBytes()
        for (tick in batches.indices) {
            val batch = batches[tick]
            val tickHeapBefore = RaycastBenchmarkRunner.usedHeapBytes()

            val tickStart = System.nanoTime()
            sim.step()
            val stepNanos = System.nanoTime() - tickStart

            var packNanos = 0L
            val futures = if (batch.size <= maxRays) {
                listOf(
                    service.submitEntityBatch(batch, config.entities) { seg, off ->
                        val pStart = System.nanoTime()
                        sim.packIntoSegment(seg, off)
                        packNanos += System.nanoTime() - pStart
                    },
                )
            } else {
                batch.chunked(maxRays).map { chunk ->
                    service.submitEntityBatch(chunk, config.entities) { seg, off ->
                        val pStart = System.nanoTime()
                        sim.packIntoSegment(seg, off)
                        packNanos += System.nanoTime() - pStart
                    }
                }
            }
            val submitNanos = System.nanoTime() - tickStart

            val deadline = System.currentTimeMillis() + timeoutPerTickMs
            var drainWorkNanos = 0L
            var allDone = false
            while (!allDone) {
                val dStart = System.nanoTime()
                val drained = service.drainCompletions()
                if (drained > 0) {
                    drainWorkNanos += System.nanoTime() - dStart
                }
                allDone = futures.all { it.isDone }
                if (!allDone) {
                    if (System.currentTimeMillis() >= deadline) {
                        error("Timed out waiting for Rust entity benchmark completion on tick $tick")
                    }
                    Thread.onSpinWait()
                }
            }
            val roundTripNanos = System.nanoTime() - tickStart
            val mainThreadNanos = submitNanos + drainWorkNanos

            val tickHeapDelta = RaycastBenchmarkRunner.usedHeapBytes() - tickHeapBefore
            if (tickHeapDelta > 0L) {
                allocatedBytes += tickHeapDelta
            }
            snapSamples[tick] = stepNanos + packNanos
            mainSamples[tick] = mainThreadNanos
            rtSamples[tick] = roundTripNanos

            for (f in futures) {
                val results = f.get()
                for (r in results) {
                    if (r.hit) hits++ else misses++
                }
            }
        }
        val heapDelta = RaycastBenchmarkRunner.usedHeapBytes() - heapStart

        return computeStats(
            label = "Chromoly Rust",
            config = config,
            snapshotSamplesNanos = snapSamples,
            mainSamplesNanos = mainSamples,
            roundTripSamplesNanos = rtSamples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }
}
