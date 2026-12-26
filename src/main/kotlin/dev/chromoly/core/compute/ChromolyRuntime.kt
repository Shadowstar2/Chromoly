package dev.chromoly.core.compute

import dev.chromoly.core.ffi.NativeBridge
import dev.chromoly.core.ffi.ResidentMemoryStats
import dev.chromoly.core.protocol.EpochTracker
import dev.chromoly.core.protocol.FrameHeader
import dev.chromoly.core.protocol.PayloadSlab
import dev.chromoly.core.protocol.ProtocolConstants
import dev.chromoly.core.protocol.RingSlot
import dev.chromoly.core.protocol.SpscRing
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Snapshot of fixed SPSC command/verdict ring utilization and backpressure counters.
 */
data class RingStats(
    val cmdUsed: Long,
    val cmdCapacity: Int,
    val cmdUtilizationPct: Double,
    val cmdPeakPct: Double,
    val cplUsed: Long,
    val cplCapacity: Int,
    val cplUtilizationPct: Double,
    val cplPeakPct: Double,
    val fullRingDrops: Long,
)

/**
 * Owns the single process-wide [Arena.ofShared] backing both fixed SPSC rings and the
 * pre-allocated off-heap payload slab, coordinates the Rust worker thread, tracks ring
 * utilization and throttled high-water backpressure warnings, and enforces `epoch_gen`
 * staleness filtering and ordered teardown.
 *
 * Threading invariant (Paper 1.21+):
 * The Paper main tick thread is the sole producer on `cmdRing` and the sole consumer
 * on `cplRing`, draining completions non-blockingly once per tick via [drainCompletions].
 */
class ChromolyRuntime(
    private val bridge: NativeBridge,
    private val logger: Logger = Logger.getLogger("Chromoly"),
    ringCapacity: Int = ProtocolConstants.DEFAULT_RING_CAPACITY,
    slabBytes: Long = ProtocolConstants.DEFAULT_SLAB_BYTES,
    maxInFlight: Int = ProtocolConstants.DEFAULT_MAX_IN_FLIGHT,
    val maxResidentBytes: Long = ProtocolConstants.DEFAULT_MAX_RESIDENT_BYTES,
    private val highUtilizationThreshold: Double = ProtocolConstants.RING_HIGH_UTILIZATION_THRESHOLD,
    private val warnIntervalNanos: Long = ProtocolConstants.HIGH_UTILIZATION_WARN_INTERVAL_NANOS,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) {
    private class PendingJob(
        val epochGen: Long,
        val allocation: PayloadSlab.Allocation,
        val future: CompletableFuture<List<RayHit>>,
        val decoder: (MemorySegment, Long, Int) -> List<RayHit>,
    )

    private val arena: Arena = Arena.ofShared()
    internal val cmdRing: SpscRing
    internal val cplRing: SpscRing
    internal val slab: PayloadSlab
    val epochTracker: EpochTracker = EpochTracker(initialEpoch = 1L)

    private val nextCorrelationId = AtomicLong(1L)
    private val pending = HashMap<Long, PendingJob>()
    private val shuttingDown = AtomicBoolean(false)
    private val arenaClosed = AtomicBoolean(false)

    private val droppedStaleCount = AtomicLong(0L)
    private val completedCount = AtomicLong(0L)
    private val fullRingDropCount = AtomicLong(0L)
    private var peakCmdUtil: Double = 0.0
    private var peakCplUtil: Double = 0.0
    private val lastCmdWarnNanos = AtomicLong(Long.MIN_VALUE / 2)
    private val lastCplWarnNanos = AtomicLong(Long.MIN_VALUE / 2)
    private val lastFullDropWarnNanos = AtomicLong(Long.MIN_VALUE / 2)

    private var nativeHandle: MemorySegment = MemorySegment.NULL
    private var started = false

    init {
        val cmdBytes = SpscRing.byteSizeFor(ringCapacity)
        val cplBytes = SpscRing.byteSizeFor(ringCapacity)
        val alignedSlabBytes = alignUp64(slabBytes)
        val totalBytes = cmdBytes + cplBytes + alignedSlabBytes

        val master = arena.allocate(totalBytes, ProtocolConstants.CACHE_LINE_SIZE)
        val cmdSegment = master.asSlice(0L, cmdBytes)
        val cplSegment = master.asSlice(cmdBytes, cplBytes)
        val slabSegment = master.asSlice(cmdBytes + cplBytes, alignedSlabBytes)

        cmdRing = SpscRing.initialize(cmdSegment, ringCapacity)
        cplRing = SpscRing.initialize(cplSegment, ringCapacity)
        slab = PayloadSlab(slabSegment, maxInFlight)
    }

    /** Verifies ABI version and struct-size parity, then spawns the Rust worker thread. */
    fun start() {
        check(!started) { "ChromolyRuntime is already started" }
        val abi = bridge.abiVersion()
        check(abi == ProtocolConstants.PROTOCOL_VERSION.toInt()) {
            "ABI version mismatch: native=$abi, expected=${ProtocolConstants.PROTOCOL_VERSION}"
        }
        bridge.verifyStructSizes()
        nativeHandle = bridge.start(cmdRing.segment, cplRing.segment, slab.segment, maxResidentBytes)
        started = true
    }

    /**
     * Increments `epoch_gen` and cancels futures for older epochs.
     *
     * Slab partitions remain held until Rust returns the corresponding completion slot
     * (which is then dropped as stale), guaranteeing zero use-after-reuse races.
     */
    fun advanceEpoch(): Long {
        val newEpoch = epochTracker.advance()
        for (job in pending.values) {
            if (job.epochGen < newEpoch) {
                job.future.cancel(false)
            }
        }
        return newEpoch
    }

    /**
     * Public non-blocking async submit helper returning immediately with a [CompletableFuture].
     * Never blocks, sleeps, or spins if the command ring or payload slab is full.
     */
    fun submitBatchAsync(
        msgType: Short,
        flags: Int = 0,
        itemCount: Int,
        inputBytes: Int,
        outputBytes: Int,
        reserved: Int = 0,
        writer: (MemorySegment, Long) -> Unit,
        decoder: (MemorySegment, Long, Int) -> List<RayHit>,
    ): CompletableFuture<List<RayHit>> =
        submitBatch(msgType, flags, itemCount, inputBytes, outputBytes, reserved, writer, decoder)

    /** Submits a batch command non-blockingly on the Paper main tick thread. */
    internal fun submitBatch(
        msgType: Short,
        flags: Int = 0,
        itemCount: Int,
        inputBytes: Int,
        outputBytes: Int,
        reserved: Int = 0,
        writer: (MemorySegment, Long) -> Unit,
        decoder: (MemorySegment, Long, Int) -> List<RayHit>,
    ): CompletableFuture<List<RayHit>> {
        if (shuttingDown.get() || !started) {
            return CompletableFuture.failedFuture(
                IllegalStateException("ChromolyRuntime is not active"),
            )
        }

        val allocation = slab.acquire(inputBytes, outputBytes)
            ?: return CompletableFuture.failedFuture(
                IllegalStateException("Chromoly payload slab exhausted or batch too large"),
            )

        val correlationId = nextCorrelationId.getAndIncrement()
        val epoch = epochTracker.current()
        val future = CompletableFuture<List<RayHit>>()

        try {
            writer(slab.segment, allocation.inOffset)
        } catch (t: Throwable) {
            slab.release(allocation.slotId)
            return CompletableFuture.failedFuture(t)
        }

        val slot = RingSlot(
            header = FrameHeader(
                magic = ProtocolConstants.MAGIC,
                version = ProtocolConstants.PROTOCOL_VERSION,
                msgType = msgType,
                flags = flags,
                payloadLen = inputBytes,
                correlationId = correlationId,
                epochGen = epoch,
            ),
            slabOffset = allocation.inOffset,
            itemCount = itemCount,
            status = ProtocolConstants.STATUS_OK,
            outSlabOffset = allocation.outOffset,
            outCapacity = outputBytes,
            reserved = reserved,
        )

        pending[correlationId] = PendingJob(epoch, allocation, future, decoder)
        if (!cmdRing.tryPush(slot)) {
            pending.remove(correlationId)
            slab.release(allocation.slotId)
            val drops = fullRingDropCount.incrementAndGet()
            peakCmdUtil = 1.0
            warnThrottled(lastFullDropWarnNanos) {
                logger.warning(
                    "Chromoly command SPSC ring is FULL (capacity=${cmdRing.capacity}, totalDrops=$drops); " +
                        "rejecting submit non-blockingly. Consider increasing runtime.ring-size-mb.",
                )
            }
            return CompletableFuture.failedFuture(
                IllegalStateException("Chromoly command SPSC ring is full"),
            )
        }

        val cmdUtil = cmdRing.utilization()
        if (cmdUtil > peakCmdUtil) peakCmdUtil = cmdUtil
        if (cmdUtil >= highUtilizationThreshold) {
            warnThrottled(lastCmdWarnNanos) {
                logger.warning(
                    "Chromoly command SPSC ring utilization high: ${"%.1f".format(cmdUtil * 100.0)}% " +
                        "(${cmdRing.size()}/${cmdRing.capacity} slots). Consider increasing runtime.ring-size-mb.",
                )
            }
        }

        return future
    }

    /**
     * Drains ready verdicts non-blockingly on the Paper main tick thread.
     * Drops stale completions whose `epoch_gen` no longer matches [epochTracker].
     *
     * Returns the number of completion frames popped from `cplRing`.
     */
    fun drainCompletions(maxFrames: Int = Int.MAX_VALUE): Int {
        val cplUtilBefore = cplRing.utilization()
        if (cplUtilBefore > peakCplUtil) peakCplUtil = cplUtilBefore
        if (cplUtilBefore >= highUtilizationThreshold) {
            warnThrottled(lastCplWarnNanos) {
                logger.warning(
                    "Chromoly verdict SPSC ring utilization high: ${"%.1f".format(cplUtilBefore * 100.0)}% " +
                        "(${cplRing.size()}/${cplRing.capacity} slots). Consider increasing runtime.ring-size-mb.",
                )
            }
        }

        var processed = 0
        while (processed < maxFrames) {
            val slot = cplRing.tryPop() ?: break
            processed++
            handleCompletionSlot(slot)
        }
        return processed
    }

    private fun handleCompletionSlot(slot: RingSlot) {
        val header = slot.header
        if (!header.isValid()) {
            logger.warning("Dropping malformed completion frame (magic=0x${header.magic.toString(16)}, version=${header.version})")
            return
        }

        if (header.msgType != ProtocolConstants.MSG_RESULT) {
            return
        }

        val job = pending.remove(header.correlationId) ?: return
        // Worker has finished writing to this partition, so it is now safe to release.
        slab.release(job.allocation.slotId)

        if (!epochTracker.isCurrent(header.epochGen) || header.epochGen != job.epochGen) {
            droppedStaleCount.incrementAndGet()
            job.future.cancel(false)
            return
        }

        if (slot.status != ProtocolConstants.STATUS_OK) {
            val msg = if (slot.status == ProtocolConstants.STATUS_RESIDENT_LIMIT_EXCEEDED) {
                "Resident Rust memory cap exceeded (max=${maxResidentBytes / (1024L * 1024L)} MB)"
            } else {
                "Rust worker returned error status=${slot.status} for correlationId=${header.correlationId}"
            }
            job.future.completeExceptionally(IllegalStateException(msg))
            return
        }

        try {
            val decoded = job.decoder(slab.segment, slot.slabOffset, slot.itemCount)
            completedCount.incrementAndGet()
            job.future.complete(decoded)
        } catch (t: Throwable) {
            job.future.completeExceptionally(t)
        }
    }

    /**
     * Performs ordered, race-free shutdown:
     * 1. Marks runtime shutting down and increments `epoch_gen`.
     * 2. Cancels all pending futures.
     * 3. Enqueues `MSG_SHUTDOWN`.
     * 4. Waits up to [timeoutMs] for `MSG_SHUTDOWN_ACK`.
     * 5. Joins the Rust worker thread.
     * 6. Closes [Arena.ofShared] ONLY after the worker thread has been cleanly joined.
     *
     * Returns `true` if teardown completed cleanly and the Arena was closed.
     */
    fun shutdown(timeoutMs: Long = ProtocolConstants.DEFAULT_SHUTDOWN_TIMEOUT_MS): Boolean {
        if (!shuttingDown.compareAndSet(false, true)) {
            return arenaClosed.get()
        }

        // Advance epoch and cancel all pending jobs immediately.
        val shutdownEpoch = epochTracker.advance()
        for (job in pending.values) {
            job.future.cancel(false)
        }

        if (!started) {
            closeArenaIfOpen()
            bridge.close()
            return true
        }

        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        val shutdownCorrelationId = nextCorrelationId.getAndIncrement()
        val shutdownSlot = RingSlot(
            header = FrameHeader(
                magic = ProtocolConstants.MAGIC,
                version = ProtocolConstants.PROTOCOL_VERSION,
                msgType = ProtocolConstants.MSG_SHUTDOWN,
                flags = 0,
                payloadLen = 0,
                correlationId = shutdownCorrelationId,
                epochGen = shutdownEpoch,
            ),
        )

        // Enqueue MSG_SHUTDOWN while draining completions to avoid deadlock if cplRing is full.
        var enqueued = cmdRing.tryPush(shutdownSlot)
        while (!enqueued && System.nanoTime() < deadlineNanos) {
            drainCompletions()
            enqueued = cmdRing.tryPush(shutdownSlot)
            if (!enqueued) {
                Thread.onSpinWait()
                Thread.yield()
            }
        }

        if (!enqueued) {
            logger.severe("Timed out enqueueing MSG_SHUTDOWN; leaving shared Arena open to prevent native UAF.")
            return false
        }

        // Wait for MSG_SHUTDOWN_ACK (all older MSG_RESULT completions are dropped via epoch_gen).
        var ackReceived = false
        while (!ackReceived && System.nanoTime() < deadlineNanos) {
            val slot = cplRing.tryPop()
            if (slot != null) {
                if (slot.header.msgType == ProtocolConstants.MSG_SHUTDOWN_ACK &&
                    slot.header.correlationId == shutdownCorrelationId
                ) {
                    ackReceived = true
                } else {
                    handleCompletionSlot(slot)
                }
            } else {
                Thread.onSpinWait()
                Thread.yield()
            }
        }

        if (!ackReceived) {
            logger.warning("Timed out waiting for MSG_SHUTDOWN_ACK; attempting bounded worker join.")
        }

        val remainingMs = TimeUnit.NANOSECONDS
            .toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))
            .coerceAtLeast(1L)
        val joinRc = bridge.join(nativeHandle, remainingMs)
        if (joinRc != 0) {
            logger.severe(
                "chromoly_join returned $joinRc (ackReceived=$ackReceived); leaving shared Arena open to avoid freeing active native memory.",
            )
            return false
        }

        nativeHandle = MemorySegment.NULL
        started = false
        for (job in pending.values) {
            slab.release(job.allocation.slotId)
        }
        pending.clear()
        closeArenaIfOpen()
        bridge.close()
        return true
    }

    /** Returns live utilization and backpressure stats for both fixed SPSC rings. */
    fun ringStats(): RingStats {
        val cmdUsed = cmdRing.size()
        val cplUsed = cplRing.size()
        val cmdUtil = (cmdUsed.toDouble() / cmdRing.capacity.toDouble()).coerceIn(0.0, 1.0)
        val cplUtil = (cplUsed.toDouble() / cplRing.capacity.toDouble()).coerceIn(0.0, 1.0)
        if (cmdUtil > peakCmdUtil) peakCmdUtil = cmdUtil
        if (cplUtil > peakCplUtil) peakCplUtil = cplUtil
        return RingStats(
            cmdUsed = cmdUsed,
            cmdCapacity = cmdRing.capacity,
            cmdUtilizationPct = cmdUtil * 100.0,
            cmdPeakPct = peakCmdUtil * 100.0,
            cplUsed = cplUsed,
            cplCapacity = cplRing.capacity,
            cplUtilizationPct = cplUtil * 100.0,
            cplPeakPct = peakCplUtil * 100.0,
            fullRingDrops = fullRingDropCount.get(),
        )
    }

    /** Returns live dynamically scaled resident Rust memory stats. */
    fun residentMemoryStats(): ResidentMemoryStats =
        if (started && nativeHandle != MemorySegment.NULL) {
            bridge.residentStats(nativeHandle)
        } else {
            ResidentMemoryStats(0L, 0L, maxResidentBytes, 0L)
        }

    private fun warnThrottled(lastWarnRef: AtomicLong, emit: () -> Unit) {
        val now = nanoTimeProvider()
        val last = lastWarnRef.get()
        if (now - last >= warnIntervalNanos && lastWarnRef.compareAndSet(last, now)) {
            emit()
        }
    }

    private fun closeArenaIfOpen() {
        if (arenaClosed.compareAndSet(false, true)) {
            arena.close()
        }
    }

    fun isArenaClosed(): Boolean = arenaClosed.get()

    fun isShuttingDown(): Boolean = shuttingDown.get()

    fun droppedStaleFrames(): Long = droppedStaleCount.get()

    fun fullRingDrops(): Long = fullRingDropCount.get()

    fun completedBatches(): Long = completedCount.get()

    fun pendingCount(): Int = pending.size

    companion object {
        private fun alignUp64(value: Long): Long {
            require(value >= 128L) { "Slab size must be at least 128 bytes, got $value" }
            val mask = ProtocolConstants.CACHE_LINE_SIZE - 1L
            return (value + mask) and mask.inv()
        }
    }
}
