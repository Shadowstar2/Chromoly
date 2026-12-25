package dev.chromoly.compute

import dev.chromoly.protocol.ProtocolConstants
import java.util.concurrent.CompletableFuture

/**
 * Chromoly v1.0.0 MVP batched raycasting service.
 *
 * Writes flat [RayInput] structs into the shared off-heap payload slab, dispatches
 * `MSG_BATCH_RAYCAST` over the SPSC command ring to Rust/Rayon, and decodes flat
 * [RayHit] structs from the slab when completions are drained on the Paper main tick.
 */
class RaycastService(
    private val runtime: ChromolyRuntime,
) {
    /** Maximum number of [RayInput] structs that fit in a single slab partition. */
    fun maxRaysPerBatch(): Int =
        runtime.slab.maxInputBytesPerBatch / ProtocolConstants.RAY_INPUT_SIZE.toInt()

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
