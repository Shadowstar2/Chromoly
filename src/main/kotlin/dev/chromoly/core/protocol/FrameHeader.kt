package dev.chromoly.core.protocol

/**
 * Kotlin representation of the 32-byte `#[repr(C)] FrameHeader` wire struct.
 */
data class FrameHeader(
    val magic: Int = ProtocolConstants.MAGIC,
    val version: Short = ProtocolConstants.PROTOCOL_VERSION,
    val msgType: Short,
    val flags: Int = 0,
    val payloadLen: Int = 0,
    val correlationId: Long,
    val epochGen: Long,
) {
    fun isValid(): Boolean =
        magic == ProtocolConstants.MAGIC && version == ProtocolConstants.PROTOCOL_VERSION
}

/**
 * Kotlin representation of the 64-byte `#[repr(C)] RingSlot` wire struct.
 */
data class RingSlot(
    val header: FrameHeader,
    val slabOffset: Long = 0L,
    val itemCount: Int = 0,
    val status: Int = ProtocolConstants.STATUS_OK,
    val outSlabOffset: Long = 0L,
    val outCapacity: Int = 0,
    val reserved: Int = 0,
)
