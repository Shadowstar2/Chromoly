package dev.chromoly.core.compute

import dev.chromoly.core.ffi.NativeBridge
import dev.chromoly.core.protocol.FrameHeader
import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import dev.chromoly.core.protocol.RingSlot
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpochRejectionAndShutdownTest {
    private class StubNativeBridge(
        private val joinReturnCode: Int = 0,
    ) : NativeBridge {
        var joinCalled = false
        var closed = false

        override fun abiVersion(): Int = ProtocolConstants.PROTOCOL_VERSION.toInt()

        override fun verifyStructSizes() {
            ProtocolLayouts.verifyNativeParity(
                rustHeaderSize = 32,
                rustSlotSize = 64,
                rustRayInputSize = 48,
                rustRayHitSize = 48,
            )
        }

        override fun start(
            cmdRing: MemorySegment,
            cplRing: MemorySegment,
            slab: MemorySegment,
            maxResidentBytes: Long,
        ): MemorySegment = MemorySegment.ofAddress(0x1234L)

        override fun join(handle: MemorySegment, timeoutMs: Long): Int {
            joinCalled = true
            return joinReturnCode
        }

        override fun close() {
            closed = true
        }
    }

    private fun writeFakeHit(slab: MemorySegment, offset: Long, rayId: Int, distance: Float) {
        slab.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_X, 1.5)
        slab.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_Y, 0.0)
        slab.set(ProtocolLayouts.LE_DOUBLE, offset + ProtocolLayouts.RAY_HIT_Z, 2.5)
        slab.set(ProtocolLayouts.LE_FLOAT, offset + ProtocolLayouts.RAY_HIT_DISTANCE, distance)
        slab.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_RAY_ID, rayId)
        slab.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_X, 1)
        slab.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_Y, -1)
        slab.set(ProtocolLayouts.LE_INT, offset + ProtocolLayouts.RAY_HIT_BLOCK_Z, 2)
        slab.set(ProtocolLayouts.LE_SHORT, offset + ProtocolLayouts.RAY_HIT_FACE, BlockFace.UP.code)
        slab.set(ProtocolLayouts.LE_BYTE, offset + ProtocolLayouts.RAY_HIT_FLAG, 1.toByte())
        slab.set(ProtocolLayouts.LE_BYTE, offset + ProtocolLayouts.RAY_HIT_RESERVED, 0.toByte())
    }

    @Test
    fun `stale completion from previous epoch is dropped and slab slot is reclaimed`() {
        val bridge = StubNativeBridge()
        val runtime = ChromolyRuntime(
            bridge = bridge,
            ringCapacity = 8,
            slabBytes = 8_192L,
            maxInFlight = 2,
        )
        runtime.start()
        val service = RaycastService(runtime)

        // Submit batch at epoch 1.
        val ray = RayInput(1.5, 5.0, 2.5, 0f, -1f, 0f, 10f, rayId = 7)
        val staleFuture = service.submitBatch(listOf(ray))
        val cmd1 = runtime.cmdRing.tryPop()!!
        assertEquals(1L, cmd1.header.epochGen)
        assertEquals(1, runtime.slab.availableSlots())

        // Simulate WorldUnloadEvent advancing epoch_gen to 2.
        val newEpoch = runtime.advanceEpoch()
        assertEquals(2L, newEpoch)
        assertTrue(staleFuture.isCancelled)
        // Partition remains held until Rust returns the completion slot.
        assertEquals(1, runtime.slab.availableSlots())

        // Worker returns the late result tagged with epoch 1.
        writeFakeHit(runtime.slab.segment, cmd1.outSlabOffset, rayId = 7, distance = 5.0f)
        val staleResult = RingSlot(
            header = FrameHeader(
                msgType = ProtocolConstants.MSG_RESULT,
                payloadLen = ProtocolConstants.RAY_HIT_SIZE.toInt(),
                correlationId = cmd1.header.correlationId,
                epochGen = cmd1.header.epochGen,
            ),
            slabOffset = cmd1.outSlabOffset,
            itemCount = 1,
            status = ProtocolConstants.STATUS_OK,
        )
        assertTrue(runtime.cplRing.tryPush(staleResult))

        // Drain drops the stale frame and reclaims the slab partition.
        assertEquals(1, runtime.drainCompletions())
        assertEquals(1L, runtime.droppedStaleFrames())
        assertEquals(0L, runtime.completedBatches())
        assertEquals(2, runtime.slab.availableSlots())
        assertEquals(0, runtime.pendingCount())

        // Submit a new batch at epoch 2 and confirm it succeeds.
        val freshFuture = service.submitBatch(listOf(ray.copy(rayId = 8)))
        val cmd2 = runtime.cmdRing.tryPop()!!
        assertEquals(2L, cmd2.header.epochGen)

        writeFakeHit(runtime.slab.segment, cmd2.outSlabOffset, rayId = 8, distance = 5.0f)
        val freshResult = RingSlot(
            header = FrameHeader(
                msgType = ProtocolConstants.MSG_RESULT,
                payloadLen = ProtocolConstants.RAY_HIT_SIZE.toInt(),
                correlationId = cmd2.header.correlationId,
                epochGen = 2L,
            ),
            slabOffset = cmd2.outSlabOffset,
            itemCount = 1,
            status = ProtocolConstants.STATUS_OK,
        )
        assertTrue(runtime.cplRing.tryPush(freshResult))

        assertEquals(1, runtime.drainCompletions())
        assertEquals(1L, runtime.completedBatches())
        val hits = freshFuture.get()
        assertEquals(1, hits.size)
        assertTrue(hits[0].hit)
        assertEquals(8, hits[0].rayId)
        assertEquals(BlockFace.UP, hits[0].face)
        assertEquals(5.0f, hits[0].distance)

        // Pre-queue MSG_SHUTDOWN_ACK via a tiny responder thread for clean shutdown verification.
        val responder = Thread {
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline) {
                val cmd = runtime.cmdRing.tryPop()
                if (cmd != null && cmd.header.msgType == ProtocolConstants.MSG_SHUTDOWN) {
                    runtime.cplRing.tryPush(
                        RingSlot(
                            header = FrameHeader(
                                msgType = ProtocolConstants.MSG_SHUTDOWN_ACK,
                                correlationId = cmd.header.correlationId,
                                epochGen = cmd.header.epochGen,
                            ),
                        ),
                    )
                    return@Thread
                }
                Thread.yield()
            }
        }
        responder.start()

        assertTrue(runtime.shutdown(timeoutMs = 2_000L))
        responder.join(1_000L)
        assertTrue(bridge.joinCalled)
        assertTrue(runtime.isArenaClosed())
        assertTrue(bridge.closed)
    }

    @Test
    fun `arena stays open if worker join times out`() {
        val bridge = StubNativeBridge(joinReturnCode = 1)
        val runtime = ChromolyRuntime(
            bridge = bridge,
            ringCapacity = 8,
            slabBytes = 4_096L,
            maxInFlight = 2,
        )
        runtime.start()

        val responder = Thread {
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline) {
                val cmd = runtime.cmdRing.tryPop()
                if (cmd != null && cmd.header.msgType == ProtocolConstants.MSG_SHUTDOWN) {
                    runtime.cplRing.tryPush(
                        RingSlot(
                            header = FrameHeader(
                                msgType = ProtocolConstants.MSG_SHUTDOWN_ACK,
                                correlationId = cmd.header.correlationId,
                                epochGen = cmd.header.epochGen,
                            ),
                        ),
                    )
                    return@Thread
                }
                Thread.yield()
            }
        }
        responder.start()

        assertFalse(runtime.shutdown(timeoutMs = 1_000L))
        responder.join(1_000L)
        assertTrue(bridge.joinCalled)
        assertFalse(runtime.isArenaClosed(), "Arena must NOT close when chromoly_join times out")
        assertFalse(bridge.closed)
    }
}
