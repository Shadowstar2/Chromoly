package dev.chromoly.core.protocol

import java.lang.foreign.MemorySegment

/**
 * Partitioned pre-allocated off-heap payload slab manager owned exclusively by
 * the Paper main tick thread.
 *
 * Each partition slot provides disjoint, 64-byte-aligned input and output byte ranges
 * so the Rust worker can read inputs and write outputs in parallel with Rayon without
 * overlapping another in-flight request.
 */
class PayloadSlab(
    val segment: MemorySegment,
    val partitionCount: Int = ProtocolConstants.DEFAULT_MAX_IN_FLIGHT,
) {
    data class Allocation(
        val slotId: Int,
        val inOffset: Long,
        val inCapacity: Int,
        val outOffset: Long,
        val outCapacity: Int,
    )

    private val freeList = ArrayDeque<Int>(partitionCount)
    private val halfPartitionSize: Long
    private val partitionSize: Long

    init {
        require(partitionCount > 0) { "partitionCount must be positive" }
        require(segment.address() % ProtocolConstants.CACHE_LINE_SIZE == 0L) {
            "Payload slab must be 64-byte aligned"
        }

        val rawPartition = segment.byteSize() / partitionCount
        val alignedPartition = (rawPartition / 128L) * 128L
        require(alignedPartition >= 128L) {
            "Payload slab (${segment.byteSize()} bytes) is too small for $partitionCount partitions"
        }

        partitionSize = alignedPartition
        halfPartitionSize = alignedPartition / 2L

        for (i in 0 until partitionCount) {
            freeList.addLast(i)
        }
    }

    /** Maximum input bytes that fit in a single batch allocation. */
    val maxInputBytesPerBatch: Int = halfPartitionSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** Maximum output bytes that fit in a single batch allocation. */
    val maxOutputBytesPerBatch: Int = halfPartitionSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** Acquires a disjoint slab partition for [inputBytes] and [outputBytes], or returns `null`. */
    fun acquire(inputBytes: Int, outputBytes: Int): Allocation? {
        require(inputBytes >= 0 && outputBytes >= 0) { "Byte lengths must be non-negative" }
        if (inputBytes > maxInputBytesPerBatch || outputBytes > maxOutputBytesPerBatch) {
            return null
        }
        val slotId = freeList.removeFirstOrNull() ?: return null
        val base = slotId.toLong() * partitionSize
        return Allocation(
            slotId = slotId,
            inOffset = base,
            inCapacity = maxInputBytesPerBatch,
            outOffset = base + halfPartitionSize,
            outCapacity = maxOutputBytesPerBatch,
        )
    }

    /** Releases a previously acquired partition slot back to the free list. */
    fun release(slotId: Int) {
        require(slotId in 0 until partitionCount) { "Invalid slab slotId: $slotId" }
        freeList.addLast(slotId)
    }

    /** Number of currently available partition slots. */
    fun availableSlots(): Int = freeList.size
}
