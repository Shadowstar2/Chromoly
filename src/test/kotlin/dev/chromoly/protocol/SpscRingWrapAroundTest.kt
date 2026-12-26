package dev.chromoly.core.protocol

import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpscRingWrapAroundTest {
    private fun makeSlot(correlationId: Long, epochGen: Long = 1L): RingSlot =
        RingSlot(
            header = FrameHeader(
                msgType = ProtocolConstants.MSG_BATCH_RAYCAST,
                payloadLen = 48,
                correlationId = correlationId,
                epochGen = epochGen,
            ),
            slabOffset = correlationId * 64L,
            itemCount = 1,
            outSlabOffset = correlationId * 64L + 32L,
            outCapacity = 48,
        )

    @Test
    fun `head and tail live on separate 64-byte cache lines`() {
        assertEquals(64L, ProtocolConstants.CACHE_LINE_SIZE)
        assertEquals(64L, ProtocolConstants.RING_HEAD_OFFSET)
        assertEquals(128L, ProtocolConstants.RING_TAIL_OFFSET)
        assertTrue(
            ProtocolConstants.RING_TAIL_OFFSET - ProtocolConstants.RING_HEAD_OFFSET >= ProtocolConstants.CACHE_LINE_SIZE,
            "head and tail must be separated by at least one 64-byte cache line",
        )
    }

    @Test
    fun `ring wraps cleanly across multiple laps with backpressure`() {
        val capacity = 4
        Arena.ofShared().use { arena ->
            val seg = arena.allocate(SpscRing.byteSizeFor(capacity), ProtocolConstants.CACHE_LINE_SIZE)
            val ring = SpscRing.initialize(seg, capacity)

            assertNull(ring.tryPop())

            var nextExpected = 0L
            for (lap in 0 until 8) {
                val base = lap * capacity.toLong()
                for (i in 0 until capacity) {
                    assertTrue(ring.tryPush(makeSlot(base + i, lap.toLong() + 1L)))
                }
                // Full ring must reject additional pushes.
                assertFalse(ring.tryPush(makeSlot(-999L)))
                assertEquals(capacity.toLong(), ring.size())

                for (i in 0 until capacity) {
                    val popped = ring.tryPop()
                    assertNotNull(popped)
                    assertEquals(nextExpected, popped.header.correlationId)
                    assertEquals(lap.toLong() + 1L, popped.header.epochGen)
                    assertEquals(nextExpected * 64L, popped.slabOffset)
                    nextExpected++
                }
                assertNull(ring.tryPop())
                assertEquals(0L, ring.size())
            }
        }
    }

    @Test
    fun `ring wraps cleanly across Long MAX_VALUE and unsigned u64 MAX boundaries`() {
        val capacity = 4
        val startValues = listOf(Long.MAX_VALUE - 2L, -3L) // -3L == u64::MAX - 2

        Arena.ofShared().use { arena ->
            val seg = arena.allocate(SpscRing.byteSizeFor(capacity), ProtocolConstants.CACHE_LINE_SIZE)
            val ring = SpscRing.initialize(seg, capacity)

            for (start in startValues) {
                ring.setIndicesForTest(head = start, tail = start)
                for (i in 0L until 20L) {
                    assertTrue(ring.tryPush(makeSlot(i, epochGen = 42L)), "push failed at i=$i (start=$start)")
                    if (i >= 2L) {
                        val popped = ring.tryPop()
                        assertNotNull(popped)
                        assertEquals(i - 2L, popped.header.correlationId)
                        assertEquals(42L, popped.header.epochGen)
                    }
                }
                val a = assertNotNull(ring.tryPop())
                val b = assertNotNull(ring.tryPop())
                assertEquals(18L, a.header.correlationId)
                assertEquals(19L, b.header.correlationId)
                assertNull(ring.tryPop())
            }
        }
    }

    @Test
    fun `concurrent single-producer single-consumer preserves strict FIFO order`() {
        val capacity = 16
        val totalMessages = 20_000L

        Arena.ofShared().use { arena ->
            val seg = arena.allocate(SpscRing.byteSizeFor(capacity), ProtocolConstants.CACHE_LINE_SIZE)
            val ring = SpscRing.initialize(seg, capacity)
            val done = CountDownLatch(1)
            val received = ArrayList<Long>(totalMessages.toInt())

            val consumer = Thread {
                var count = 0L
                while (count < totalMessages) {
                    val slot = ring.tryPop()
                    if (slot != null) {
                        received.add(slot.header.correlationId)
                        count++
                    } else {
                        Thread.onSpinWait()
                    }
                }
                done.countDown()
            }
            consumer.start()

            for (i in 0L until totalMessages) {
                while (!ring.tryPush(makeSlot(i))) {
                    Thread.onSpinWait()
                }
            }

            assertTrue(done.await(5, TimeUnit.SECONDS), "consumer timed out")
            consumer.join(2_000)

            assertEquals(totalMessages.toInt(), received.size)
            for (i in 0 until received.size) {
                assertEquals(i.toLong(), received[i])
            }
        }
    }
}
