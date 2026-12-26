package dev.chromoly.core.compute

import dev.chromoly.core.protocol.ProtocolLayouts
import java.lang.foreign.MemorySegment

/**
 * Block face constants matching `FACE_*` in `rust-core/src/lib.rs`.
 */
enum class BlockFace(val code: Short) {
    NONE(0),
    UP(1),
    DOWN(2),
    NORTH(3),
    SOUTH(4),
    EAST(5),
    WEST(6),
    ;

    companion object {
        fun fromCode(code: Short): BlockFace =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

/**
 * Kotlin representation of the 48-byte `#[repr(C)] RayInput` struct.
 */
data class RayInput(
    val originX: Double,
    val originY: Double,
    val originZ: Double,
    val dirX: Float,
    val dirY: Float,
    val dirZ: Float,
    val maxDistance: Float,
    val rayId: Int,
    val mask: Int = 0,
) {
    fun writeTo(segment: MemorySegment, offset: Long) {
        segment.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_IN_ORIGIN_X, originX)
        segment.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_IN_ORIGIN_Y, originY)
        segment.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_IN_ORIGIN_Z, originZ)
        segment.set(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_IN_DIR_X, dirX)
        segment.set(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_IN_DIR_Y, dirY)
        segment.set(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_IN_DIR_Z, dirZ)
        segment.set(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_IN_MAX_DISTANCE, maxDistance)
        segment.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_IN_RAY_ID, rayId)
        segment.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_IN_MASK, mask)
    }
}

/**
 * Kotlin representation of the 48-byte `#[repr(C)] RayHit` struct.
 */
data class RayHit(
    val hitX: Double,
    val hitY: Double,
    val hitZ: Double,
    val distance: Float,
    val rayId: Int,
    val blockX: Int,
    val blockY: Int,
    val blockZ: Int,
    val face: BlockFace,
    val hit: Boolean,
) {
    companion object {
        fun readFrom(segment: MemorySegment, offset: Long): RayHit {
            val hitFlag = segment.get(ProtocolLayouts.LE_BYTE, offset + ProtocolLayouts.RAY_HIT_FLAG)
            val faceCode = segment.get(ProtocolLayouts.LE_SHORT, offset + ProtocolLayouts.RAY_HIT_FACE)
            return RayHit(
                hitX = segment.get(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_X),
                hitY = segment.get(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_Y),
                hitZ = segment.get(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_Z),
                distance = segment.get(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_HIT_DISTANCE),
                rayId = segment.get(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_RAY_ID),
                blockX = segment.get(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_X),
                blockY = segment.get(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_Y),
                blockZ = segment.get(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_Z),
                face = BlockFace.fromCode(faceCode),
                hit = hitFlag.toInt() != 0,
            )
        }
    }
}
