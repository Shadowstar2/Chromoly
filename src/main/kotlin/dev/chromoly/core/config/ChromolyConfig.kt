package dev.chromoly.core.config

import dev.chromoly.core.protocol.ProtocolConstants
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runtime settings allocated once at startup. Changes require a full restart.
 * SPSC rings remain strictly fixed at startup and are never resized live.
 */
data class RuntimeConfig(
    val slabSizeMb: Int = DEFAULT_SLAB_SIZE_MB,
    val ringSizeMb: Int = DEFAULT_RING_SIZE_MB,
    val maxResidentMemoryMb: Int = DEFAULT_MAX_RESIDENT_MEMORY_MB,
    val workerShutdownTimeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS,
) {
    val slabBytes: Long
        get() = slabSizeMb.toLong() * BYTES_PER_MIB

    val ringBytesPerDirection: Long
        get() = ringSizeMb.toLong() * BYTES_PER_MIB

    /** Fixed power-of-two slot count per SPSC ring direction (`ringSizeMb * 1 MiB / 64`). */
    val ringCapacity: Int
        get() = (ringBytesPerDirection / ProtocolConstants.SLOT_SIZE).toInt()

    val maxResidentBytes: Long
        get() = maxResidentMemoryMb.toLong() * BYTES_PER_MIB

    fun validate() {
        require(slabSizeMb in MIN_SLAB_SIZE_MB..MAX_SLAB_SIZE_MB) {
            "runtime.slab-size-mb must be between $MIN_SLAB_SIZE_MB and $MAX_SLAB_SIZE_MB (got $slabSizeMb)"
        }
        require(isPowerOfTwo(ringSizeMb) && ringSizeMb in MIN_RING_SIZE_MB..MAX_RING_SIZE_MB) {
            "runtime.ring-size-mb must be a power of two between $MIN_RING_SIZE_MB and $MAX_RING_SIZE_MB (got $ringSizeMb)"
        }
        require(isPowerOfTwo(ringCapacity)) {
            "Derived runtime.ring-capacity must be a power of two (got $ringCapacity)"
        }
        require(maxResidentMemoryMb in MIN_RESIDENT_MEMORY_MB..MAX_RESIDENT_MEMORY_MB) {
            "runtime.max-resident-memory-mb must be between $MIN_RESIDENT_MEMORY_MB and $MAX_RESIDENT_MEMORY_MB (got $maxResidentMemoryMb)"
        }
        require(workerShutdownTimeoutMs in MIN_SHUTDOWN_TIMEOUT_MS..MAX_SHUTDOWN_TIMEOUT_MS) {
            "runtime.worker-shutdown-timeout-ms must be between $MIN_SHUTDOWN_TIMEOUT_MS and $MAX_SHUTDOWN_TIMEOUT_MS (got $workerShutdownTimeoutMs)"
        }
    }

    /** Returns the list of `runtime.*` config keys that differ from [other]. */
    fun diffKeys(other: RuntimeConfig): List<String> {
        val changed = ArrayList<String>(4)
        if (slabSizeMb != other.slabSizeMb) changed.add("runtime.slab-size-mb")
        if (ringSizeMb != other.ringSizeMb) changed.add("runtime.ring-size-mb")
        if (maxResidentMemoryMb != other.maxResidentMemoryMb) {
            changed.add("runtime.max-resident-memory-mb")
        }
        if (workerShutdownTimeoutMs != other.workerShutdownTimeoutMs) {
            changed.add("runtime.worker-shutdown-timeout-ms")
        }
        return changed
    }

    companion object {
        const val BYTES_PER_MIB: Long = 1024L * 1024L

        const val DEFAULT_SLAB_SIZE_MB: Int = 16
        const val MIN_SLAB_SIZE_MB: Int = 1
        const val MAX_SLAB_SIZE_MB: Int = 1024

        const val DEFAULT_RING_SIZE_MB: Int = ProtocolConstants.DEFAULT_RING_SIZE_MB // 4 MiB = 65,536 slots
        const val MIN_RING_SIZE_MB: Int = 1
        const val MAX_RING_SIZE_MB: Int = 64

        const val DEFAULT_MAX_RESIDENT_MEMORY_MB: Int = ProtocolConstants.DEFAULT_MAX_RESIDENT_MEMORY_MB // 128 MiB
        const val MIN_RESIDENT_MEMORY_MB: Int = 1
        const val MAX_RESIDENT_MEMORY_MB: Int = 16_384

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
 * Validated, platform-agnostic snapshot of `config.yml`.
 *
 * Uses a built-in zero-dependency YAML subset parser so `dev.chromoly.core` loads cleanly
 * on Paper, Velocity, or plain JDK runtimes with no Bukkit/SnakeYAML classes required.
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
        /** Builds a validated [ChromolyConfig] from a flat dotted-key map (e.g., `"runtime.ring-size-mb" -> "4"`). */
        fun fromMap(values: Map<String, String>): ChromolyConfig {
            val ringSizeMb = when {
                values.containsKey("runtime.ring-size-mb") ->
                    parseInt(values, "runtime.ring-size-mb", RuntimeConfig.DEFAULT_RING_SIZE_MB)
                values.containsKey("runtime.ring-capacity") -> {
                    val cap = parseInt(values, "runtime.ring-capacity", ProtocolConstants.DEFAULT_RING_CAPACITY)
                    val mb = (cap.toLong() * ProtocolConstants.SLOT_SIZE / RuntimeConfig.BYTES_PER_MIB).toInt()
                    mb.coerceAtLeast(1)
                }
                else -> RuntimeConfig.DEFAULT_RING_SIZE_MB
            }

            val runtime = RuntimeConfig(
                slabSizeMb = parseInt(values, "runtime.slab-size-mb", RuntimeConfig.DEFAULT_SLAB_SIZE_MB),
                ringSizeMb = ringSizeMb,
                maxResidentMemoryMb = parseInt(
                    values,
                    "runtime.max-resident-memory-mb",
                    RuntimeConfig.DEFAULT_MAX_RESIDENT_MEMORY_MB,
                ),
                workerShutdownTimeoutMs = parseLong(
                    values,
                    "runtime.worker-shutdown-timeout-ms",
                    RuntimeConfig.DEFAULT_SHUTDOWN_TIMEOUT_MS,
                ),
            )
            val benchmark = BenchmarkSettings(
                defaultRaysPerTick = parseInt(
                    values,
                    "benchmark.default-rays-per-tick",
                    BenchmarkSettings.DEFAULT_RAYS_PER_TICK,
                ),
                defaultTicks = parseInt(
                    values,
                    "benchmark.default-ticks",
                    BenchmarkSettings.DEFAULT_TICKS,
                ),
                defaultAabbCount = parseInt(
                    values,
                    "benchmark.default-aabb-count",
                    BenchmarkSettings.DEFAULT_AABB_COUNT,
                ),
                gcBeforePhase = parseBoolean(values, "benchmark.gc-before-phase", true),
            )
            val diagnostics = DiagnosticsConfig(
                warnMissingNativeAccess = parseBoolean(values, "diagnostics.warn-missing-native-access", true),
                prefix = values["diagnostics.prefix"] ?: DiagnosticsConfig.DEFAULT_PREFIX,
            )
            return ChromolyConfig(runtime, benchmark, diagnostics).validate()
        }

        /** Parses a YAML subset (nested sections, comments, quoted strings, scalars) into dotted keys. */
        fun parseYaml(yamlText: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            val sectionStack = ArrayDeque<Pair<Int, String>>()

            for (rawLine in yamlText.lineSequence()) {
                val stripped = stripYamlComment(rawLine)
                if (stripped.isBlank()) continue

                val indent = stripped.indexOfFirst { !it.isWhitespace() }
                if (indent < 0) continue
                val trimmed = stripped.substring(indent).trimEnd()
                val colon = trimmed.indexOf(':')
                if (colon <= 0) continue

                val key = trimmed.substring(0, colon).trim()
                val rawValue = trimmed.substring(colon + 1).trim()

                while (sectionStack.isNotEmpty() && sectionStack.last().first >= indent) {
                    sectionStack.removeLast()
                }

                if (rawValue.isEmpty()) {
                    sectionStack.addLast(indent to key)
                } else {
                    val fullKey = if (sectionStack.isEmpty()) {
                        key
                    } else {
                        sectionStack.joinToString(".") { it.second } + ".$key"
                    }
                    result[fullKey] = unquoteYamlValue(rawValue)
                }
            }
            return result
        }

        /** Loads and validates [ChromolyConfig] directly from YAML text. */
        fun fromYaml(yamlText: String): ChromolyConfig = fromMap(parseYaml(yamlText))

        /**
         * Ensures [configFile] exists (copying from [defaultResource] when absent), reads it,
         * and returns a validated [ChromolyConfig].
         */
        fun loadFromFile(
            configFile: Path,
            saveDefaultIfMissing: Boolean = true,
            defaultResource: () -> InputStream? = {
                ChromolyConfig::class.java.classLoader.getResourceAsStream("config.yml")
            },
        ): ChromolyConfig {
            if (saveDefaultIfMissing && !Files.exists(configFile)) {
                configFile.parent?.let { Files.createDirectories(it) }
                defaultResource()?.use { stream ->
                    Files.copy(stream, configFile)
                }
            }
            if (!Files.exists(configFile)) {
                return ChromolyConfig()
            }
            val text = Files.readString(configFile, StandardCharsets.UTF_8)
            return fromYaml(text)
        }

        private fun stripYamlComment(line: String): String {
            var inSingle = false
            var inDouble = false
            for (i in line.indices) {
                val c = line[i]
                when {
                    c == '\'' && !inDouble -> inSingle = !inSingle
                    c == '"' && !inSingle && (i == 0 || line[i - 1] != '\\') -> inDouble = !inDouble
                    c == '#' && !inSingle && !inDouble -> return line.substring(0, i)
                }
            }
            return line
        }

        private fun unquoteYamlValue(value: String): String {
            if (value.length >= 2) {
                if (value.startsWith("\"") && value.endsWith("\"")) {
                    return value.substring(1, value.length - 1)
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                }
                if (value.startsWith("'") && value.endsWith("'")) {
                    return value.substring(1, value.length - 1)
                        .replace("''", "'")
                }
            }
            return value
        }

        private fun parseInt(map: Map<String, String>, key: String, default: Int): Int {
            val raw = map[key] ?: return default
            return raw.toIntOrNull()
                ?: throw IllegalArgumentException("$key must be an integer (got '$raw')")
        }

        private fun parseLong(map: Map<String, String>, key: String, default: Long): Long {
            val raw = map[key] ?: return default
            return raw.toLongOrNull()
                ?: throw IllegalArgumentException("$key must be an integer (got '$raw')")
        }

        private fun parseBoolean(map: Map<String, String>, key: String, default: Boolean): Boolean {
            val raw = map[key] ?: return default
            return when (raw.lowercase()) {
                "true", "yes", "on" -> true
                "false", "no", "off" -> false
                else -> throw IllegalArgumentException("$key must be a boolean (got '$raw')")
            }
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
