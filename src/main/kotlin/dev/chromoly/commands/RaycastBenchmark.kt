package dev.chromoly.commands

import dev.chromoly.compute.BlockFace
import dev.chromoly.compute.RayHit
import dev.chromoly.compute.RayInput
import dev.chromoly.compute.RaycastService
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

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
 * Aggregate timing and heap delta statistics for a single benchmark backend.
 */
data class BenchmarkStats(
    val label: String,
    val ticks: Int,
    val raysPerTick: Int,
    val hits: Long,
    val misses: Long,
    val avgTickMs: Double,
    val p99TickMs: Double,
    val heapDeltaBytes: Long,
) {
    val totalRays: Long
        get() = ticks.toLong() * raysPerTick.toLong()

    fun formatLine(): String {
        val heapMb = heapDeltaBytes / (1024.0 * 1024.0)
        val sign = if (heapMb >= 0.0) "+" else ""
        return "[$label] avg=${"%.3f".format(avgTickMs)} ms | p99=${"%.3f".format(p99TickMs)} ms | " +
            "heap=${sign}${"%.2f".format(heapMb)} MiB | hits=$hits | misses=$misses"
    }
}

/**
 * Pure-Kotlin baseline ray-vs-floor (`y < 0`) intersection matching Rust's `raycast_single`
 * so the JVM baseline and Chromoly Rust backends execute identical math.
 */
object JvmFloorRaycaster {
    private const val DOUBLE_EPSILON: Double = 2.220446049250313E-16

    fun raycastSingle(input: RayInput): RayHit {
        val miss = RayHit(
            hitX = 0.0,
            hitY = 0.0,
            hitZ = 0.0,
            distance = 0f,
            rayId = input.rayId,
            blockX = 0,
            blockY = 0,
            blockZ = 0,
            face = BlockFace.NONE,
            hit = false,
        )

        if (!input.maxDistance.isFinite() || input.maxDistance <= 0f) {
            return miss
        }

        val dx = input.dirX.toDouble()
        val dy = input.dirY.toDouble()
        val dz = input.dirZ.toDouble()
        val lenSq = dx * dx + dy * dy + dz * dz
        if (!lenSq.isFinite() || lenSq <= DOUBLE_EPSILON) {
            return miss
        }

        val invLen = 1.0 / sqrt(lenSq)
        val ndx = dx * invLen
        val ndy = dy * invLen
        val ndz = dz * invLen

        if (!input.originX.isFinite() || !input.originY.isFinite() || !input.originZ.isFinite()) {
            return miss
        }

        if (input.originY < 0.0) {
            return RayHit(
                hitX = input.originX,
                hitY = input.originY,
                hitZ = input.originZ,
                distance = 0f,
                rayId = input.rayId,
                blockX = floor(input.originX).toInt(),
                blockY = floor(input.originY).toInt(),
                blockZ = floor(input.originZ).toInt(),
                face = BlockFace.UP,
                hit = true,
            )
        }

        if (ndy >= 0.0) {
            return miss
        }

        val t = -input.originY / ndy
        if (!t.isFinite() || t < 0.0 || t > input.maxDistance.toDouble()) {
            return miss
        }

        val hx = input.originX + ndx * t
        val hy = 0.0
        val hz = input.originZ + ndz * t

        return RayHit(
            hitX = hx,
            hitY = hy,
            hitZ = hz,
            distance = t.toFloat(),
            rayId = input.rayId,
            blockX = floor(hx).toInt(),
            blockY = -1,
            blockZ = floor(hz).toInt(),
            face = BlockFace.UP,
            hit = true,
        )
    }

    fun raycastBatch(inputs: List<RayInput>): List<RayHit> {
        val out = ArrayList<RayHit>(inputs.size)
        for (i in inputs.indices) {
            out.add(raycastSingle(inputs[i]))
        }
        return out
    }
}

/**
 * Generates deterministic ray batches and computes average / p99 tick statistics for
 * back-to-back JVM Baseline vs. Chromoly Rust (FFM + Rayon) benchmarks.
 */
object RaycastBenchmarkRunner {
    /** Builds one deterministic ray batch with half pointing downward (hits) and half upward (misses). */
    fun buildRayBatch(raysPerTick: Int, tickIndex: Int = 0): List<RayInput> {
        val batch = ArrayList<RayInput>(raysPerTick)
        val zOffset = (tickIndex % 32) * 0.25
        for (i in 0 until raysPerTick) {
            val down = (i and 1) == 0
            val tiltX = ((i % 7) - 3) * 0.05f
            batch.add(
                RayInput(
                    originX = (i % 64) + 0.5,
                    originY = 16.0 + (tickIndex % 8) * 0.5,
                    originZ = ((i / 64) % 64) + 0.5 + zOffset,
                    dirX = tiltX,
                    dirY = if (down) -1f else 1f,
                    dirZ = 0f,
                    maxDistance = 64f,
                    rayId = i,
                ),
            )
        }
        return batch
    }

    /** Computes mean and nearest-rank p99 duration (in milliseconds) from nanosecond samples. */
    fun computeStats(
        label: String,
        config: BenchmarkConfig,
        samplesNanos: LongArray,
        hits: Long,
        misses: Long,
        heapDeltaBytes: Long,
    ): BenchmarkStats {
        require(samplesNanos.isNotEmpty()) { "samplesNanos must not be empty" }
        var sum = 0.0
        for (ns in samplesNanos) {
            sum += ns.toDouble()
        }
        val avgMs = (sum / samplesNanos.size) / 1_000_000.0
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
            heapDeltaBytes = heapDeltaBytes,
        )
    }

    /** Returns current approximate used JVM heap bytes (`totalMemory - freeMemory`). */
    fun usedHeapBytes(runtime: Runtime = Runtime.getRuntime()): Long =
        runtime.totalMemory() - runtime.freeMemory()

    /** Runs the pure Kotlin main-thread ray-vs-floor baseline benchmark on [batches]. */
    fun runJvmBaseline(config: BenchmarkConfig, batches: List<List<RayInput>>): BenchmarkStats {
        val samples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L

        val heapBefore = usedHeapBytes()
        for (tick in batches.indices) {
            val start = System.nanoTime()
            val results = JvmFloorRaycaster.raycastBatch(batches[tick])
            val elapsed = System.nanoTime() - start
            samples[tick] = elapsed
            for (r in results) {
                if (r.hit) hits++ else misses++
            }
        }
        val heapDelta = usedHeapBytes() - heapBefore

        return computeStats(
            label = "JVM Baseline",
            config = config,
            samplesNanos = samples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
        )
    }

    /** Runs the Chromoly Rust (FFM + Rayon) round-trip benchmark using the exact same [batches]. */
    fun runRustBenchmark(
        config: BenchmarkConfig,
        batches: List<List<RayInput>>,
        service: RaycastService,
        timeoutPerTickMs: Long = 2_000L,
    ): BenchmarkStats {
        val maxPerBatch = service.maxRaysPerBatch().coerceAtLeast(1)
        val samples = LongArray(batches.size)
        var hits = 0L
        var misses = 0L

        val heapBefore = usedHeapBytes()
        for (tick in batches.indices) {
            val batch = batches[tick]
            val start = System.nanoTime()

            val futures = if (batch.size <= maxPerBatch) {
                listOf(service.submitBatch(batch))
            } else {
                batch.chunked(maxPerBatch).map { service.submitBatch(it) }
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
            samples[tick] = elapsed

            for (f in futures) {
                val results = f.get()
                for (r in results) {
                    if (r.hit) hits++ else misses++
                }
            }
        }
        val heapDelta = usedHeapBytes() - heapBefore

        return computeStats(
            label = "Chromoly Rust (FFM + Rayon)",
            config = config,
            samplesNanos = samples,
            hits = hits,
            misses = misses,
            heapDeltaBytes = heapDelta,
        )
    }
}
