package dev.chromoly.core.compute

import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.ProtocolLayouts
import java.lang.foreign.MemorySegment

/**
 * Reusable main-thread primitive staging buffers for bulk vectorized off-heap slab transfers
 * via [MemorySegment.copy].
 *
 * Wire layout contract (unchanged from `rust-core/src/lib.rs`, little-endian `#[repr(C)]`):
 * - `RayInput`:   48 bytes = `6` x `Long`
 * - `EntityAabb`: 56 bytes = `7` x `Long`
 * - `RayHit`:     48 bytes = `6` x `Long`
 *
 * Because buffers are owned exclusively by Paper's main tick thread (the sole SPSC producer
 * and consumer), normal ticks perform zero staging-array allocations.
 */
class SlabStagingBuffers(
    initialRayCapacity: Int = DEFAULT_INITIAL_RAY_CAPACITY,
    initialEntityCapacity: Int = DEFAULT_INITIAL_ENTITY_CAPACITY,
) {
    internal var rayInputLongs = LongArray(initialRayCapacity * RAY_INPUT_LONGS)
        private set
    internal var entityAabbLongs = LongArray(initialEntityCapacity * ENTITY_AABB_LONGS)
        private set
    internal var rayHitLongs = LongArray(initialRayCapacity * RAY_HIT_LONGS)
        private set

    fun ensureRayInputCapacity(count: Int) {
        val needed = checkedMultiply(count, RAY_INPUT_LONGS, "RayInput count")
        if (rayInputLongs.size < needed) {
            rayInputLongs = LongArray(growCapacity(rayInputLongs.size, needed))
        }
    }

    fun ensureEntityCapacity(count: Int) {
        val needed = checkedMultiply(count, ENTITY_AABB_LONGS, "EntityAabb count")
        if (entityAabbLongs.size < needed) {
            entityAabbLongs = LongArray(growCapacity(entityAabbLongs.size, needed))
        }
    }

    fun ensureRayHitCapacity(count: Int) {
        val needed = checkedMultiply(count, RAY_HIT_LONGS, "RayHit count")
        if (rayHitLongs.size < needed) {
            rayHitLongs = LongArray(growCapacity(rayHitLongs.size, needed))
        }
    }

    /**
     * Packs [rays] into [rayInputLongs] and bulk-copies the entire batch into [dst] at [dstOffset]
     * using a single [MemorySegment.copy] call.
     */
    fun copyRayInputs(rays: List<RayInput>, dst: MemorySegment, dstOffset: Long) {
        val count = rays.size
        if (count == 0) return

        val totalLongs = checkedMultiply(count, RAY_INPUT_LONGS, "RayInput count")
        val byteLen = count.toLong() * ProtocolConstants.RAY_INPUT_SIZE
        validateSegmentBounds(dst, dstOffset, byteLen, "RayInput write")

        ensureRayInputCapacity(count)
        val buf = rayInputLongs
        var idx = 0
        for (i in 0 until count) {
            val ray = rays[i]
            buf[idx] = java.lang.Double.doubleToRawLongBits(ray.originX)
            buf[idx + 1] = java.lang.Double.doubleToRawLongBits(ray.originY)
            buf[idx + 2] = java.lang.Double.doubleToRawLongBits(ray.originZ)
            buf[idx + 3] = packIntsLE(
                java.lang.Float.floatToRawIntBits(ray.dirX),
                java.lang.Float.floatToRawIntBits(ray.dirY),
            )
            buf[idx + 4] = packIntsLE(
                java.lang.Float.floatToRawIntBits(ray.dirZ),
                java.lang.Float.floatToRawIntBits(ray.maxDistance),
            )
            buf[idx + 5] = packIntsLE(ray.rayId, ray.mask)
            idx += RAY_INPUT_LONGS
        }

        MemorySegment.copy(buf, 0, dst, ProtocolLayouts.LE_LONG, dstOffset, totalLongs)
    }

    /**
     * Packs [entityCount] flat SoA entity hitboxes into [entityAabbLongs] and bulk-copies them
     * into [dst] at [dstOffset] using a single [MemorySegment.copy] call.
     */
    fun copyEntityAabbs(
        entityCount: Int,
        posX: DoubleArray,
        posY: DoubleArray,
        posZ: DoubleArray,
        halfW: DoubleArray,
        height: DoubleArray,
        targetId: IntArray,
        active: BooleanArray,
        dst: MemorySegment,
        dstOffset: Long,
    ) {
        require(entityCount >= 0) { "entityCount must be non-negative (got $entityCount)" }
        if (entityCount == 0) return

        require(
            posX.size >= entityCount &&
                posY.size >= entityCount &&
                posZ.size >= entityCount &&
                halfW.size >= entityCount &&
                height.size >= entityCount &&
                targetId.size >= entityCount &&
                active.size >= entityCount,
        ) {
            "Entity SoA source arrays are smaller than entityCount=$entityCount"
        }

        val totalLongs = checkedMultiply(entityCount, ENTITY_AABB_LONGS, "EntityAabb count")
        val byteLen = entityCount.toLong() * ProtocolConstants.ENTITY_AABB_SIZE
        validateSegmentBounds(dst, dstOffset, byteLen, "EntityAabb write")

        ensureEntityCapacity(entityCount)
        val buf = entityAabbLongs
        var idx = 0
        for (i in 0 until entityCount) {
            val px = posX[i]
            val py = posY[i]
            val pz = posZ[i]
            val hw = halfW[i]
            buf[idx] = java.lang.Double.doubleToRawLongBits(px - hw)
            buf[idx + 1] = java.lang.Double.doubleToRawLongBits(py)
            buf[idx + 2] = java.lang.Double.doubleToRawLongBits(pz - hw)
            buf[idx + 3] = java.lang.Double.doubleToRawLongBits(px + hw)
            buf[idx + 4] = java.lang.Double.doubleToRawLongBits(py + height[i])
            buf[idx + 5] = java.lang.Double.doubleToRawLongBits(pz + hw)
            // Byte 52 = active (0 or 1), bytes 53..55 = reserved (0).
            buf[idx + 6] = packIntsLE(targetId[i], if (active[i]) 1 else 0)
            idx += ENTITY_AABB_LONGS
        }

        MemorySegment.copy(buf, 0, dst, ProtocolLayouts.LE_LONG, dstOffset, totalLongs)
    }

    /**
     * Bulk-copies [count] flat `RayHit` structs from [src] at [srcOffset] into [rayHitLongs]
     * using a single [MemorySegment.copy] call, then unpacks them into a [List] of [RayHit].
     */
    fun copyRayHits(src: MemorySegment, srcOffset: Long, count: Int): List<RayHit> {
        require(count >= 0) { "RayHit count must be non-negative (got $count)" }
        if (count == 0) return emptyList()

        val totalLongs = checkedMultiply(count, RAY_HIT_LONGS, "RayHit count")
        val byteLen = count.toLong() * ProtocolConstants.RAY_HIT_SIZE
        validateSegmentBounds(src, srcOffset, byteLen, "RayHit read")

        ensureRayHitCapacity(count)
        val buf = rayHitLongs
        MemorySegment.copy(src, ProtocolLayouts.LE_LONG, srcOffset, buf, 0, totalLongs)

        val hits = ArrayList<RayHit>(count)
        var idx = 0
        for (i in 0 until count) {
            val hitX = java.lang.Double.longBitsToDouble(buf[idx])
            val hitY = java.lang.Double.longBitsToDouble(buf[idx + 1])
            val hitZ = java.lang.Double.longBitsToDouble(buf[idx + 2])
            val l3 = buf[idx + 3]
            val l4 = buf[idx + 4]
            val l5 = buf[idx + 5]

            val distance = java.lang.Float.intBitsToFloat(unpackLo(l3))
            val rayId = unpackHi(l3)
            val blockX = unpackLo(l4)
            val blockY = unpackHi(l4)
            val blockZ = unpackLo(l5)
            val tail = unpackHi(l5)
            val faceCode = (tail and 0xFFFF).toShort()
            val hit = ((tail ushr 16) and 0xFF) != 0

            hits.add(
                RayHit(
                    hitX = hitX,
                    hitY = hitY,
                    hitZ = hitZ,
                    distance = distance,
                    rayId = rayId,
                    blockX = blockX,
                    blockY = blockY,
                    blockZ = blockZ,
                    face = BlockFace.fromCode(faceCode),
                    hit = hit,
                ),
            )
            idx += RAY_HIT_LONGS
        }
        return hits
    }

    companion object {
        const val RAY_INPUT_LONGS: Int = (ProtocolConstants.RAY_INPUT_SIZE / Long.SIZE_BYTES).toInt() // 6
        const val ENTITY_AABB_LONGS: Int = (ProtocolConstants.ENTITY_AABB_SIZE / Long.SIZE_BYTES).toInt() // 7
        const val RAY_HIT_LONGS: Int = (ProtocolConstants.RAY_HIT_SIZE / Long.SIZE_BYTES).toInt() // 6

        const val DEFAULT_INITIAL_RAY_CAPACITY: Int = 4096
        const val DEFAULT_INITIAL_ENTITY_CAPACITY: Int = 512

        @JvmStatic
        internal fun packIntsLE(lo: Int, hi: Int): Long =
            (lo.toLong() and 0xFFFF_FFFFL) or (hi.toLong() shl 32)

        @JvmStatic
        internal fun unpackLo(value: Long): Int = value.toInt()

        @JvmStatic
        internal fun unpackHi(value: Long): Int = (value ushr 32).toInt()

        internal fun validateSegmentBounds(
            segment: MemorySegment,
            offset: Long,
            byteLength: Long,
            operation: String,
        ) {
            require(offset >= 0L) { "$operation offset must be non-negative (got $offset)" }
            require(byteLength >= 0L) { "$operation byteLength must be non-negative (got $byteLength)" }
            require(offset % Long.SIZE_BYTES == 0L) {
                "$operation offset must be 8-byte aligned for bulk Long copy (got $offset)"
            }
            require((segment.address() + offset) % Long.SIZE_BYTES == 0L) {
                "$operation effective address must be 8-byte aligned"
            }
            val end = Math.addExact(offset, byteLength)
            require(end <= segment.byteSize()) {
                "$operation exceeds segment bounds: end=$end, segmentSize=${segment.byteSize()}"
            }
        }

        private fun checkedMultiply(a: Int, b: Int, label: String): Int {
            require(a >= 0) { "$label must be non-negative (got $a)" }
            return Math.multiplyExact(a, b)
        }

        private fun growCapacity(current: Int, needed: Int): Int {
            val doubled = when {
                current == 0 -> needed
                current > Int.MAX_VALUE / 2 -> Int.MAX_VALUE
                else -> current * 2
            }
            return if (doubled >= needed) doubled else needed
        }
    }
}
