package dev.chromoly.paper

import dev.chromoly.core.lifecycle.ChromolyEngine
import dev.chromoly.core.lifecycle.PlatformLogger
import dev.chromoly.core.lifecycle.ScheduledHandle
import dev.chromoly.core.lifecycle.TickScheduler
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.java.JavaPlugin

/**
 * Paper 1.21+ (and forks) entrypoint delegating all native FFM, ring, config, and
 * lifecycle work to [ChromolyEngine] in `dev.chromoly.core`.
 */
class ChromolyPaperPlugin : JavaPlugin(), Listener {
    lateinit var engine: ChromolyEngine
        private set

    override fun onEnable() {
        val platformLogger = object : PlatformLogger {
            override fun info(message: String) = logger.info(message)
            override fun warn(message: String) = logger.warning(message)
            override fun error(message: String) = logger.severe(message)
            override fun fine(message: String) = logger.fine(message)
        }
        val tickScheduler = TickScheduler { task ->
            val bukkitTask = server.scheduler.runTaskTimer(this, task, 1L, 1L)
            ScheduledHandle { bukkitTask.cancel() }
        }

        engine = ChromolyEngine(
            version = pluginMeta.version,
            dataDir = dataFolder.toPath(),
            classLoader = javaClass.classLoader,
            logger = platformLogger,
            scheduler = tickScheduler,
            nativeAccessTargetClass = ChromolyPaperPlugin::class.java,
            synchronizeAccess = false, // Paper main tick thread is sole SPSC producer/consumer.
        )

        // Register /chromoly Brigadier command tree (granular LuckPerms nodes).
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            val command = ChromolyPaperCommand(engine, logger)
            event.registrar().register(
                command.buildLiteral(),
                "Inspect Chromoly status, benchmark raycasting, or reload config.",
                listOf("cml"),
            )
        }

        if (!engine.start()) {
            server.pluginManager.disablePlugin(this)
            return
        }

        server.pluginManager.registerEvents(this, this)
    }

    @EventHandler
    fun onWorldUnload(event: WorldUnloadEvent) {
        val newEpoch = engine.bumpEpoch() ?: return
        logger.fine("World '${event.world.name}' unloaded; advanced epoch_gen to $newEpoch")
    }

    override fun onDisable() {
        if (::engine.isInitialized) {
            engine.shutdown()
        }
    }
}
