package dev.chromoly

import dev.chromoly.commands.ChromolyCommand
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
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
 * Checks JVM native access (`--enable-native-access=ALL-UNNAMED`), extracts the embedded
 * `natives/<os>-<arch>/<library>` Rust cdylib with SHA-256 verification, loads it via FFM
 * `SymbolLookup.libraryLookup`, and registers `/chromoly` (`chromoly.admin`).
 *
 * Runs strictly on Paper's main tick thread (no Folia region-routing abstractions):
 * - Single producer on `cmdRing`, single consumer on `cplRing` drained once per tick.
 * - Increments atomic `epoch_gen` on [WorldUnloadEvent] and [onDisable].
 * - Performs ordered shutdown (`MSG_SHUTDOWN` -> `MSG_SHUTDOWN_ACK` -> join -> close Arena).
 */
class ChromolyPlugin : JavaPlugin(), Listener {
    var runtime: ChromolyRuntime? = null
        private set

    var raycastService: RaycastService? = null
        private set

    private var drainTask: BukkitTask? = null
    private var resolvedNative: NativeLibraryLoader.ResolvedNative? = null

    override fun onEnable() {
        val version = pluginMeta.version

        // Register /chromoly Brigadier command tree (permission: chromoly.admin).
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            val command = ChromolyCommand(
                runtimeProvider = { runtime },
                raycastProvider = { raycastService },
                logger = logger,
            )
            event.registrar().register(
                command.buildLiteral(),
                "Inspect Chromoly status or benchmark JVM vs Rust/Rayon raycasting.",
                listOf("cml"),
            )
        }

        if (!NativeAccessCheck.isEnabled(ChromolyPlugin::class.java)) {
            logger.warning(
                "Tip: native access is not enabled for ALL-UNNAMED; start Paper with ${NativeAccessCheck.REQUIRED_FLAG} (or set JDK_JAVA_OPTIONS) to silence FFM warnings.",
            )
        }

        val expectedResource = NativeLibraryLoader.embeddedResourcePath()
        val resolved = try {
            NativeLibraryLoader.resolveAndExtract(
                pluginDataDir = dataFolder.toPath(),
                version = version,
                classLoader = javaClass.classLoader,
            )
        } catch (t: Throwable) {
            logger.severe("Failed to extract embedded native library '$expectedResource': ${t.message}")
            return
        }

        if (resolved == null) {
            logger.warning(
                "Native library '$expectedResource' is not bundled in this JAR and no fallback was found. " +
                    "Rebuild with `gradle build` or pass -D${NativeLibraryLoader.SYSTEM_PROPERTY_PATH}=/path/to/" +
                    "${NativeLibraryLoader.platformLibraryFileName()}. " +
                    "Remember to launch Paper with ${NativeAccessCheck.REQUIRED_FLAG}.",
            )
            return
        }

        resolvedNative = resolved
        try {
            val nativeBridge = ChromolyNative.load(resolved.path)
            val rt = ChromolyRuntime(
                bridge = nativeBridge,
                logger = logger,
                ringCapacity = ProtocolConstants.DEFAULT_RING_CAPACITY,
                slabBytes = ProtocolConstants.DEFAULT_SLAB_BYTES,
                maxInFlight = ProtocolConstants.DEFAULT_MAX_IN_FLIGHT,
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
                "Chromoly v$version enabled (native source=${resolved.source}, path=${resolved.path}$shaNote)",
            )
        } catch (t: Throwable) {
            logger.severe("Failed to initialize Chromoly native bridge from ${resolved.path}: ${t.message}")
            val clean = runtime?.shutdown(ProtocolConstants.DEFAULT_SHUTDOWN_TIMEOUT_MS) ?: true
            if (clean) {
                NativeLibraryLoader.cleanup(resolvedNative)
            }
            resolvedNative = null
            runtime = null
            raycastService = null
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
            val clean = rt.shutdown(ProtocolConstants.DEFAULT_SHUTDOWN_TIMEOUT_MS)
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
