package dev.chromoly.compute

import dev.chromoly.protocol.ProtocolConstants
import java.lang.foreign.MemorySegment
import java.util.concurrent.CompletableFuture

/**
 * Chromoly v1.0.0 MVP batched raycasting service.
 *
 * Writes flat [RayInput] structs (and optional dynamic `EntityAabb` snapshots) into the
 * shared off-heap payload slab, dispatches over the SPSC command ring to Rust/Rayon,
 * and decodes flat [RayHit] structs from the slab when completions are drained on the
 * Paper main tick.
 */
class RaycastService(
    private val runtime: ChromolyRuntime,
) {
    /** Maximum number of [RayInput] structs that fit in a single slab partition. */
    fun maxRaysPerBatch(): Int =
        runtime.slab.maxInputBytesPerBatch / ProtocolConstants.RAY_INPUT_SIZE.toInt()

    /**
     * Maximum number of [RayInput] structs that fit alongside [entityCount] flat 56-byte
     * `EntityAabb` snapshots inside a single slab partition.
     */
    fun maxRaysPerEntityBatch(entityCount: Int): Int {
        val entityBytes = entityCount.toLong() * ProtocolConstants.ENTITY_AABB_SIZE
        val remaining = runtime.slab.maxInputBytesPerBatch.toLong() - entityBytes
        if (remaining <= 0L) return 0
        val byInput = remaining / ProtocolConstants.RAY_INPUT_SIZE
        val byOutput = runtime.slab.maxOutputBytesPerBatch.toLong() / ProtocolConstants.RAY_HIT_SIZE
        return byInput.coerceAtMost(byOutput).toInt()
    }

    /**
     * Submits a batch of [rays] for parallel Rayon execution against a dynamic snapshot
     * of [entityCount] flat `EntityAabb` structs written by [entityWriter].
     *
     * Must be invoked from the Paper main tick thread.
     */
    fun submitEntityBatch(
        rays: List<RayInput>,
        entityCount: Int,
        entityWriter: (MemorySegment, Long) -> Unit,
    ): CompletableFuture<List<RayHit>> {
        if (rays.isEmpty()) {
            return CompletableFuture.completedFuture(emptyList())
        }
        require(entityCount >= 0) { "entityCount must be non-negative (got $entityCount)" }

        val rayCount = rays.size
        val rayInBytesLong = rayCount.toLong() * ProtocolConstants.RAY_INPUT_SIZE
        val entityBytesLong = entityCount.toLong() * ProtocolConstants.ENTITY_AABB_SIZE
        val totalInBytesLong = rayInBytesLong + entityBytesLong
        val outputBytesLong = rayCount.toLong() * ProtocolConstants.RAY_HIT_SIZE
        require(totalInBytesLong <= Int.MAX_VALUE && outputBytesLong <= Int.MAX_VALUE) {
            "Entity raycast batch too large: rays=$rayCount, entities=$entityCount"
        }

        return runtime.submitBatch(
            msgType = ProtocolConstants.MSG_BATCH_RAYCAST_ENTITIES,
            flags = 0,
            itemCount = rayCount,
            inputBytes = totalInBytesLong.toInt(),
            outputBytes = outputBytesLong.toInt(),
            reserved = entityCount,
            writer = { slab, offset ->
                var cursor = offset
                for (i in 0 until rayCount) {
                    rays[i].writeTo(slab, cursor)
                    cursor += ProtocolConstants.RAY_INPUT_SIZE
                }
                entityWriter(slab, cursor)
            },
            decoder = { slab, offset, resultCount ->
                val hits = ArrayList<RayHit>(resultCount)
                var cursor = offset
                for (i in 0 until resultCount) {
                    hits.add(RayHit.readFrom(slab, cursor))
                    cursor += ProtocolConstants.RAY_HIT_SIZE
                }
                hits
            },
        )
    }

    /**
     * Submits a batch of [rays] for parallel Rayon execution in `rust-core`.
     *
     * Pass [flags] = [ProtocolConstants.FLAG_SCENE_MULTI_AABB] to raycast against the
     * deterministic 512-entity static AABB scene (closest `targetId`, `tHit`, and face normal).
     *
     * Must be invoked from the Paper main tick thread.
     */
    fun submitBatch(
        rays: List<RayInput>,
        flags: Int = 0,
    ): CompletableFuture<List<RayHit>> {
        if (rays.isEmpty()) {
            return CompletableFuture.completedFuture(emptyList())
        }

        val count = rays.size
        val inputBytesLong = count.toLong() * ProtocolConstants.RAY_INPUT_SIZE
        val outputBytesLong = count.toLong() * ProtocolConstants.RAY_HIT_SIZE
        require(inputBytesLong <= Int.MAX_VALUE && outputBytesLong <= Int.MAX_VALUE) {
            "Raycast batch too large: $count rays"
        }

        return runtime.submitBatch(
            msgType = ProtocolConstants.MSG_BATCH_RAYCAST,
            flags = flags,
            itemCount = count,
            inputBytes = inputBytesLong.toInt(),
            outputBytes = outputBytesLong.toInt(),
            writer = { slab, offset ->
                var cursor = offset
                for (i in 0 until count) {
                    rays[i].writeTo(slab, cursor)
                    cursor += ProtocolConstants.RAY_INPUT_SIZE
                }
            },
            decoder = { slab, offset, resultCount ->
                val hits = ArrayList<RayHit>(resultCount)
                var cursor = offset
                for (i in 0 until resultCount) {
                    hits.add(RayHit.readFrom(slab, cursor))
                    cursor += ProtocolConstants.RAY_HIT_SIZE
                }
                hits
            },
        )
    }

    /** Convenience helper draining completions on the current tick. */
    fun drainCompletions(): Int = runtime.drainCompletions()
}
