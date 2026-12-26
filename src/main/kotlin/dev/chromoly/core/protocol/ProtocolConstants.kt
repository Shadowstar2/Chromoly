package dev.chromoly.core.protocol

/**
 * Shared binary protocol constants mirrored in `rust-core/src/lib.rs`.
 */
object ProtocolConstants {
    /** ASCII `"CMLY"` magic identifier. */
    const val MAGIC: Int = 0x434D4C59

    /** Wire protocol version 1. */
    const val PROTOCOL_VERSION: Short = 1

    // Message types
    const val MSG_BATCH_RAYCAST: Short = 1
    const val MSG_BATCH_RAYCAST_ENTITIES: Short = 2
    const val MSG_RESULT: Short = 100
    const val MSG_SHUTDOWN_ACK: Short = 254
    const val MSG_SHUTDOWN: Short = 255

    // FrameHeader.flags bits
    const val FLAG_SCENE_MULTI_AABB: Int = 1
    const val AABB_SCENE_COUNT: Int = 512

    // Status codes returned in completion RingSlot.status
    const val STATUS_OK: Int = 0
    const val STATUS_INVALID_HEADER: Int = 1
    const val STATUS_UNKNOWN_MSG_TYPE: Int = 2
    const val STATUS_SLAB_OUT_OF_BOUNDS: Int = 3
    const val STATUS_BAD_ALIGNMENT: Int = 4
    const val STATUS_OUTPUT_TOO_SMALL: Int = 5
    const val STATUS_RESIDENT_LIMIT_EXCEEDED: Int = 6

    // Alignment and ring header offsets (64-byte cache-line isolation)
    const val CACHE_LINE_SIZE: Long = 64L
    const val RING_HEADER_SIZE: Long = 256L
    const val RING_HEAD_OFFSET: Long = 64L
    const val RING_TAIL_OFFSET: Long = 128L

    // Struct byte sizes (must match Rust `size_of::<T>()`)
    const val HEADER_SIZE: Long = 32L
    const val SLOT_SIZE: Long = 64L
    const val RAY_INPUT_SIZE: Long = 48L
    const val RAY_HIT_SIZE: Long = 48L
    const val ENTITY_AABB_SIZE: Long = 56L

    // RingHeader metadata field offsets
    const val RING_META_MAGIC_OFFSET: Long = 0L
    const val RING_META_VERSION_OFFSET: Long = 4L
    const val RING_META_SLOT_SIZE_OFFSET: Long = 6L
    const val RING_META_CAPACITY_OFFSET: Long = 8L
    const val RING_META_MASK_OFFSET: Long = 12L

    // Default ring and slab sizes:
    // - 4 MiB per SPSC ring direction = 65,536 x 64-byte slots (8 MiB total fixed rings)
    // - 16 MiB payload slab (32 partitions x 512 KiB -> up to 5,461 rays per single batch)
    // - 128 MiB hard cap for dynamically grown resident Rust state
    const val DEFAULT_RING_SIZE_MB: Int = 4
    const val DEFAULT_RING_CAPACITY: Int = 65_536
    const val DEFAULT_SLAB_BYTES: Long = 16L * 1024L * 1024L // 16 MiB
    const val DEFAULT_MAX_IN_FLIGHT: Int = 32
    const val DEFAULT_MAX_RESIDENT_MEMORY_MB: Int = 128
    const val DEFAULT_MAX_RESIDENT_BYTES: Long = 128L * 1024L * 1024L // 128 MiB
    const val DEFAULT_SHUTDOWN_TIMEOUT_MS: Long = 2_000L

    // Async backpressure warning thresholds
    const val RING_HIGH_UTILIZATION_THRESHOLD: Double = 0.80
    const val HIGH_UTILIZATION_WARN_INTERVAL_NANOS: Long = 5_000_000_000L // 5s throttle
}
