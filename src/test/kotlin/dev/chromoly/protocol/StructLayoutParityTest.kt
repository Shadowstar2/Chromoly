package dev.chromoly.core.protocol

import dev.chromoly.core.compute.BlockFace
import dev.chromoly.core.compute.ChromolyRuntime
import dev.chromoly.core.compute.RayHit
import dev.chromoly.core.compute.RayInput
import dev.chromoly.core.compute.RaycastService
import dev.chromoly.core.ffi.ChromolyNative
import dev.chromoly.core.ffi.NativeLibraryLoader
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StructLayoutParityTest {
    @Test
    fun `kotlin struct sizes and field offsets match rust repr(C) contract`() {
        // FrameHeader: 32 bytes, align 8
        assertEquals(32L, ProtocolLayouts.FRAME_HEADER.byteSize())
        assertEquals(8L, ProtocolLayouts.FRAME_HEADER.byteAlignment())
        assertEquals(0L, ProtocolLayouts.HEADER_MAGIC_OFFSET)
        assertEquals(4L, ProtocolLayouts.HEADER_VERSION_OFFSET)
        assertEquals(6L, ProtocolLayouts.HEADER_MSG_TYPE_OFFSET)
        assertEquals(8L, ProtocolLayouts.HEADER_FLAGS_OFFSET)
        assertEquals(12L, ProtocolLayouts.HEADER_PAYLOAD_LEN_OFFSET)
        assertEquals(16L, ProtocolLayouts.HEADER_CORRELATION_ID_OFFSET)
        assertEquals(24L, ProtocolLayouts.HEADER_EPOCH_GEN_OFFSET)

        // RingSlot: 64 bytes, align 8
        assertEquals(64L, ProtocolLayouts.RING_SLOT.byteSize())
        assertEquals(8L, ProtocolLayouts.RING_SLOT.byteAlignment())
        assertEquals(32L, ProtocolLayouts.SLOT_SLAB_OFFSET)
        assertEquals(40L, ProtocolLayouts.SLOT_ITEM_COUNT_OFFSET)
        assertEquals(44L, ProtocolLayouts.SLOT_STATUS_OFFSET)
        assertEquals(48L, ProtocolLayouts.SLOT_OUT_SLAB_OFFSET)
        assertEquals(56L, ProtocolLayouts.SLOT_OUT_CAPACITY_OFFSET)
        assertEquals(60L, ProtocolLayouts.SLOT_RESERVED_OFFSET)

        // RayInput: 48 bytes, align 8
        assertEquals(48L, ProtocolLayouts.RAY_INPUT.byteSize())
        assertEquals(8L, ProtocolLayouts.RAY_INPUT.byteAlignment())
        assertEquals(0L, ProtocolLayouts.RAY_IN_ORIGIN_X)
        assertEquals(8L, ProtocolLayouts.RAY_IN_ORIGIN_Y)
        assertEquals(16L, ProtocolLayouts.RAY_IN_ORIGIN_Z)
        assertEquals(24L, ProtocolLayouts.RAY_IN_DIR_X)
        assertEquals(28L, ProtocolLayouts.RAY_IN_DIR_Y)
        assertEquals(32L, ProtocolLayouts.RAY_IN_DIR_Z)
        assertEquals(36L, ProtocolLayouts.RAY_IN_MAX_DISTANCE)
        assertEquals(40L, ProtocolLayouts.RAY_IN_RAY_ID)
        assertEquals(44L, ProtocolLayouts.RAY_IN_MASK)

        // RayHit: 48 bytes, align 8
        assertEquals(48L, ProtocolLayouts.RAY_HIT.byteSize())
        assertEquals(8L, ProtocolLayouts.RAY_HIT.byteAlignment())
        assertEquals(0L, ProtocolLayouts.RAY_HIT_X)
        assertEquals(8L, ProtocolLayouts.RAY_HIT_Y)
        assertEquals(16L, ProtocolLayouts.RAY_HIT_Z)
        assertEquals(24L, ProtocolLayouts.RAY_HIT_DISTANCE)
        assertEquals(28L, ProtocolLayouts.RAY_HIT_RAY_ID)
        assertEquals(32L, ProtocolLayouts.RAY_HIT_BLOCK_X)
        assertEquals(36L, ProtocolLayouts.RAY_HIT_BLOCK_Y)
        assertEquals(40L, ProtocolLayouts.RAY_HIT_BLOCK_Z)
        assertEquals(44L, ProtocolLayouts.RAY_HIT_FACE)
        assertEquals(46L, ProtocolLayouts.RAY_HIT_FLAG)
        assertEquals(47L, ProtocolLayouts.RAY_HIT_RESERVED)
    }

    @Test
    fun `ring slot and raycast structs round-trip through off-heap memory segment`() {
        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(256L, 64L)

            val slot = RingSlot(
                header = FrameHeader(
                    magic = ProtocolConstants.MAGIC,
                    version = ProtocolConstants.PROTOCOL_VERSION,
                    msgType = ProtocolConstants.MSG_BATCH_RAYCAST,
                    flags = 0x05,
                    payloadLen = 96,
                    correlationId = 123456789L,
                    epochGen = 9L,
                ),
                slabOffset = 512L,
                itemCount = 2,
                status = ProtocolConstants.STATUS_OK,
                outSlabOffset = 1024L,
                outCapacity = 96,
                reserved = 0,
            )
            ProtocolLayouts.writeRingSlot(seg, 0L, slot)
            assertEquals(slot, ProtocolLayouts.readRingSlot(seg, 0L))

            val input = RayInput(1.25, 10.5, -3.75, 0f, -1f, 0f, 32f, rayId = 42, mask = 0xFF)
            input.writeTo(seg, 64L)
            assertEquals(1.25, seg.get(ProtocolLayouts.LE_DOUBLE, 64L + ProtocolLayouts.RAY_IN_ORIGIN_X))
            assertEquals(-1f, seg.get(ProtocolLayouts.LE_FLOAT, 64L + ProtocolLayouts.RAY_IN_DIR_Y))
            assertEquals(42, seg.get(ProtocolLayouts.LE_INT, 64L + ProtocolLayouts.RAY_IN_RAY_ID))
            assertEquals(0xFF, seg.get(ProtocolLayouts.LE_INT, 64L + ProtocolLayouts.RAY_IN_MASK))

            seg.set(ProtocolLayouts.LE_DOUBLE, 128L + ProtocolLayouts.RAY_HIT_X, 1.25)
            seg.set(ProtocolLayouts.LE_DOUBLE, 128L + ProtocolLayouts.RAY_HIT_Y, 0.0)
            seg.set(ProtocolLayouts.LE_DOUBLE, 128L + ProtocolLayouts.RAY_HIT_Z, -3.75)
            seg.set(ProtocolLayouts.LE_FLOAT, 128L + ProtocolLayouts.RAY_HIT_DISTANCE, 10.5f)
            seg.set(ProtocolLayouts.LE_INT, 128L + ProtocolLayouts.RAY_HIT_RAY_ID, 42)
            seg.set(ProtocolLayouts.LE_INT, 128L + ProtocolLayouts.RAY_HIT_BLOCK_X, 1)
            seg.set(ProtocolLayouts.LE_INT, 128L + ProtocolLayouts.RAY_HIT_BLOCK_Y, -1)
            seg.set(ProtocolLayouts.LE_INT, 128L + ProtocolLayouts.RAY_HIT_BLOCK_Z, -4)
            seg.set(ProtocolLayouts.LE_SHORT, 128L + ProtocolLayouts.RAY_HIT_FACE, BlockFace.UP.code)
            seg.set(ProtocolLayouts.LE_BYTE, 128L + ProtocolLayouts.RAY_HIT_FLAG, 1.toByte())

            val hit = RayHit.readFrom(seg, 128L)
            assertTrue(hit.hit)
            assertEquals(42, hit.rayId)
            assertEquals(BlockFace.UP, hit.face)
            assertEquals(-4, hit.blockZ)
        }
    }

    @Test
    fun `live rust cdylib parity and end-to-end raycast round-trip`() {
        val resolved = NativeLibraryLoader.resolveAndExtract(version = "1.0.0")
        assumeTrue(
            resolved != null,
            "Skipping live FFM test because native library (${NativeLibraryLoader.embeddedResourcePath()}) is not bundled or built yet.",
        )

        val native = ChromolyNative.load(resolved!!.path)
        assertEquals(ProtocolConstants.PROTOCOL_VERSION.toInt(), native.abiVersion())
        native.verifyStructSizes()

        val runtime = ChromolyRuntime(native)
        runtime.start()
        val service = RaycastService(runtime)

        try {
            val future = service.submitBatch(
                listOf(
                    RayInput(2.5, 8.0, -3.5, 0f, -1f, 0f, 20f, rayId = 1),
                    RayInput(0.0, 5.0, 0.0, 0f, 1f, 0f, 20f, rayId = 2),
                ),
            )

            val deadline = System.currentTimeMillis() + 2_000L
            while (!future.isDone && System.currentTimeMillis() < deadline) {
                runtime.drainCompletions()
                Thread.yield()
            }
            assertTrue(future.isDone, "Timed out waiting for Rust Rayon raycast completion")

            val hits = future.get()
            assertEquals(2, hits.size)
            assertTrue(hits[0].hit)
            assertEquals(BlockFace.UP, hits[0].face)
            assertTrue(abs(hits[0].distance - 8.0f) < 1e-3f)
            assertEquals(2, hits[0].blockX)
            assertEquals(-1, hits[0].blockY)
            assertEquals(-4, hits[0].blockZ)
            assertEquals(false, hits[1].hit)
        } finally {
            assertTrue(runtime.shutdown(2_000L))
            NativeLibraryLoader.cleanup(resolved)
        }
    }
}
