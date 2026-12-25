package dev.chromoly

import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
import dev.chromoly.ffi.ChromolyNative
import dev.chromoly.ffi.NativeLibraryLoader
import dev.chromoly.protocol.ProtocolConstants
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask

/**
 * Chromoly v1.0.0 Paper 1.21+ entrypoint.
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

    override fun onEnable() {
        val libFile = NativeLibraryLoader.platformLibraryFileName()
        val libPath = NativeLibraryLoader.resolveLibraryPath(dataFolder.toPath())

        if (libPath == null) {
            logger.warning(
                "Native library '$libFile' not found. Place it in " +
                    "'${dataFolder.toPath().resolve("native")}' or pass " +
                    "-D${NativeLibraryLoader.SYSTEM_PROPERTY_PATH}=/path/to/$libFile. " +
                    "Remember to launch Paper with --enable-native-access=ALL-UNNAMED.",
            )
            return
        }

        try {
            val nativeBridge = ChromolyNative.load(libPath)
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

            logger.info("Chromoly v${pluginMeta.version} enabled using native library: $libPath")
        } catch (t: Throwable) {
            logger.severe("Failed to initialize Chromoly native bridge from $libPath: ${t.message}")
            runtime?.shutdown(ProtocolConstants.DEFAULT_SHUTDOWN_TIMEOUT_MS)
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
                logger.info(
                    "Chromoly shut down cleanly (completed=${rt.completedBatches()}, droppedStale=${rt.droppedStaleFrames()}).",
                )
            } else {
                logger.severe("Chromoly shutdown did not join cleanly; shared Arena was kept alive for safety.")
            }
        }

        raycastService = null
        runtime = null
    }
}
