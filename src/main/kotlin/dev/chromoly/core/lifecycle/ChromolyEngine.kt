package dev.chromoly.core.lifecycle

import dev.chromoly.core.compute.ChromolyRuntime
import dev.chromoly.core.compute.RaycastService
import dev.chromoly.core.compute.RingStats
import dev.chromoly.core.config.ChromolyConfig
import dev.chromoly.core.config.ReloadOutcome
import dev.chromoly.core.ffi.ChromolyNative
import dev.chromoly.core.ffi.NativeAccessCheck
import dev.chromoly.core.ffi.NativeLibraryLoader
import dev.chromoly.core.ffi.ResidentMemoryStats
import dev.chromoly.core.protocol.ProtocolConstants
import java.nio.file.Path
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Platform-agnostic logging hook implemented by Paper (JUL) and Velocity (SLF4J).
 */
interface PlatformLogger {
    fun info(message: String)
    fun warn(message: String)
    fun error(message: String)
    fun fine(message: String)
}

/** Handle returned by [TickScheduler.scheduleRepeating] so the engine can cancel its drain task. */
fun interface ScheduledHandle {
    fun cancel()
}

/**
 * Platform-agnostic periodic drain scheduler hook implemented by Paper (`BukkitScheduler`)
 * and Velocity (`Scheduler`).
 */
fun interface TickScheduler {
    fun scheduleRepeating(task: Runnable): ScheduledHandle
}

/**
 * Platform-agnostic snapshot of Chromoly runtime health for `/chromoly status`.
 */
data class ChromolyStatusSnapshot(
    val active: Boolean,
    val nativeAccessEnabled: Boolean,
    val epoch: Long = 0L,
    val completedBatches: Long = 0L,
    val pendingBatches: Int = 0,
    val droppedStaleFrames: Long = 0L,
    val slabFreePartitions: Int = 0,
    val slabTotalPartitions: Int = 0,
    val slabSizeMb: Int = 0,
    val ringSizeMb: Int = 0,
    val shutdownTimeoutMs: Long = 0L,
    val rings: RingStats? = null,
    val resident: ResidentMemoryStats? = null,
)

/**
 * Shared platform-agnostic lifecycle engine driving Chromoly's single-JAR Rust/FFM bridge
 * identically on both Paper 1.21+ and Velocity 3.x.
 *
 * Contains zero Bukkit, Paper, Velocity, or Adventure imports.
 */
class ChromolyEngine(
    private val version: String,
    private val dataDir: Path,
    private val classLoader: ClassLoader,
    private val logger: PlatformLogger,
    private val scheduler: TickScheduler,
    private val nativeAccessTargetClass: Class<*> = ChromolyEngine::class.java,
    private val synchronizeAccess: Boolean = false,
) {
    private val accessLock = Any()

    @Volatile
    var runtime: ChromolyRuntime? = null
        private set

    @Volatile
    var raycastService: RaycastService? = null
        private set

    @Volatile
    var activeConfig: ChromolyConfig = ChromolyConfig()
        private set

    @Volatile
    var startupConfig: ChromolyConfig = ChromolyConfig()
        private set

    private var drainHandle: ScheduledHandle? = null
    private var resolvedNative: NativeLibraryLoader.ResolvedNative? = null

    private val configFile: Path
        get() = dataDir.resolve("config.yml")

    private val julBridge: Logger = Logger.getLogger("Chromoly").apply {
        useParentHandlers = false
        handlers.forEach { removeHandler(it) }
        addHandler(object : Handler() {
            override fun publish(record: LogRecord) {
                val msg = record.message ?: return
                when {
                    record.level.intValue() >= Level.SEVERE.intValue() -> logger.error(msg)
                    record.level.intValue() >= Level.WARNING.intValue() -> logger.warn(msg)
                    record.level.intValue() >= Level.INFO.intValue() -> logger.info(msg)
                    else -> logger.fine(msg)
                }
            }

            override fun flush() = Unit
            override fun close() = Unit
        })
    }

    /** Loads config, extracts the embedded native binary, starts the Rust worker, and schedules tick drain. */
    fun start(): Boolean {
        val loadedConfig = try {
            ChromolyConfig.loadFromFile(configFile, saveDefaultIfMissing = true) {
                classLoader.getResourceAsStream("config.yml")
            }
        } catch (t: Throwable) {
            logger.error("Invalid config.yml (${t.message}); falling back to safe defaults.")
            ChromolyConfig()
        }
        startupConfig = loadedConfig
        activeConfig = loadedConfig

        if (activeConfig.diagnostics.warnMissingNativeAccess && !NativeAccessCheck.isEnabled(nativeAccessTargetClass)) {
            logger.warn(
                "Tip: native access is not enabled for ALL-UNNAMED; start the JVM with ${NativeAccessCheck.REQUIRED_FLAG} (or set JDK_JAVA_OPTIONS) to silence FFM warnings.",
            )
        }

        val platform = NativeLibraryLoader.platformClassifier()
        val expectedResource = NativeLibraryLoader.embeddedResourcePath()
        val resolved = try {
            NativeLibraryLoader.resolveAndExtract(
                pluginDataDir = dataDir,
                version = version,
                classLoader = classLoader,
            )
        } catch (t: Throwable) {
            logger.error(
                "Failed to extract native binary for platform '$platform' ('$expectedResource'): ${t.message}; disabling Chromoly.",
            )
            return false
        }

        if (resolved == null) {
            logger.error(
                "Missing native binary for platform '$platform' (expected '$expectedResource' inside JAR); disabling Chromoly.",
            )
            return false
        }

        resolvedNative = resolved
        return try {
            val nativeBridge = ChromolyNative.load(resolved.path)
            val rt = ChromolyRuntime(
                bridge = nativeBridge,
                logger = julBridge,
                ringCapacity = startupConfig.runtime.ringCapacity,
                slabBytes = startupConfig.runtime.slabBytes,
                maxInFlight = ProtocolConstants.DEFAULT_MAX_IN_FLIGHT,
                maxResidentBytes = startupConfig.runtime.maxResidentBytes,
            )
            rt.start()

            runtime = rt
            raycastService = RaycastService(rt)
            drainHandle = scheduler.scheduleRepeating(Runnable { drainCompletions() })

            val shaNote = resolved.shortSha256?.let { ", sha256=$it" } ?: ""
            logger.info(
                "Chromoly v$version enabled (slab=${startupConfig.runtime.slabSizeMb}MB, " +
                    "rings=${startupConfig.runtime.ringSizeMb}MBx2 [${startupConfig.runtime.ringCapacity} slots], " +
                    "maxResident=${startupConfig.runtime.maxResidentMemoryMb}MB, source=${resolved.source}$shaNote)",
            )
            true
        } catch (t: Throwable) {
            logger.error("Failed to initialize Chromoly native bridge from ${resolved.path}: ${t.message}")
            shutdown()
            false
        }
    }

    /** Executes [block] with optional mutual exclusion for multi-threaded proxy executors (Velocity). */
    fun <T> withSpscAccess(block: () -> T): T =
        if (synchronizeAccess) {
            synchronized(accessLock) { block() }
        } else {
            block()
        }

    /** Non-blocking completion drain invoked periodically by the host scheduler. */
    fun drainCompletions(maxFrames: Int = Int.MAX_VALUE): Int {
        val rt = runtime ?: return 0
        return withSpscAccess { rt.drainCompletions(maxFrames) }
    }

    /**
     * Hot-reloads `benchmark` and `diagnostics` sections from `config.yml` and bumps `epoch_gen`.
     * Never hot-swaps the native library, resizes fixed SPSC rings, or resizes the shared `Arena`.
     */
    fun reload(): ReloadOutcome {
        return try {
            val candidate = ChromolyConfig.loadFromFile(configFile, saveDefaultIfMissing = true) {
                classLoader.getResourceAsStream("config.yml")
            }
            val restartKeys = startupConfig.runtime.diffKeys(candidate.runtime)
            activeConfig = candidate.copy(runtime = startupConfig.runtime)
            val newEpoch = bumpEpoch()
            ReloadOutcome(newEpoch = newEpoch, restartRequiredKeys = restartKeys)
        } catch (t: Throwable) {
            ReloadOutcome(
                newEpoch = null,
                restartRequiredKeys = emptyList(),
                error = t.message ?: t::class.simpleName,
            )
        }
    }

    /** Atomically advances `epoch_gen` to invalidate stale in-flight completions. */
    fun bumpEpoch(): Long? {
        val rt = runtime ?: return null
        return withSpscAccess { rt.advanceEpoch() }
    }

    /** Returns a platform-agnostic health snapshot for status reporting. */
    fun status(): ChromolyStatusSnapshot {
        val nativeAccess = NativeAccessCheck.isEnabled(nativeAccessTargetClass)
        val rt = runtime ?: return ChromolyStatusSnapshot(
            active = false,
            nativeAccessEnabled = nativeAccess,
        )
        return withSpscAccess {
            ChromolyStatusSnapshot(
                active = true,
                nativeAccessEnabled = nativeAccess,
                epoch = rt.epochTracker.current(),
                completedBatches = rt.completedBatches(),
                pendingBatches = rt.pendingCount(),
                droppedStaleFrames = rt.droppedStaleFrames(),
                slabFreePartitions = rt.slab.availableSlots(),
                slabTotalPartitions = rt.slab.partitionCount,
                slabSizeMb = startupConfig.runtime.slabSizeMb,
                ringSizeMb = startupConfig.runtime.ringSizeMb,
                shutdownTimeoutMs = startupConfig.runtime.workerShutdownTimeoutMs,
                rings = rt.ringStats(),
                resident = rt.residentMemoryStats(),
            )
        }
    }

    /** Cancels draining, performs bounded `MSG_SHUTDOWN`/`MSG_SHUTDOWN_ACK` + worker join, and closes Arena. */
    fun shutdown(): Boolean {
        drainHandle?.cancel()
        drainHandle = null

        val rt = runtime
        var clean = true
        if (rt != null) {
            clean = withSpscAccess {
                rt.shutdown(startupConfig.runtime.workerShutdownTimeoutMs)
            }
            if (clean) {
                NativeLibraryLoader.cleanup(resolvedNative)
                logger.info(
                    "Chromoly shut down cleanly (completed=${rt.completedBatches()}, droppedStale=${rt.droppedStaleFrames()}).",
                )
            } else {
                logger.error("Chromoly shutdown did not join cleanly; shared Arena was kept alive for safety.")
            }
        }

        resolvedNative = null
        raycastService = null
        runtime = null
        return clean
    }
}
