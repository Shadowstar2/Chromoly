package dev.chromoly.core.protocol

import java.lang.foreign.MemorySegment

/**
 * Lock-free Single-Producer Single-Consumer (SPSC) ring buffer backed by an off-heap
 * [MemorySegment] with 64-byte cache-line-padded `head` (offset 64) and `tail` (offset 128).
 *
 * Uses [ProtocolLayouts.LONG_VAR_HANDLE] with acquire/release ordering matching Rust's
 * `AtomicU64` loads and stores.
 */
class SpscRing private constructor(
    val segment: MemorySegment,
    val capacity: Int,
) {
    private val capacityLong: Long = capacity.toLong()
    private val mask: Long = (capacity - 1).toLong()
    private val headHandle = ProtocolLayouts.LONG_VAR_HANDLE
    private val tailHandle = ProtocolLayouts.LONG_VAR_HANDLE

    /**
     * Attempts to enqueue [slot] (producer side only).
     * Returns `false` if the ring is full.
     */
    fun tryPush(slot: RingSlot): Boolean {
        val head = headHandle.get(segment, ProtocolConstants.RING_HEAD_OFFSET) as Long
        val tail = tailHandle.getAcquire(segment, ProtocolConstants.RING_TAIL_OFFSET) as Long
        if (head - tail >= capacityLong) {
            return false
        }
        val slotOffset = slotByteOffset(head)
        ProtocolLayouts.writeRingSlot(segment, slotOffset, slot)
        headHandle.setRelease(segment, ProtocolConstants.RING_HEAD_OFFSET, head + 1L)
        return true
    }

    /**
     * Attempts to dequeue the next [RingSlot] (consumer side only).
     * Returns `null` if the ring is empty.
     */
    fun tryPop(): RingSlot? {
        val tail = tailHandle.get(segment, ProtocolConstants.RING_TAIL_OFFSET) as Long
        val head = headHandle.getAcquire(segment, ProtocolConstants.RING_HEAD_OFFSET) as Long
        if (tail == head) {
            return null
        }
        val slotOffset = slotByteOffset(tail)
        val slot = ProtocolLayouts.readRingSlot(segment, slotOffset)
        tailHandle.setRelease(segment, ProtocolConstants.RING_TAIL_OFFSET, tail + 1L)
        return slot
    }

    /** Returns the current approximate number of queued slots. */
    fun size(): Long {
        val head = headHandle.getAcquire(segment, ProtocolConstants.RING_HEAD_OFFSET) as Long
        val tail = tailHandle.getAcquire(segment, ProtocolConstants.RING_TAIL_OFFSET) as Long
        return (head - tail).coerceIn(0L, capacityLong)
    }

    /** Returns the current approximate fill ratio in `[0.0, 1.0]`. */
    fun utilization(): Double =
        (size().toDouble() / capacityLong.toDouble()).coerceIn(0.0, 1.0)

    /** Exposes head index for diagnostics and wrap-around testing. */
    internal fun getHead(): Long =
        headHandle.getAcquire(segment, ProtocolConstants.RING_HEAD_OFFSET) as Long

    /** Exposes tail index for diagnostics and wrap-around testing. */
    internal fun getTail(): Long =
        tailHandle.getAcquire(segment, ProtocolConstants.RING_TAIL_OFFSET) as Long

    /** Seeds head/tail counters (testing wrap-around boundaries only). */
    internal fun setIndicesForTest(head: Long, tail: Long) {
        headHandle.setRelease(segment, ProtocolConstants.RING_HEAD_OFFSET, head)
        tailHandle.setRelease(segment, ProtocolConstants.RING_TAIL_OFFSET, tail)
    }

    private fun slotByteOffset(index: Long): Long {
        val slotIndex = index and mask
        return ProtocolConstants.RING_HEADER_SIZE + slotIndex * ProtocolConstants.SLOT_SIZE
    }

    companion object {
        /** Computes the exact byte size required for a ring of [capacity] slots. */
        fun byteSizeFor(capacity: Int): Long {
            require(capacity > 0 && (capacity and (capacity - 1)) == 0) {
                "Ring capacity must be a positive power of two, got $capacity"
            }
            return ProtocolConstants.RING_HEADER_SIZE + capacity.toLong() * ProtocolConstants.SLOT_SIZE
        }

        /**
         * Initializes the 256-byte ring header inside [segment] (must be 64-byte aligned and
         * large enough for [capacity] slots) and returns an [SpscRing] view.
         */
        fun initialize(segment: MemorySegment, capacity: Int): SpscRing {
            val required = byteSizeFor(capacity)
            require(segment.byteSize() >= required) {
                "Segment size ${segment.byteSize()} is smaller than required $required bytes"
            }
            require(segment.address() % ProtocolConstants.CACHE_LINE_SIZE == 0L) {
                "Ring segment base address must be 64-byte aligned"
            }

            segment.fill(0)
            segment.set(ProtocolLayouts.LE_INT, ProtocolConstants.RING_META_MAGIC_OFFSET, ProtocolConstants.MAGIC)
            segment.set(
                ProtocolLayouts.LE_SHORT,
                ProtocolConstants.RING_META_VERSION_OFFSET,
                ProtocolConstants.PROTOCOL_VERSION,
            )
            segment.set(
                ProtocolLayouts.LE_SHORT,
                ProtocolConstants.RING_META_SLOT_SIZE_OFFSET,
                ProtocolConstants.SLOT_SIZE.toShort(),
            )
            segment.set(ProtocolLayouts.LE_INT, ProtocolConstants.RING_META_CAPACITY_OFFSET, capacity)
            segment.set(ProtocolLayouts.LE_INT, ProtocolConstants.RING_META_MASK_OFFSET, capacity - 1)

            return SpscRing(segment, capacity)
        }
    }
}
