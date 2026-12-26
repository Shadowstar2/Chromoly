package dev.chromoly.velocity

import com.google.inject.Inject
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.ProxyServer
import dev.chromoly.core.lifecycle.ChromolyEngine
import dev.chromoly.core.lifecycle.PlatformLogger
import dev.chromoly.core.lifecycle.ScheduledHandle
import dev.chromoly.core.lifecycle.TickScheduler
import org.slf4j.Logger
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Velocity 3.x entrypoint declared in `src/main/resources/velocity-plugin.json`.
 *
 * Delegates all native FFM, SPSC ring, config, and shutdown lifecycle logic to
 * [ChromolyEngine] in `dev.chromoly.core`, with zero Bukkit/Paper imports.
 */
class ChromolyVelocityPlugin @Inject constructor(
    private val server: ProxyServer,
    private val logger: Logger,
    @DataDirectory private val dataDirectory: Path,
) {
    lateinit var engine: ChromolyEngine
        private set

    @Subscribe
    fun onProxyInitialize(event: ProxyInitializeEvent) {
        val version = server.pluginManager.getPlugin("chromoly")
            .flatMap { it.description.version }
            .orElse("1.0.0")

        val platformLogger = object : PlatformLogger {
            override fun info(message: String) = logger.info(message)
            override fun warn(message: String) = logger.warn(message)
            override fun error(message: String) = logger.error(message)
            override fun fine(message: String) = logger.debug(message)
        }
        val tickScheduler = TickScheduler { task ->
            val scheduled = server.scheduler
                .buildTask(this, task)
                .repeat(50L, TimeUnit.MILLISECONDS)
                .schedule()
            ScheduledHandle { scheduled.cancel() }
        }

        engine = ChromolyEngine(
            version = version,
            dataDir = dataDirectory,
            classLoader = javaClass.classLoader,
            logger = platformLogger,
            scheduler = tickScheduler,
            nativeAccessTargetClass = ChromolyVelocityPlugin::class.java,
            synchronizeAccess = true, // Velocity scheduler and commands run on executor threads.
        )

        val commandManager = server.commandManager
        val meta = commandManager.metaBuilder("chromoly")
            .aliases("cml")
            .plugin(this)
            .build()
        val brigadier = ChromolyVelocityCommand(engine, logger).createBrigadierCommand()
        commandManager.register(meta, brigadier)

        engine.start()
    }

    @Subscribe
    fun onProxyShutdown(event: ProxyShutdownEvent) {
        if (::engine.isInitialized) {
            engine.shutdown()
        }
    }
}
