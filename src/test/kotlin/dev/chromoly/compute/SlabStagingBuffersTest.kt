package dev.chromoly.core.compute

import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SlabStagingBuffersTest {
    @Test
    fun `bulk RayInput copy matches scalar writeTo byte-for-byte`() {
        val rays = listOf(
            RayInput(1.25, 16.5, -3.75, -0.5f, 0.25f, 1.0f, 64.0f, rayId = 7, mask = 0x12345678),
            RayInput(-40.0, 0.0, 42.125, 0.0f, -1.0f, 0.0f, 128.5f, rayId = Int.MAX_VALUE, mask = -1),
            RayInput(0.125, -2.5, 99.0, 0.75f, 0.5f, -0.25f, 12.25f, rayId = 0, mask = 0),
        )
        val totalBytes = rays.size.toLong() * ProtocolConstants.RAY_INPUT_SIZE
        val staging = SlabStagingBuffers(initialRayCapacity = 4, initialEntityCapacity = 4)

        Arena.ofConfined().use { arena ->
            val scalarSeg = arena.allocate(totalBytes, 64L)
            val bulkSeg = arena.allocate(totalBytes, 64L)

            rays.forEachIndexed { i, ray ->
                ray.writeTo(scalarSeg, i.toLong() * ProtocolConstants.RAY_INPUT_SIZE)
            }
            staging.copyRayInputs(rays, bulkSeg, 0L)

            for (byteIdx in 0L until totalBytes) {
                assertEquals(
                    scalarSeg.get(ValueLayout.JAVA_BYTE, byteIdx),
                    bulkSeg.get(ValueLayout.JAVA_BYTE, byteIdx),
                    "Byte mismatch at offset $byteIdx",
                )
            }
        }
    }

    @Test
    fun `bulk EntityAabb copy matches repr(C) field layout byte-for-byte`() {
        val staging = SlabStagingBuffers(initialRayCapacity = 4, initialEntityCapacity = 4)
        val posX = doubleArrayOf(1.5, -10.25)
        val posY = doubleArrayOf(0.0, 2.5)
        val posZ = doubleArrayOf(4.0, 12.75)
        val halfW = doubleArrayOf(0.375, 0.5)
        val height = doubleArrayOf(1.75, 1.5)
        val targetId = intArrayOf(17, 409)
        val active = booleanArrayOf(true, false)
        val totalBytes = 2L * ProtocolConstants.ENTITY_AABB_SIZE

        Arena.ofConfined().use { arena ->
            val bulkSeg = arena.allocate(totalBytes, 64L)
            // Prefill with 0xFF so we prove reserved bytes 53..55 are zeroed.
            bulkSeg.fill(0xFF.toByte())

            staging.copyEntityAabbs(
                entityCount = 2,
                posX = posX,
                posY = posY,
                posZ = posZ,
                halfW = halfW,
                height = height,
                targetId = targetId,
                active = active,
                dst = bulkSeg,
                dstOffset = 0L,
            )

            // Verify entity 0 (active = 1)
            assertEquals(1.125, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MIN_X))
            assertEquals(0.0, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MIN_Y))
            assertEquals(3.625, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MIN_Z))
            assertEquals(1.875, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MAX_X))
            assertEquals(1.75, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MAX_Y))
            assertEquals(4.375, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, 0L + ProtocolLayouts.ENTITY_MAX_Z))
            assertEquals(17, bulkSeg.get(ProtocolLayouts.LE_INT, 0L + ProtocolLayouts.ENTITY_TARGET_ID))
            assertEquals(1.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, 0L + ProtocolLayouts.ENTITY_ACTIVE))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, 53L))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, 54L))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, 55L))

            // Verify entity 1 (active = 0)
            val off1 = ProtocolConstants.ENTITY_AABB_SIZE
            assertEquals(-10.75, bulkSeg.get(ProtocolLayouts.LE_DOUBLE, off1 + ProtocolLayouts.ENTITY_MIN_X))
            assertEquals(409, bulkSeg.get(ProtocolLayouts.LE_INT, off1 + ProtocolLayouts.ENTITY_TARGET_ID))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, off1 + ProtocolLayouts.ENTITY_ACTIVE))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, off1 + 53L))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, off1 + 54L))
            assertEquals(0.toByte(), bulkSeg.get(ProtocolLayouts.LE_BYTE, off1 + 55L))
        }
    }

    @Test
    fun `bulk RayHit read matches scalar struct fields accurately`() {
        val expected = listOf(
            RayHit(1.5, 0.0, -3.25, 8.5f, rayId = 1, blockX = 16, blockY = -1, blockZ = -4, face = BlockFace.UP, hit = true),
            RayHit(0.0, 0.0, 0.0, 0.0f, rayId = 2, blockX = -1, blockY = 0, blockZ = 0, face = BlockFace.NONE, hit = false),
            RayHit(-9.5, 1.25, 6.0, 14.75f, rayId = 999, blockX = 511, blockY = 0, blockZ = 0, face = BlockFace.NORTH, hit = true),
        )
        val totalBytes = expected.size.toLong() * ProtocolConstants.RAY_HIT_SIZE
        val staging = SlabStagingBuffers(initialRayCapacity = 4, initialEntityCapacity = 4)

        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(totalBytes, 64L)
            expected.forEachIndexed { i, h ->
                val off = i.toLong() * ProtocolConstants.RAY_HIT_SIZE
                seg.set(ProtocolLayouts.LE_DOUBLE, off + ProtocolLayouts.RAY_HIT_X, h.hitX)
                seg.set(ProtocolLayouts.LE_DOUBLE, off + ProtocolLayouts.RAY_HIT_Y, h.hitY)
                seg.set(ProtocolLayouts.LE_DOUBLE, off + ProtocolLayouts.RAY_HIT_Z, h.hitZ)
                seg.set(ProtocolLayouts.LE_FLOAT, off + ProtocolLayouts.RAY_HIT_DISTANCE, h.distance)
                seg.set(ProtocolLayouts.LE_INT, off + ProtocolLayouts.RAY_HIT_RAY_ID, h.rayId)
                seg.set(ProtocolLayouts.LE_INT, off + ProtocolLayouts.RAY_HIT_BLOCK_X, h.blockX)
                seg.set(ProtocolLayouts.LE_INT, off + ProtocolLayouts.RAY_HIT_BLOCK_Y, h.blockY)
                seg.set(ProtocolLayouts.LE_INT, off + ProtocolLayouts.RAY_HIT_BLOCK_Z, h.blockZ)
                seg.set(ProtocolLayouts.LE_SHORT, off + ProtocolLayouts.RAY_HIT_FACE, h.face.code)
                seg.set(ProtocolLayouts.LE_BYTE, off + ProtocolLayouts.RAY_HIT_FLAG, if (h.hit) 1 else 0)
                seg.set(ProtocolLayouts.LE_BYTE, off + ProtocolLayouts.RAY_HIT_RESERVED, 0)
            }

            val actual = staging.copyRayHits(seg, 0L, expected.size)
            assertEquals(expected, actual)
        }
    }

    @Test
    fun `staging buffers are reused without reallocation and grow cleanly when exceeded`() {
        val staging = SlabStagingBuffers(initialRayCapacity = 2, initialEntityCapacity = 2)
        val initialRayBuf = staging.rayInputLongs
        val initialHitBuf = staging.rayHitLongs
        val rays2 = List(2) { RayInput(0.0, 1.0, 0.0, 0f, -1f, 0f, 10f, rayId = it) }

        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(512L, 64L)
            staging.copyRayInputs(rays2, seg, 0L)
            staging.copyRayHits(seg, 0L, 2)
            assertSame(initialRayBuf, staging.rayInputLongs)
            assertSame(initialHitBuf, staging.rayHitLongs)

            // Exceeding initial capacity triggers one clean grow.
            val rays5 = List(5) { RayInput(0.0, 1.0, 0.0, 0f, -1f, 0f, 10f, rayId = it) }
            staging.copyRayInputs(rays5, seg, 0L)
            assertTrue(staging.rayInputLongs.size >= 5 * SlabStagingBuffers.RAY_INPUT_LONGS)
        }
    }

    @Test
    fun `bounds and alignment validation rejects invalid slab transfers cleanly`() {
        val staging = SlabStagingBuffers(initialRayCapacity = 4, initialEntityCapacity = 4)
        val rays = listOf(RayInput(0.0, 1.0, 0.0, 0f, -1f, 0f, 10f, rayId = 1))

        Arena.ofConfined().use { arena ->
            val small = arena.allocate(48L, 64L)

            // Negative offset
            assertThrows<IllegalArgumentException> { staging.copyRayInputs(rays, small, -8L) }
            // Unaligned offset (not multiple of 8 bytes)
            assertThrows<IllegalArgumentException> { staging.copyRayInputs(rays, small, 4L) }
            // Overflow past segment end
            assertThrows<IllegalArgumentException> { staging.copyRayInputs(rays, small, 8L) }
            assertThrows<IllegalArgumentException> { staging.copyRayHits(small, 0L, 2) }

            // Short SoA source arrays
            assertThrows<IllegalArgumentException> {
                staging.copyEntityAabbs(
                    entityCount = 2,
                    posX = doubleArrayOf(1.0),
                    posY = doubleArrayOf(0.0, 0.0),
                    posZ = doubleArrayOf(0.0, 0.0),
                    halfW = doubleArrayOf(0.5, 0.5),
                    height = doubleArrayOf(1.5, 1.5),
                    targetId = intArrayOf(0, 1),
                    active = booleanArrayOf(true, true),
                    dst = arena.allocate(256L, 64L),
                    dstOffset = 0L,
                )
            }
        }
    }
}
