package dev.chromoly.core.protocol

import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder

/**
 * Exact `#[repr(C)]` FFM [MemoryLayout] definitions, byte offsets, and [VarHandle]s
 * matching `rust-core/src/lib.rs` on little-endian architectures.
 */
object ProtocolLayouts {
    val LE_BYTE: ValueLayout.OfByte = ValueLayout.JAVA_BYTE
    val LE_SHORT: ValueLayout.OfShort = ValueLayout.JAVA_SHORT.withOrder(ByteOrder.LITTLE_ENDIAN)
    val LE_INT: ValueLayout.OfInt = ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN)
    val LE_LONG: ValueLayout.OfLong = ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN)
    val LE_FLOAT: ValueLayout.OfFloat = ValueLayout.JAVA_FLOAT.withOrder(ByteOrder.LITTLE_ENDIAN)
    val LE_DOUBLE: ValueLayout.OfDouble = ValueLayout.JAVA_DOUBLE.withOrder(ByteOrder.LITTLE_ENDIAN)

    /** 32-byte frame header matching Rust `FrameHeader`. */
    val FRAME_HEADER: StructLayout = MemoryLayout.structLayout(
        LE_INT.withName("magic"),
        LE_SHORT.withName("version"),
        LE_SHORT.withName("msg_type"),
        LE_INT.withName("flags"),
        LE_INT.withName("payload_len"),
        LE_LONG.withName("correlation_id"),
        LE_LONG.withName("epoch_gen"),
    ).withName("FrameHeader")

    /** 64-byte ring slot matching Rust `RingSlot`. */
    val RING_SLOT: StructLayout = MemoryLayout.structLayout(
        FRAME_HEADER.withName("header"),
        LE_LONG.withName("slab_offset"),
        LE_INT.withName("item_count"),
        LE_INT.withName("status"),
        LE_LONG.withName("out_slab_offset"),
        LE_INT.withName("out_capacity"),
        LE_INT.withName("reserved"),
    ).withName("RingSlot")

    /** 48-byte flat raycast input matching Rust `RayInput`. */
    val RAY_INPUT: StructLayout = MemoryLayout.structLayout(
        LE_DOUBLE.withName("origin_x"),
        LE_DOUBLE.withName("origin_y"),
        LE_DOUBLE.withName("origin_z"),
        LE_FLOAT.withName("dir_x"),
        LE_FLOAT.withName("dir_y"),
        LE_FLOAT.withName("dir_z"),
        LE_FLOAT.withName("max_distance"),
        LE_INT.withName("ray_id"),
        LE_INT.withName("mask"),
    ).withName("RayInput")

    /** 48-byte flat raycast output matching Rust `RayHit`. */
    val RAY_HIT: StructLayout = MemoryLayout.structLayout(
        LE_DOUBLE.withName("hit_x"),
        LE_DOUBLE.withName("hit_y"),
        LE_DOUBLE.withName("hit_z"),
        LE_FLOAT.withName("distance"),
        LE_INT.withName("ray_id"),
        LE_INT.withName("block_x"),
        LE_INT.withName("block_y"),
        LE_INT.withName("block_z"),
        LE_SHORT.withName("face"),
        LE_BYTE.withName("hit"),
        LE_BYTE.withName("reserved"),
    ).withName("RayHit")

    /** 56-byte flat moving-entity AABB snapshot matching Rust `EntityAabb`. */
    val ENTITY_AABB: StructLayout = MemoryLayout.structLayout(
        LE_DOUBLE.withName("min_x"),
        LE_DOUBLE.withName("min_y"),
        LE_DOUBLE.withName("min_z"),
        LE_DOUBLE.withName("max_x"),
        LE_DOUBLE.withName("max_y"),
        LE_DOUBLE.withName("max_z"),
        LE_INT.withName("target_id"),
        LE_BYTE.withName("active"),
        LE_BYTE.withName("reserved0"),
        LE_BYTE.withName("reserved1"),
        LE_BYTE.withName("reserved2"),
    ).withName("EntityAabb")

    // FrameHeader field offsets
    val HEADER_MAGIC_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("magic"))
    val HEADER_VERSION_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("version"))
    val HEADER_MSG_TYPE_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("msg_type"))
    val HEADER_FLAGS_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("flags"))
    val HEADER_PAYLOAD_LEN_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("payload_len"))
    val HEADER_CORRELATION_ID_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("correlation_id"))
    val HEADER_EPOCH_GEN_OFFSET: Long = FRAME_HEADER.byteOffset(PathElement.groupElement("epoch_gen"))

    // RingSlot field offsets
    val SLOT_SLAB_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("slab_offset"))
    val SLOT_ITEM_COUNT_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("item_count"))
    val SLOT_STATUS_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("status"))
    val SLOT_OUT_SLAB_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("out_slab_offset"))
    val SLOT_OUT_CAPACITY_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("out_capacity"))
    val SLOT_RESERVED_OFFSET: Long = RING_SLOT.byteOffset(PathElement.groupElement("reserved"))

    // RayInput field offsets
    val RAY_IN_ORIGIN_X: Long = RAY_INPUT.byteOffset(PathElement.groupElement("origin_x"))
    val RAY_IN_ORIGIN_Y: Long = RAY_INPUT.byteOffset(PathElement.groupElement("origin_y"))
    val RAY_IN_ORIGIN_Z: Long = RAY_INPUT.byteOffset(PathElement.groupElement("origin_z"))
    val RAY_IN_DIR_X: Long = RAY_INPUT.byteOffset(PathElement.groupElement("dir_x"))
    val RAY_IN_DIR_Y: Long = RAY_INPUT.byteOffset(PathElement.groupElement("dir_y"))
    val RAY_IN_DIR_Z: Long = RAY_INPUT.byteOffset(PathElement.groupElement("dir_z"))
    val RAY_IN_MAX_DISTANCE: Long = RAY_INPUT.byteOffset(PathElement.groupElement("max_distance"))
    val RAY_IN_RAY_ID: Long = RAY_INPUT.byteOffset(PathElement.groupElement("ray_id"))
    val RAY_IN_MASK: Long = RAY_INPUT.byteOffset(PathElement.groupElement("mask"))

    // RayHit field offsets
    val RAY_HIT_X: Long = RAY_HIT.byteOffset(PathElement.groupElement("hit_x"))
    val RAY_HIT_Y: Long = RAY_HIT.byteOffset(PathElement.groupElement("hit_y"))
    val RAY_HIT_Z: Long = RAY_HIT.byteOffset(PathElement.groupElement("hit_z"))
    val RAY_HIT_DISTANCE: Long = RAY_HIT.byteOffset(PathElement.groupElement("distance"))
    val RAY_HIT_RAY_ID: Long = RAY_HIT.byteOffset(PathElement.groupElement("ray_id"))
    val RAY_HIT_BLOCK_X: Long = RAY_HIT.byteOffset(PathElement.groupElement("block_x"))
    val RAY_HIT_BLOCK_Y: Long = RAY_HIT.byteOffset(PathElement.groupElement("block_y"))
    val RAY_HIT_BLOCK_Z: Long = RAY_HIT.byteOffset(PathElement.groupElement("block_z"))
    val RAY_HIT_FACE: Long = RAY_HIT.byteOffset(PathElement.groupElement("face"))
    val RAY_HIT_FLAG: Long = RAY_HIT.byteOffset(PathElement.groupElement("hit"))
    val RAY_HIT_RESERVED: Long = RAY_HIT.byteOffset(PathElement.groupElement("reserved"))

    // EntityAabb field offsets
    val ENTITY_MIN_X: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("min_x"))
    val ENTITY_MIN_Y: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("min_y"))
    val ENTITY_MIN_Z: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("min_z"))
    val ENTITY_MAX_X: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("max_x"))
    val ENTITY_MAX_Y: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("max_y"))
    val ENTITY_MAX_Z: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("max_z"))
    val ENTITY_TARGET_ID: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("target_id"))
    val ENTITY_ACTIVE: Long = ENTITY_AABB.byteOffset(PathElement.groupElement("active"))

    /**
     * VarHandle for atomic little-endian `long` access on a [MemorySegment] at coordinate
     * `(segment: MemorySegment, offset: Long)`.
     *
     * Supports both Java 22+ (`ValueLayout.varHandle()`) and Java 21 preview
     * (`MethodHandles.memorySegmentViewVarHandle(ValueLayout)`).
     */
    val LONG_VAR_HANDLE: VarHandle = createLongVarHandle(LE_LONG)

    private fun createLongVarHandle(layout: ValueLayout.OfLong): VarHandle {
        // Java 22+ finalized FFM API: ValueLayout.varHandle()
        val valueLayoutMethod = runCatching {
            ValueLayout::class.java.getMethod("varHandle")
        }.getOrNull()
        if (valueLayoutMethod != null) {
            return valueLayoutMethod.invoke(layout) as VarHandle
        }

        // Java 21 preview FFM API (JEP 442): MethodHandles.memorySegmentViewVarHandle(ValueLayout)
        val legacyMethod = MethodHandles::class.java.getMethod(
            "memorySegmentViewVarHandle",
            ValueLayout::class.java,
        )
        return legacyMethod.invoke(null, layout) as VarHandle
    }

    init {
        check(FRAME_HEADER.byteSize() == ProtocolConstants.HEADER_SIZE) {
            "FrameHeader byte size mismatch: ${FRAME_HEADER.byteSize()}"
        }
        check(RING_SLOT.byteSize() == ProtocolConstants.SLOT_SIZE) {
            "RingSlot byte size mismatch: ${RING_SLOT.byteSize()}"
        }
        check(RAY_INPUT.byteSize() == ProtocolConstants.RAY_INPUT_SIZE) {
            "RayInput byte size mismatch: ${RAY_INPUT.byteSize()}"
        }
        check(RAY_HIT.byteSize() == ProtocolConstants.RAY_HIT_SIZE) {
            "RayHit byte size mismatch: ${RAY_HIT.byteSize()}"
        }
        check(ENTITY_AABB.byteSize() == ProtocolConstants.ENTITY_AABB_SIZE) {
            "EntityAabb byte size mismatch: ${ENTITY_AABB.byteSize()}"
        }
        check(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            "Chromoly protocol requires a little-endian host."
        }
    }

    /**
     * Verifies Kotlin layout byte sizes against the sizes reported by `chromoly_struct_sizes`.
     */
    fun verifyNativeParity(
        rustHeaderSize: Int,
        rustSlotSize: Int,
        rustRayInputSize: Int,
        rustRayHitSize: Int,
    ) {
        check(rustHeaderSize.toLong() == FRAME_HEADER.byteSize()) {
            "FrameHeader size mismatch: Rust=$rustHeaderSize, Kotlin=${FRAME_HEADER.byteSize()}"
        }
        check(rustSlotSize.toLong() == RING_SLOT.byteSize()) {
            "RingSlot size mismatch: Rust=$rustSlotSize, Kotlin=${RING_SLOT.byteSize()}"
        }
        check(rustRayInputSize.toLong() == RAY_INPUT.byteSize()) {
            "RayInput size mismatch: Rust=$rustRayInputSize, Kotlin=${RAY_INPUT.byteSize()}"
        }
        check(rustRayHitSize.toLong() == RAY_HIT.byteSize()) {
            "RayHit size mismatch: Rust=$rustRayHitSize, Kotlin=${RAY_HIT.byteSize()}"
        }
    }

    fun writeRingSlot(segment: MemorySegment, baseOffset: Long, slot: RingSlot) {
        val h = slot.header
        segment.set(LE_INT, baseOffset + HEADER_MAGIC_OFFSET, h.magic)
        segment.set(LE_SHORT, baseOffset + HEADER_VERSION_OFFSET, h.version)
        segment.set(LE_SHORT, baseOffset + HEADER_MSG_TYPE_OFFSET, h.msgType)
        segment.set(LE_INT, baseOffset + HEADER_FLAGS_OFFSET, h.flags)
        segment.set(LE_INT, baseOffset + HEADER_PAYLOAD_LEN_OFFSET, h.payloadLen)
        segment.set(LE_LONG, baseOffset + HEADER_CORRELATION_ID_OFFSET, h.correlationId)
        segment.set(LE_LONG, baseOffset + HEADER_EPOCH_GEN_OFFSET, h.epochGen)

        segment.set(LE_LONG, baseOffset + SLOT_SLAB_OFFSET, slot.slabOffset)
        segment.set(LE_INT, baseOffset + SLOT_ITEM_COUNT_OFFSET, slot.itemCount)
        segment.set(LE_INT, baseOffset + SLOT_STATUS_OFFSET, slot.status)
        segment.set(LE_LONG, baseOffset + SLOT_OUT_SLAB_OFFSET, slot.outSlabOffset)
        segment.set(LE_INT, baseOffset + SLOT_OUT_CAPACITY_OFFSET, slot.outCapacity)
        segment.set(LE_INT, baseOffset + SLOT_RESERVED_OFFSET, slot.reserved)
    }

    fun readRingSlot(segment: MemorySegment, baseOffset: Long): RingSlot {
        val header = FrameHeader(
            magic = segment.get(LE_INT, baseOffset + HEADER_MAGIC_OFFSET),
            version = segment.get(LE_SHORT, baseOffset + HEADER_VERSION_OFFSET),
            msgType = segment.get(LE_SHORT, baseOffset + HEADER_MSG_TYPE_OFFSET),
            flags = segment.get(LE_INT, baseOffset + HEADER_FLAGS_OFFSET),
            payloadLen = segment.get(LE_INT, baseOffset + HEADER_PAYLOAD_LEN_OFFSET),
            correlationId = segment.get(LE_LONG, baseOffset + HEADER_CORRELATION_ID_OFFSET),
            epochGen = segment.get(LE_LONG, baseOffset + HEADER_EPOCH_GEN_OFFSET),
        )
        return RingSlot(
            header = header,
            slabOffset = segment.get(LE_LONG, baseOffset + SLOT_SLAB_OFFSET),
            itemCount = segment.get(LE_INT, baseOffset + SLOT_ITEM_COUNT_OFFSET),
            status = segment.get(LE_INT, baseOffset + SLOT_STATUS_OFFSET),
            outSlabOffset = segment.get(LE_LONG, baseOffset + SLOT_OUT_SLAB_OFFSET),
            outCapacity = segment.get(LE_INT, baseOffset + SLOT_OUT_CAPACITY_OFFSET),
            reserved = segment.get(LE_INT, baseOffset + SLOT_RESERVED_OFFSET),
        )
    }
}
