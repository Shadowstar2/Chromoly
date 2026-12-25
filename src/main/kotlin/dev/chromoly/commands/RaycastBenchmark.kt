package dev.chromoly.commands

import dev.chromoly.compute.BlockFace
import dev.chromoly.compute.RayHit
import dev.chromoly.compute.RayInput
import dev.chromoly.compute.RaycastService
import dev.chromoly.protocol.ProtocolConstants
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Clean, muted Adventure/MiniMessage color palette for Chromoly command output.
 * Avoids neon clutter while keeping headers, labels, values, wins, and warnings scannable.
 */
object ChromolyPalette {
    val mm: MiniMessage = MiniMessage.miniMessage()

    const val AQUA: String = "#67e8f9"     // headers / borders
    const val SLATE: String = "#94a3b8"    // labels / secondary copy
    const val DIM: String = "#64748b"      // separators
    const val WHITE: String = "#f8fafc"    // crisp numeric values
    const val EMERALD: String = "#6ee7b7"  // Chromoly wins / healthy status
    const val AMBER: String = "#fcd34d"    // warnings / timeouts / slower

    fun render(template: String): Component = mm.deserialize(template)
}

/**
 * Parameters for `/chromoly bench [raysPerTick] [ticks]`.
 */
data class BenchmarkConfig(
    val raysPerTick: Int = DEFAULT_RAYS_PER_TICK,
    val ticks: Int = DEFAULT_TICKS,
) {
    companion object {
        const val DEFAULT_RAYS_PER_TICK: Int = 4096
        const val DEFAULT_TICKS: Int = 100
        const val MIN_RAYS_PER_TICK: Int = 1
        const val MAX_RAYS_PER_TICK: Int = 65_536
        const val MIN_TICKS: Int = 1
        const val MAX_TICKS: Int = 2_000

        /** Validates and returns a [BenchmarkConfig], throwing [IllegalArgumentException] if out of bounds. */
        fun validate(raysPerTick: Int, ticks: Int): BenchmarkConfig {
            require(raysPerTick in MIN_RAYS_PER_TICK..MAX_RAYS_PER_TICK) {
                "raysPerTick must be between $MIN_RAYS_PER_TICK and $MAX_RAYS_PER_TICK (got $raysPerTick)"
            }
            require(ticks in MIN_TICKS..MAX_TICKS) {
                "ticks must be between $MIN_TICKS and $MAX_TICKS (got $ticks)"
            }
            return BenchmarkConfig(raysPerTick = raysPerTick, ticks = ticks)
        }
    }
}

/**
 * Aggregate timing, Paper 50 ms tick-budget percentage, heap delta, and allocation rate
 * statistics for a single benchmark backend.
 */
data class BenchmarkStats(
    val label: String,
    val ticks: Int,
    val raysPerTick: Int,
    val hits: Long,
    val misses: Long,
    val avgTickMs: Double,
    val p99TickMs: Double,
    val totalDurationMs: Double,
    val heapDeltaBytes: Long,
    val allocatedBytes: Long,
) {
    val totalRays: Long
        get() = ticks.toLong() * raysPerTick.toLong()

    /** Average tick duration as a percentage of the 50 ms Paper tick budget. */
    val avgBudgetPct: Double
        get() = (avgTickMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** p99 tick duration as a percentage of the 50 ms Paper tick budget. */
    val p99BudgetPct: Double
        get() = (p99TickMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** Estimated allocation rate in MB per tick (`totalPositiveDeltas / ticks`). */
    val allocMbPerTick: Double
        get() = if (ticks > 0) (allocatedBytes / BYTES_PER_MB) / ticks else 0.0

    /** Estimated allocation rate in MB per second (`totalPositiveDeltas / totalSeconds`). */
    val allocMbPerSec: Double
        get() = if (totalDurationMs > 0.0) (allocatedBytes / BYTES_PER_MB) / (totalDurationMs / 1000.0) else 0.0

    fun formatLine(): String {
        val heapMb = heapDeltaBytes / BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        return "[$label] avg=${"%.3f".format(avgTickMs)} ms (${"%.1f".format(avgBudgetPct)}% of 50 ms) | " +
            "p99=${"%.3f".format(p99TickMs)} ms (${"%.1f".format(p99BudgetPct)}% of 50 ms) | " +
            "heap=${sign}${"%.2f".format(heapMb)} MB | " +
            "alloc=${"%.3f".format(allocMbPerTick)} MB/tick (${"%.2f".format(allocMbPerSec)} MB/s) | " +
            "hits=$hits | misses=$misses"
    }

    /** Formats a styled Adventure/MiniMessage line with [highlight] color for the backend label. */
    fun toComponent(highlightColor: String): Component {
        val heapMb = heapDeltaBytes / BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val avgColor = budgetColor(avgBudgetPct)
        val p99Color = budgetColor(p99BudgetPct)
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        return ChromolyPalette.render(
            "<$highlightColor><b>$label</b></$highlightColor> " +
                "<$s>avg</$s> <$w>${"%.3f".format(avgTickMs)} ms</$w> <$avgColor>(${"%.1f".format(avgBudgetPct)}%)</$avgColor> " +
                "<$d>│</$d> <$s>p99</$s> <$w>${"%.3f".format(p99TickMs)} ms</$w> <$p99Color>(${"%.1f".format(p99BudgetPct)}%)</$p99Color> " +
                "<$d>│</$d> <$s>heap</$s> <$w>${sign}${"%.2f".format(heapMb)} MB</$w> " +
                "<$d>│</$d> <$s>alloc</$s> <$w>${"%.3f".format(allocMbPerTick)} MB/t</$w> <$s>(${"%.2f".format(allocMbPerSec)} MB/s)</$s> " +
                "<$d>│</$d> <$s>hits</$s> <$w>$hits</$w>",
        )
    }

    private fun budgetColor(pct: Double): String = when {
        pct < 25.0 -> ChromolyPalette.EMERALD
        pct < 80.0 -> ChromolyPalette.WHITE
        else -> ChromolyPalette.AMBER
    }

    companion object {
        const val PAPER_TICK_BUDGET_MS: Double = 50.0
        const val BYTES_PER_MB: Double = 1024.0 * 1024.0
    }
}

/**
 * Axis-aligned bounding box for the deterministic 512-entity hitbox benchmark scene.
 */
data class Aabb(
    val targetId: Int,
    val minX: Double,
    val minY: Double,
    val minZ: Double,
    val maxX: Double,
    val maxY: Double,
    val maxZ: Double,
)

/**
 * Deterministic static scene of 512 entity-sized 3D AABBs matching `rust-core/src/lib.rs`
 * bit-for-bit. Every coordinate is an exact dyadic rational (multiple of 0.125).
 */
object JvmAabbScene {
    private const val DOUBLE_EPSILON: Double = 2.220446049250313E-16
    const val BOX_COUNT: Int = ProtocolConstants.AABB_SCENE_COUNT

    val boxes: Array<Aabb> = Array(BOX_COUNT) { id ->
        val gx = (id % 32).toDouble()
        val gz = (id / 32).toDouble()
        val cx = (gx - 16.0) * 2.5 + 0.5
        val cz = gz * 2.5 + 4.0
        val baseY = ((id * 3) % 8).toDouble() * 0.5
        Aabb(
            targetId = id,
            minX = cx - 0.375,
            maxX = cx + 0.375,
            minY = baseY,
            maxY = baseY + 1.75,
            minZ = cz - 0.375,
            maxZ = cz + 0.375,
        )
    }

    /**
     * Tests a single ray against all 512 AABBs using the slab method and returns the closest
     * intersection (`blockX` stores `targetId`, or `-1` on miss; `face` stores hit normal).
     */
    fun raycastSingle(input: RayInput, scene: Array<Aabb> = boxes): RayHit {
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

        for (aabb in scene) {
            var tMin = 0.0
            var tMax = bestT
            var hitFace = BlockFace.NONE
            var hitBox = true

            // X slab
            if (ndx == 0.0) {
                if (ox < aabb.minX || ox > aabb.maxX) hitBox = false
            } else {
                val inv = 1.0 / ndx
                val t1 = (aabb.minX - ox) * inv
                val t2 = (aabb.maxX - ox) * inv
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

            // Y slab
            if (hitBox) {
                if (ndy == 0.0) {
                    if (oy < aabb.minY || oy > aabb.maxY) hitBox = false
                } else {
                    val inv = 1.0 / ndy
                    val t1 = (aabb.minY - oy) * inv
                    val t2 = (aabb.maxY - oy) * inv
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

            // Z slab
            if (hitBox) {
                if (ndz == 0.0) {
                    if (oz < aabb.minZ || oz > aabb.maxZ) hitBox = false
                } else {
                    val inv = 1.0 / ndz
                    val t1 = (aabb.minZ - oz) * inv
                    val t2 = (aabb.maxZ - oz) * inv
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
                    bestTarget = aabb.targetId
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

    fun raycastBatch(inputs: List<RayInput>, scene: Array<Aabb> = boxes): List<RayHit> {
        val out = ArrayList<RayHit>(inputs.size)
        for (i in inputs.indices) {
            out.add(raycastSingle(inputs[i], scene))
        }
        return out
    }
}

/**
 * Generates deterministic ray batches aimed across the 512-entity AABB scene and computes
 * average, p99, 50 ms Paper tick-budget %, heap delta, and allocation rate statistics.
 */
object RaycastBenchmarkRunner {
    /**
     * Builds one deterministic ray batch fanned across the 512-AABB entity hitbox grid
     * (`x in [-40, 40]`, `y in [0, 5]`, `z in [4, 41.5]`), mixing direct hits and misses.
     */
    fun buildRayBatch(raysPerTick: Int, tickIndex: Int = 0): List<RayInput> {
        val batch = ArrayList<RayInput>(raysPerTick)
        val yShift = (tickIndex % 5) * 0.25
        for (i in 0 until raysPerTick) {
            val col = i % 32
            val gx = (col - 16) * 2.5 + 0.5
            val offsetX = if ((i and 3) == 3) 1.25 else 0.0 // ~25% clean misses between columns
            val oy = ((i * 3) % 8) * 0.5 + 0.75 + yShift * 0.5
            val dz = if ((i and 7) == 7) -1f else 1f // occasional backward ray miss
            val tiltX = ((i % 5) - 2) * 0.04f
            batch.add(
                RayInput(
                    originX = gx + offsetX,
                    originY = oy,
                    originZ = 0.0,
                    dirX = tiltX,
                    dirY = 0f,
                    dirZ = dz,
                    maxDistance = 64f,
                    rayId = i,
                ),
            )
        }
        return batch
    }

    /** Computes mean, nearest-rank p99 (ms), budget percentages, and allocation rate from samples. */
    fun computeStats(
        label: String,
        config: BenchmarkConfig,
        samplesNanos: LongArray,
        hits: Long,
        misses: Long,
        heapDeltaBytes: Long,
        allocatedBytes: Long = heapDeltaBytes.coerceAtLeast(0L),
    ): BenchmarkStats {
        require(samplesNanos.isNotEmpty()) { "samplesNanos must not be empty" }
        var sum = 0.0
        for (ns in samplesNanos) {
            sum += ns.toDouble()
        }
        val totalMs = sum / 1_000_000.0
        val avgMs = totalMs / samplesNanos.size
        val sorted = samplesNanos.clone()
        sorted.sort()
        val p99Index = (ceil(sorted.size * 0.99).toInt() - 1).coerceIn(0, sorted.lastIndex)
        val p99Ms = sorted[p99Index] / 1_000_000.0

        return BenchmarkStats(
            label = label,
            ticks = config.ticks,
            raysPerTick = config.raysPerTick,
            hits = hits,
            misses = misses,
            avgTickMs = avgMs,
            p99TickMs = p99Ms,
            totalDurationMs = totalMs,
            heapDeltaBytes = heapDeltaBytes,
            allocatedBytes = allocatedBytes,
        )
    }

    /** Returns current approximate used JVM heap bytes (`totalMemory - freeMemory`). */
    fun usedHeapBytes(runtime: Runtime = Runtime.getRuntime()): Long =
        runtime.totalMemory() - runtime.freeMemory()

    /** Runs the pure Kotlin main-thread 512-AABB slab intersection baseline benchmark. */
    fun runJvmBaseline(config: BenchmarkConfig, batches: List<List<RayInput>>): BenchmarkStats {
        val samples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L
        var allocatedBytes = 0L

        val heapStart = usedHeapBytes()
        for (tick in batches.indices) {
            val tickHeapBefore = usedHeapBytes()
            val start = System.nanoTime()
            val results = JvmAabbScene.raycastBatch(batches[tick])
            val elapsed = System.nanoTime() - start
            val tickHeapDelta = usedHeapBytes() - tickHeapBefore
            if (tickHeapDelta > 0L) {
                allocatedBytes += tickHeapDelta
            }
            samples[tick] = elapsed
            for (r in results) {
                if (r.hit) hits++ else misses++
            }
        }
        val heapDelta = usedHeapBytes() - heapStart

        return computeStats(
            label = "JVM Baseline",
            config = config,
            samplesNanos = samples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }

    /** Runs the Chromoly Rust (FFM + Rayon) 512-AABB slab intersection round-trip benchmark. */
    fun runRustBenchmark(
        config: BenchmarkConfig,
        batches: List<List<RayInput>>,
        service: RaycastService,
        timeoutPerTickMs: Long = 5_000L,
    ): BenchmarkStats {
        val maxPerBatch = service.maxRaysPerBatch().coerceAtLeast(1)
        val samples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L
        var allocatedBytes = 0L

        val heapStart = usedHeapBytes()
        for (tick in batches.indices) {
            val batch = batches[tick]
            val tickHeapBefore = usedHeapBytes()
            val start = System.nanoTime()

            val futures = if (batch.size <= maxPerBatch) {
                listOf(service.submitBatch(batch, flags = ProtocolConstants.FLAG_SCENE_MULTI_AABB))
            } else {
                batch.chunked(maxPerBatch).map {
                    service.submitBatch(it, flags = ProtocolConstants.FLAG_SCENE_MULTI_AABB)
                }
            }

            val deadline = System.currentTimeMillis() + timeoutPerTickMs
            var allDone = false
            while (!allDone) {
                service.drainCompletions()
                allDone = futures.all { it.isDone }
                if (!allDone) {
                    if (System.currentTimeMillis() >= deadline) {
                        error("Timed out waiting for Rust benchmark completion on tick $tick")
                    }
                    Thread.onSpinWait()
                }
            }
            val elapsed = System.nanoTime() - start
            val tickHeapDelta = usedHeapBytes() - tickHeapBefore
            if (tickHeapDelta > 0L) {
                allocatedBytes += tickHeapDelta
            }
            samples[tick] = elapsed

            for (f in futures) {
                val results = f.get()
                for (r in results) {
                    if (r.hit) hits++ else misses++
                }
            }
        }
        val heapDelta = usedHeapBytes() - heapStart

        return computeStats(
            label = "Chromoly Rust",
            config = config,
            samplesNanos = samples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }
}
