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

    const val AQUA: String = "#67e8f9"     // headers / subtle accents
    const val SLATE: String = "#94a3b8"    // muted gray labels
    const val DIM: String = "#64748b"      // separators / bullets
    const val WHITE: String = "#f8fafc"    // crisp values
    const val EMERALD: String = "#6ee7b7"  // healthy / Chromoly wins
    const val AMBER: String = "#fcd34d"    // warnings / degraded / restart notice
    const val RED: String = "#f87171"      // errors / failures

    fun render(template: String): Component = mm.deserialize(template)

    /** Renders a Spark-style card header using the configured MiniMessage [prefix]. */
    fun header(prefix: String, title: String): Component =
        render("$prefix <$WHITE><b>$title</b></$WHITE>")

    /** Renders an indented label/value line with optional trailing detail. */
    fun field(label: String, value: String, valueColor: String = WHITE, indent: String = "  "): Component =
        render("$indent<$SLATE>$label:</$SLATE> <$valueColor>$value</$valueColor>")

    /** Renders an indented warning/notice line in amber. */
    fun warn(text: String, indent: String = "  "): Component =
        render("$indent<$AMBER>$text</$AMBER>")

    /** Renders an indented error line in red. */
    fun error(text: String, indent: String = "  "): Component =
        render("$indent<$RED>$text</$RED>")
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
 * Aggregate timing (main-thread MSPT vs async round-trip), Paper 50 ms tick-budget
 * percentages, heap delta, and allocation rate statistics for a single benchmark backend.
 */
data class BenchmarkStats(
    val label: String,
    val ticks: Int,
    val raysPerTick: Int,
    val hits: Long,
    val misses: Long,
    val avgMainMs: Double,
    val p99MainMs: Double,
    val avgRoundTripMs: Double,
    val p99RoundTripMs: Double,
    val totalDurationMs: Double,
    val heapDeltaBytes: Long,
    val allocatedBytes: Long,
) {
    val totalRays: Long
        get() = ticks.toLong() * raysPerTick.toLong()

    /** Average main-thread time as a percentage of the 50 ms Paper tick budget. */
    val avgMainBudgetPct: Double
        get() = (avgMainMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** p99 main-thread time as a percentage of the 50 ms Paper tick budget. */
    val p99MainBudgetPct: Double
        get() = (p99MainMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** Average async round-trip time as a percentage of the 50 ms Paper tick budget. */
    val avgRoundTripBudgetPct: Double
        get() = (avgRoundTripMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** p99 async round-trip time as a percentage of the 50 ms Paper tick budget. */
    val p99RoundTripBudgetPct: Double
        get() = (p99RoundTripMs / PAPER_TICK_BUDGET_MS) * 100.0

    /** Estimated allocation rate in MB per tick (`totalPositiveDeltas / ticks`). */
    val allocMbPerTick: Double
        get() = if (ticks > 0) (allocatedBytes / BYTES_PER_MB) / ticks else 0.0

    /** Estimated allocation rate in MB per second (`totalPositiveDeltas / totalSeconds`). */
    val allocMbPerSec: Double
        get() = if (totalDurationMs > 0.0) (allocatedBytes / BYTES_PER_MB) / (totalDurationMs / 1000.0) else 0.0

    fun formatLine(): String {
        val heapMb = heapDeltaBytes / BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        return "[$label] main avg=${"%.3f".format(avgMainMs)} ms (${"%.1f".format(avgMainBudgetPct)}% of 50 ms) | " +
            "main p99=${"%.3f".format(p99MainMs)} ms (${"%.1f".format(p99MainBudgetPct)}% of 50 ms) | " +
            "rt avg=${"%.3f".format(avgRoundTripMs)} ms (${"%.1f".format(avgRoundTripBudgetPct)}%) | " +
            "rt p99=${"%.3f".format(p99RoundTripMs)} ms (${"%.1f".format(p99RoundTripBudgetPct)}%) | " +
            "heap=${sign}${"%.2f".format(heapMb)} MB | " +
            "alloc=${"%.3f".format(allocMbPerTick)} MB/tick (${"%.2f".format(allocMbPerSec)} MB/s) | " +
            "hits=$hits | misses=$misses"
    }

    /** Formats a Spark-style multi-line section for this benchmark backend. */
    fun toCardLines(highlightColor: String, includeSeparateRoundTrip: Boolean): List<Component> {
        val heapMb = heapDeltaBytes / BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val mainAvgColor = budgetColor(avgMainBudgetPct)
        val mainP99Color = budgetColor(p99MainBudgetPct)
        val rtAvgColor = budgetColor(avgRoundTripBudgetPct)
        val rtP99Color = budgetColor(p99RoundTripBudgetPct)
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE

        val lines = ArrayList<Component>(4)
        lines.add(ChromolyPalette.render("  <$highlightColor><b>$label</b></$highlightColor>"))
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

    /** Formats a styled Adventure/MiniMessage summary line (kept for compact rendering/tests). */
    fun toComponent(highlightColor: String): Component {
        val heapMb = heapDeltaBytes / BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val mainAvgColor = budgetColor(avgMainBudgetPct)
        val mainP99Color = budgetColor(p99MainBudgetPct)
        val rtAvgColor = budgetColor(avgRoundTripBudgetPct)
        val rtP99Color = budgetColor(p99RoundTripBudgetPct)
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        return ChromolyPalette.render(
            "<$highlightColor><b>$label</b></$highlightColor> " +
                "<$s>main</$s> <$w>${"%.3f".format(avgMainMs)}/${"%.3f".format(p99MainMs)} ms</$w> " +
                "<$mainAvgColor>(${"%.1f".format(avgMainBudgetPct)}%</$mainAvgColor><$s>/</$s><$mainP99Color>${"%.1f".format(p99MainBudgetPct)}%)</$mainP99Color> " +
                "<$d>·</$d> <$s>rt</$s> <$w>${"%.3f".format(avgRoundTripMs)}/${"%.3f".format(p99RoundTripMs)} ms</$w> " +
                "<$rtAvgColor>(${"%.1f".format(avgRoundTripBudgetPct)}%</$rtAvgColor><$s>/</$s><$rtP99Color>${"%.1f".format(p99RoundTripBudgetPct)}%)</$rtP99Color> " +
                "<$d>·</$d> <$s>heap</$s> <$w>${sign}${"%.2f".format(heapMb)} MB</$w> " +
                "<$d>·</$d> <$s>alloc</$s> <$w>${"%.3f".format(allocMbPerTick)} MB/t</$w> <$s>(${"%.2f".format(allocMbPerSec)} MB/s)</$s> " +
                "<$d>·</$d> <$s>hits</$s> <$w>$hits</$w>",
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

    private fun computeMeanAndP99Ms(samplesNanos: LongArray): Triple<Double, Double, Double> {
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
        return Triple(avgMs, p99Ms, totalMs)
    }

    /** Computes mean, nearest-rank p99 (ms), budget percentages, and allocation rate from samples. */
    fun computeStats(
        label: String,
        config: BenchmarkConfig,
        mainThreadSamplesNanos: LongArray,
        roundTripSamplesNanos: LongArray = mainThreadSamplesNanos,
        hits: Long,
        misses: Long,
        heapDeltaBytes: Long,
        allocatedBytes: Long = heapDeltaBytes.coerceAtLeast(0L),
    ): BenchmarkStats {
        require(mainThreadSamplesNanos.isNotEmpty()) { "mainThreadSamplesNanos must not be empty" }
        require(roundTripSamplesNanos.isNotEmpty()) { "roundTripSamplesNanos must not be empty" }
        val (avgMainMs, p99MainMs, _) = computeMeanAndP99Ms(mainThreadSamplesNanos)
        val (avgRtMs, p99RtMs, totalRtMs) = computeMeanAndP99Ms(roundTripSamplesNanos)

        return BenchmarkStats(
            label = label,
            ticks = config.ticks,
            raysPerTick = config.raysPerTick,
            hits = hits,
            misses = misses,
            avgMainMs = avgMainMs,
            p99MainMs = p99MainMs,
            avgRoundTripMs = avgRtMs,
            p99RoundTripMs = p99RtMs,
            totalDurationMs = totalRtMs,
            heapDeltaBytes = heapDeltaBytes,
            allocatedBytes = allocatedBytes,
        )
    }

    /** Returns current approximate used JVM heap bytes (`totalMemory - freeMemory`). */
    fun usedHeapBytes(runtime: Runtime = Runtime.getRuntime()): Long =
        runtime.totalMemory() - runtime.freeMemory()

    /** Runs `System.gc()` before each phase to minimize mid-run G1GC skew on heap metrics. */
    fun runPrePhaseGc() {
        System.gc()
        Thread.yield()
    }

    /** Runs the pure Kotlin main-thread 512-AABB slab intersection baseline benchmark. */
    fun runJvmBaseline(
        config: BenchmarkConfig,
        batches: List<List<RayInput>>,
        gcBeforePhase: Boolean = true,
    ): BenchmarkStats {
        if (gcBeforePhase) {
            runPrePhaseGc()
        }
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
            mainThreadSamplesNanos = samples,
            roundTripSamplesNanos = samples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }

    /**
     * Runs the Chromoly Rust (FFM + Rayon) 512-AABB slab intersection benchmark, measuring
     * Main-Thread Time (`submitBatch` + non-empty `drainCompletions`) separately from full
     * Async Round-Trip Time.
     */
    fun runRustBenchmark(
        config: BenchmarkConfig,
        batches: List<List<RayInput>>,
        service: RaycastService,
        timeoutPerTickMs: Long = 5_000L,
        gcBeforePhase: Boolean = true,
    ): BenchmarkStats {
        if (gcBeforePhase) {
            runPrePhaseGc()
        }
        val maxPerBatch = service.maxRaysPerBatch().coerceAtLeast(1)
        val mainSamples = LongArray(batches.size)
        val roundTripSamples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L
        var allocatedBytes = 0L

        val heapStart = usedHeapBytes()
        for (tick in batches.indices) {
            val batch = batches[tick]
            val tickHeapBefore = usedHeapBytes()

            val tickStart = System.nanoTime()
            val futures = if (batch.size <= maxPerBatch) {
                listOf(service.submitBatch(batch, flags = ProtocolConstants.FLAG_SCENE_MULTI_AABB))
            } else {
                batch.chunked(maxPerBatch).map {
                    service.submitBatch(it, flags = ProtocolConstants.FLAG_SCENE_MULTI_AABB)
                }
            }
            val submitNanos = System.nanoTime() - tickStart

            val deadline = System.currentTimeMillis() + timeoutPerTickMs
            var drainWorkNanos = 0L
            var allDone = false
            while (!allDone) {
                val drainStart = System.nanoTime()
                val drained = service.drainCompletions()
                if (drained > 0) {
                    drainWorkNanos += System.nanoTime() - drainStart
                }
                allDone = futures.all { it.isDone }
                if (!allDone) {
                    if (System.currentTimeMillis() >= deadline) {
                        error("Timed out waiting for Rust benchmark completion on tick $tick")
                    }
                    Thread.onSpinWait()
                }
            }
            val roundTripNanos = System.nanoTime() - tickStart
            val mainThreadNanos = submitNanos + drainWorkNanos

            val tickHeapDelta = usedHeapBytes() - tickHeapBefore
            if (tickHeapDelta > 0L) {
                allocatedBytes += tickHeapDelta
            }
            mainSamples[tick] = mainThreadNanos
            roundTripSamples[tick] = roundTripNanos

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
            mainThreadSamplesNanos = mainSamples,
            roundTripSamplesNanos = roundTripSamples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
            allocatedBytes = allocatedBytes,
        )
    }
}
