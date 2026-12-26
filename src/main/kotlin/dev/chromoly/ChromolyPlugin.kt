package dev.chromoly

import dev.chromoly.commands.ChromolyCommand
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
import dev.chromoly.config.ChromolyConfig
import dev.chromoly.config.ReloadOutcome
import dev.chromoly.ffi.ChromolyNative
import dev.chromoly.ffi.NativeAccessCheck
import dev.chromoly.ffi.NativeLibraryLoader
import dev.chromoly.protocol.ProtocolConstants
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask

/**
 * Chromoly v1.0.0 Paper 1.21+ entrypoint (single-JAR drop-in plugin).
 *
 * Loads `config.yml`, checks JVM native access (`--enable-native-access=ALL-UNNAMED`),
 * extracts the embedded `natives/<os>-<arch>/<library>` Rust cdylib with SHA-256 verification,
 * loads it via FFM `SymbolLookup.libraryLookup`, and registers `/chromoly` with granular
 * LuckPerms permissions (`chromoly.status`, `chromoly.bench`, `chromoly.reload`, `chromoly.*`).
 *
 * Runs strictly on Paper's main tick thread (no Folia region-routing abstractions).
 */
class ChromolyPlugin : JavaPlugin(), Listener {
    var runtime: ChromolyRuntime? = null
        private set

    var raycastService: RaycastService? = null
        private set

    @Volatile
    var activeConfig: ChromolyConfig = ChromolyConfig()
        private set

    private var startupConfig: ChromolyConfig = ChromolyConfig()
    private var drainTask: BukkitTask? = null
    private var resolvedNative: NativeLibraryLoader.ResolvedNative? = null

    override fun onEnable() {
        val version = pluginMeta.version

        saveDefaultConfig()
        val loadedConfig = try {
            ChromolyConfig.fromSection(config)
        } catch (t: Throwable) {
            logger.severe("Invalid config.yml (${t.message}); falling back to safe defaults.")
            ChromolyConfig()
        }
        startupConfig = loadedConfig
        activeConfig = loadedConfig

        // Register /chromoly Brigadier command tree with granular permissions.
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            val command = ChromolyCommand(
                runtimeProvider = { runtime },
                raycastProvider = { raycastService },
                configProvider = { activeConfig },
                startupRuntimeProvider = { startupConfig },
                reloadAction = { reloadChromolyConfig() },
                logger = logger,
            )
            event.registrar().register(
                command.buildLiteral(),
                "Inspect Chromoly status, benchmark raycasting, or reload config.",
                listOf("cml"),
            )
        }

        if (activeConfig.diagnostics.warnMissingNativeAccess && !NativeAccessCheck.isEnabled(ChromolyPlugin::class.java)) {
            logger.warning(
                "Tip: native access is not enabled for ALL-UNNAMED; start Paper with ${NativeAccessCheck.REQUIRED_FLAG} (or set JDK_JAVA_OPTIONS) to silence FFM warnings.",
            )
        }

        val platform = NativeLibraryLoader.platformClassifier()
        val expectedResource = NativeLibraryLoader.embeddedResourcePath()
        val resolved = try {
            NativeLibraryLoader.resolveAndExtract(
                pluginDataDir = dataFolder.toPath(),
                version = version,
                classLoader = javaClass.classLoader,
            )
        } catch (t: Throwable) {
            logger.severe(
                "Failed to extract native binary for platform '$platform' ('$expectedResource'): ${t.message}; disabling Chromoly.",
            )
            server.pluginManager.disablePlugin(this)
            return
        }

        if (resolved == null) {
            logger.severe(
                "Missing native binary for platform '$platform' (expected '$expectedResource' inside JAR); disabling Chromoly.",
            )
            server.pluginManager.disablePlugin(this)
            return
        }

        resolvedNative = resolved
        try {
            val nativeBridge = ChromolyNative.load(resolved.path)
            val rt = ChromolyRuntime(
                bridge = nativeBridge,
                logger = logger,
                ringCapacity = startupConfig.runtime.ringCapacity,
                slabBytes = startupConfig.runtime.slabBytes,
                maxInFlight = ProtocolConstants.DEFAULT_MAX_IN_FLIGHT,
                maxResidentBytes = startupConfig.runtime.maxResidentBytes,
            )
            rt.start()

            runtime = rt
            raycastService = RaycastService(rt)

            server.pluginManager.registerEvents(this, this)
            drainTask = server.scheduler.runTaskTimer(
                this,
                Runnable { rt.drainCompletions() },
                1L,
                1L,
            )

            val shaNote = resolved.shortSha256?.let { ", sha256=$it" } ?: ""
            logger.info(
                "Chromoly v$version enabled (slab=${startupConfig.runtime.slabSizeMb}MB, " +
                    "rings=${startupConfig.runtime.ringSizeMb}MBx2 [${startupConfig.runtime.ringCapacity} slots], " +
                    "maxResident=${startupConfig.runtime.maxResidentMemoryMb}MB, source=${resolved.source}$shaNote)",
            )
        } catch (t: Throwable) {
            logger.severe("Failed to initialize Chromoly native bridge from ${resolved.path}: ${t.message}")
            val clean = runtime?.shutdown(startupConfig.runtime.workerShutdownTimeoutMs) ?: true
            if (clean) {
                NativeLibraryLoader.cleanup(resolvedNative)
            }
            resolvedNative = null
            runtime = null
            raycastService = null
            server.pluginManager.disablePlugin(this)
        }
    }

    /**
     * Hot-reloads `benchmark` and `diagnostics` sections from `config.yml` and bumps `epoch_gen`.
     * Never hot-swaps `chromoly_core.dll` or resizes the off-heap `Arena`; reports any changed
     * `runtime.*` keys so the admin knows a full server restart is required.
     */
    fun reloadChromolyConfig(): ReloadOutcome {
        return try {
            reloadConfig()
            val candidate = ChromolyConfig.fromSection(config)
            val restartKeys = startupConfig.runtime.diffKeys(candidate.runtime)

            // Keep active runtime config pinned to startup values; apply hot-reloadable sections live.
            activeConfig = candidate.copy(runtime = startupConfig.runtime)
            val newEpoch = runtime?.advanceEpoch()
            ReloadOutcome(
                newEpoch = newEpoch,
                restartRequiredKeys = restartKeys,
            )
        } catch (t: Throwable) {
            ReloadOutcome(
                newEpoch = null,
                restartRequiredKeys = emptyList(),
                error = t.message ?: t::class.simpleName,
            )
        }
    }

    @EventHandler
    fun onWorldUnload(event: WorldUnloadEvent) {
        val rt = runtime ?: return
        val newEpoch = rt.advanceEpoch()
        logger.fine("World '${event.world.name}' unloaded; advanced epoch_gen to $newEpoch")
    }

    override fun onDisable() {
        drainTask?.cancel()
        drainTask = null

        val rt = runtime
        if (rt != null) {
            val clean = rt.shutdown(startupConfig.runtime.workerShutdownTimeoutMs)
            if (clean) {
                NativeLibraryLoader.cleanup(resolvedNative)
                logger.info(
                    "Chromoly shut down cleanly (completed=${rt.completedBatches()}, droppedStale=${rt.droppedStaleFrames()}).",
                )
            } else {
                logger.severe("Chromoly shutdown did not join cleanly; shared Arena was kept alive for safety.")
            }
        }

        resolvedNative = null
        raycastService = null
        runtime = null
    }
}
