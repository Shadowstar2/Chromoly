package dev.chromoly.config

import dev.chromoly.protocol.ProtocolConstants
import org.bukkit.configuration.ConfigurationSection

/**
 * Runtime settings allocated once at startup. Changes require a full server restart.
 */
data class RuntimeConfig(
    val slabSizeMb: Int = DEFAULT_SLAB_SIZE_MB,
    val ringCapacity: Int = DEFAULT_RING_CAPACITY,
    val workerShutdownTimeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS,
) {
    val slabBytes: Long
        get() = slabSizeMb.toLong() * 1024L * 1024L

    fun validate() {
        require(slabSizeMb in MIN_SLAB_SIZE_MB..MAX_SLAB_SIZE_MB) {
            "runtime.slab-size-mb must be between $MIN_SLAB_SIZE_MB and $MAX_SLAB_SIZE_MB (got $slabSizeMb)"
        }
        require(isPowerOfTwo(ringCapacity) && ringCapacity in MIN_RING_CAPACITY..MAX_RING_CAPACITY) {
            "runtime.ring-capacity must be a power of two between $MIN_RING_CAPACITY and $MAX_RING_CAPACITY (got $ringCapacity)"
        }
        require(workerShutdownTimeoutMs in MIN_SHUTDOWN_TIMEOUT_MS..MAX_SHUTDOWN_TIMEOUT_MS) {
            "runtime.worker-shutdown-timeout-ms must be between $MIN_SHUTDOWN_TIMEOUT_MS and $MAX_SHUTDOWN_TIMEOUT_MS (got $workerShutdownTimeoutMs)"
        }
    }

    /** Returns the list of `runtime.*` config keys that differ from [other]. */
    fun diffKeys(other: RuntimeConfig): List<String> {
        val changed = ArrayList<String>(3)
        if (slabSizeMb != other.slabSizeMb) changed.add("runtime.slab-size-mb")
        if (ringCapacity != other.ringCapacity) changed.add("runtime.ring-capacity")
        if (workerShutdownTimeoutMs != other.workerShutdownTimeoutMs) {
            changed.add("runtime.worker-shutdown-timeout-ms")
        }
        return changed
    }

    companion object {
        const val DEFAULT_SLAB_SIZE_MB: Int = 16
        const val MIN_SLAB_SIZE_MB: Int = 1
        const val MAX_SLAB_SIZE_MB: Int = 1024

        const val DEFAULT_RING_CAPACITY: Int = 4096
        const val MIN_RING_CAPACITY: Int = 16
        const val MAX_RING_CAPACITY: Int = 1_048_576

        const val DEFAULT_SHUTDOWN_TIMEOUT_MS: Long = 2_000L
        const val MIN_SHUTDOWN_TIMEOUT_MS: Long = 100L
        const val MAX_SHUTDOWN_TIMEOUT_MS: Long = 60_000L

        fun isPowerOfTwo(value: Int): Boolean = value > 0 && (value and (value - 1)) == 0
    }
}

/**
 * Hot-reloadable benchmark defaults applied via `/chromoly reload`.
 */
data class BenchmarkSettings(
    val defaultRaysPerTick: Int = DEFAULT_RAYS_PER_TICK,
    val defaultTicks: Int = DEFAULT_TICKS,
    val defaultAabbCount: Int = DEFAULT_AABB_COUNT,
    val gcBeforePhase: Boolean = true,
) {
    fun validate() {
        require(defaultRaysPerTick in MIN_RAYS_PER_TICK..MAX_RAYS_PER_TICK) {
            "benchmark.default-rays-per-tick must be between $MIN_RAYS_PER_TICK and $MAX_RAYS_PER_TICK (got $defaultRaysPerTick)"
        }
        require(defaultTicks in MIN_TICKS..MAX_TICKS) {
            "benchmark.default-ticks must be between $MIN_TICKS and $MAX_TICKS (got $defaultTicks)"
        }
        require(defaultAabbCount in MIN_AABB_COUNT..MAX_AABB_COUNT) {
            "benchmark.default-aabb-count must be between $MIN_AABB_COUNT and $MAX_AABB_COUNT (got $defaultAabbCount)"
        }
    }

    companion object {
        const val DEFAULT_RAYS_PER_TICK: Int = 4096
        const val MIN_RAYS_PER_TICK: Int = 1
        const val MAX_RAYS_PER_TICK: Int = 65_536

        const val DEFAULT_TICKS: Int = 100
        const val MIN_TICKS: Int = 1
        const val MAX_TICKS: Int = 2_000

        const val DEFAULT_AABB_COUNT: Int = ProtocolConstants.AABB_SCENE_COUNT
        const val MIN_AABB_COUNT: Int = 1
        const val MAX_AABB_COUNT: Int = 4096
    }
}

/**
 * Hot-reloadable diagnostics and chat formatting settings.
 */
data class DiagnosticsConfig(
    val warnMissingNativeAccess: Boolean = true,
    val prefix: String = DEFAULT_PREFIX,
) {
    fun validate() {
        require(prefix.isNotBlank()) {
            "diagnostics.prefix must not be blank"
        }
    }

    companion object {
        const val DEFAULT_PREFIX: String = "<dark_gray>[</dark_gray><aqua>◆</aqua><dark_gray>]</dark_gray>"
    }
}

/**
 * Validated snapshot of `config.yml`.
 */
data class ChromolyConfig(
    val runtime: RuntimeConfig = RuntimeConfig(),
    val benchmark: BenchmarkSettings = BenchmarkSettings(),
    val diagnostics: DiagnosticsConfig = DiagnosticsConfig(),
) {
    fun validate(): ChromolyConfig {
        runtime.validate()
        benchmark.validate()
        diagnostics.validate()
        return this
    }

    companion object {
        fun fromSection(section: ConfigurationSection): ChromolyConfig {
            val runtime = RuntimeConfig(
                slabSizeMb = section.getInt("runtime.slab-size-mb", RuntimeConfig.DEFAULT_SLAB_SIZE_MB),
                ringCapacity = section.getInt("runtime.ring-capacity", RuntimeConfig.DEFAULT_RING_CAPACITY),
                workerShutdownTimeoutMs = section.getLong(
                    "runtime.worker-shutdown-timeout-ms",
                    RuntimeConfig.DEFAULT_SHUTDOWN_TIMEOUT_MS,
                ),
            )
            val benchmark = BenchmarkSettings(
                defaultRaysPerTick = section.getInt(
                    "benchmark.default-rays-per-tick",
                    BenchmarkSettings.DEFAULT_RAYS_PER_TICK,
                ),
                defaultTicks = section.getInt(
                    "benchmark.default-ticks",
                    BenchmarkSettings.DEFAULT_TICKS,
                ),
                defaultAabbCount = section.getInt(
                    "benchmark.default-aabb-count",
                    BenchmarkSettings.DEFAULT_AABB_COUNT,
                ),
                gcBeforePhase = section.getBoolean("benchmark.gc-before-phase", true),
            )
            val diagnostics = DiagnosticsConfig(
                warnMissingNativeAccess = section.getBoolean("diagnostics.warn-missing-native-access", true),
                prefix = section.getString("diagnostics.prefix") ?: DiagnosticsConfig.DEFAULT_PREFIX,
            )
            return ChromolyConfig(runtime, benchmark, diagnostics).validate()
        }
    }
}

/**
 * Result of executing `/chromoly reload`.
 */
data class ReloadOutcome(
    val newEpoch: Long?,
    val restartRequiredKeys: List<String>,
    val error: String? = null,
)
