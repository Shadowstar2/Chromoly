package dev.chromoly.core.protocol

import java.util.concurrent.atomic.AtomicLong

/**
 * Atomic generation counter incremented on world unload and plugin shutdown so any
 * stale in-flight completions arriving from Rust are deterministically dropped.
 */
class EpochTracker(initialEpoch: Long = 1L) {
    private val epoch = AtomicLong(initialEpoch)

    /** Returns the currently active `epoch_gen`. */
    fun current(): Long = epoch.get()

    /** Atomically increments and returns the new `epoch_gen`. */
    fun advance(): Long = epoch.incrementAndGet()

    /** Returns `true` only if [candidateEpoch] matches the currently active generation. */
    fun isCurrent(candidateEpoch: Long): Boolean = epoch.get() == candidateEpoch
}
