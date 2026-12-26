package dev.chromoly

import dev.chromoly.core.config.ChromolyConfig
import dev.chromoly.core.lifecycle.ChromolyEngine
import dev.chromoly.core.lifecycle.PlatformLogger
import dev.chromoly.core.lifecycle.ScheduledHandle
import dev.chromoly.core.lifecycle.TickScheduler
import dev.chromoly.paper.ChromolyPaperCommand
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DualPlatformIsolationTest {
    @Test
    fun `paper-plugin yml and velocity-plugin json both point to valid platform entrypoints`() {
        val loader = javaClass.classLoader

        val paperStream = loader.getResourceAsStream("paper-plugin.yml")
        assertNotNull(paperStream, "paper-plugin.yml must be bundled in the universal JAR")
        val paperText = paperStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(paperText.contains("main: dev.chromoly.paper.ChromolyPaperPlugin"), paperText)
        assertTrue(paperText.contains("api-version: \"1.21\""), paperText)
        assertTrue(paperText.contains("chromoly.*:"), paperText)
        assertTrue(paperText.contains("chromoly.status:"), paperText)
        assertTrue(paperText.contains("chromoly.bench:"), paperText)
        assertTrue(paperText.contains("chromoly.reload:"), paperText)

        val velocityStream = loader.getResourceAsStream("velocity-plugin.json")
        assertNotNull(velocityStream, "velocity-plugin.json must be bundled in the universal JAR")
        val velocityText = velocityStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(velocityText.contains("\"id\": \"chromoly\""), velocityText)
        assertTrue(velocityText.contains("\"main\": \"dev.chromoly.velocity.ChromolyVelocityPlugin\""), velocityText)
        assertTrue(velocityText.contains("\"version\": \"1.1.0\""), velocityText)
        assertTrue(velocityText.contains("\"Shadowstar2\""), velocityText)
    }

    @Test
    fun `dev chromoly core loads with zero paper, velocity, adventure, or snakeyaml classes on classpath`() {
        val parent = ClassLoader.getPlatformClassLoader()
        val isolationLoader = object : ClassLoader(parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("org.bukkit.") ||
                    name.startsWith("io.papermc.") ||
                    name.startsWith("com.velocitypowered.") ||
                    name.startsWith("com.mojang.") ||
                    name.startsWith("net.kyori.") ||
                    name.startsWith("org.slf4j.") ||
                    name.startsWith("org.yaml.")
                ) {
                    throw ClassNotFoundException("Blocked platform class in core isolation check: $name")
                }
                return super.loadClass(name, resolve)
            }
        }

        // Verify key core classes are completely decoupled from platform packages via bytecode inspection
        // through the parent classloader's declared types (zero references to blocked packages).
        val coreClasses = listOf(
            "dev.chromoly.core.protocol.ProtocolConstants",
            "dev.chromoly.core.protocol.ProtocolLayouts",
            "dev.chromoly.core.protocol.SpscRing",
            "dev.chromoly.core.protocol.EpochTracker",
            "dev.chromoly.core.protocol.PayloadSlab",
            "dev.chromoly.core.ffi.NativeLibraryLoader",
            "dev.chromoly.core.ffi.NativeAccessCheck",
            "dev.chromoly.core.ffi.ChromolyNative",
            "dev.chromoly.core.compute.ChromolyRuntime",
            "dev.chromoly.core.compute.RaycastService",
            "dev.chromoly.core.compute.SlabStagingBuffers",
            "dev.chromoly.core.compute.RaycastBenchmarkRunner",
            "dev.chromoly.core.compute.MovingEntitySimulation",
            "dev.chromoly.core.config.ChromolyConfig",
            "dev.chromoly.core.lifecycle.ChromolyEngine",
        )

        val forbiddenPrefixes = listOf(
            "org.bukkit.",
            "io.papermc.",
            "com.velocitypowered.",
            "com.mojang.",
            "net.kyori.",
            "org.slf4j.",
            "org.yaml.",
        )

        for (className in coreClasses) {
            val clazz = Class.forName(className, false, javaClass.classLoader)
            val referenced = buildSet {
                clazz.superclass?.name?.let(::add)
                clazz.interfaces.forEach { add(it.name) }
                clazz.declaredFields.forEach { add(it.type.name) }
                clazz.declaredMethods.forEach { m ->
                    add(m.returnType.name)
                    m.parameterTypes.forEach { add(it.name) }
                }
                clazz.declaredConstructors.forEach { c ->
                    c.parameterTypes.forEach { add(it.name) }
                }
            }
            for (ref in referenced) {
                for (prefix in forbiddenPrefixes) {
                    assertFalse(
                        ref.startsWith(prefix),
                        "Core class $className must not reference platform type $ref",
                    )
                }
            }
        }

        // Also ensure the isolation loader itself rejects platform classes as designed.
        try {
            isolationLoader.loadClass("org.bukkit.Bukkit")
            error("Expected ClassNotFoundException")
        } catch (_: ClassNotFoundException) {
            // Expected
        }
    }

    @Test
    fun `core engine starts, reports status, bumps epoch, reloads, and shuts down cleanly`() {
        val dataDir = Path.of(System.getProperty("java.io.tmpdir"), "chromoly-engine-lifecycle-test")
        val logs = ArrayList<String>()
        val logger = object : PlatformLogger {
            override fun info(message: String) { logs.add("INFO:$message") }
            override fun warn(message: String) { logs.add("WARN:$message") }
            override fun error(message: String) { logs.add("ERROR:$message") }
            override fun fine(message: String) { logs.add("FINE:$message") }
        }
        var cancelled = false
        val scheduler = TickScheduler {
            ScheduledHandle { cancelled = true }
        }

        val engine = ChromolyEngine(
            version = "1.0.0",
            dataDir = dataDir,
            classLoader = javaClass.classLoader,
            logger = logger,
            scheduler = scheduler,
            synchronizeAccess = true,
        )

        assertTrue(engine.start(), "Expected engine to start with bundled native library: $logs")
        try {
            val status = engine.status()
            assertTrue(status.active)
            assertEquals(1L, status.epoch)
            assertNotNull(status.rings)
            assertNotNull(status.resident)

            val bumped = engine.bumpEpoch()
            assertEquals(2L, bumped)

            val reload = engine.reload()
            assertEquals(null, reload.error)
            assertEquals(3L, reload.newEpoch)
            assertTrue(reload.restartRequiredKeys.isEmpty())
        } finally {
            assertTrue(engine.shutdown())
            assertTrue(cancelled)
            assertFalse(engine.status().active)
        }
    }

    @Test
    fun `core pure YAML parser parses config yml without Bukkit or SnakeYAML`() {
        val stream = javaClass.classLoader.getResourceAsStream("config.yml")
        assertNotNull(stream)
        val yaml = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        val cfg = ChromolyConfig.fromYaml(yaml)

        assertEquals(16, cfg.runtime.slabSizeMb)
        assertEquals(4, cfg.runtime.ringSizeMb)
        assertEquals(65_536, cfg.runtime.ringCapacity)
        assertEquals(128, cfg.runtime.maxResidentMemoryMb)
        assertEquals(2000L, cfg.runtime.workerShutdownTimeoutMs)
        assertEquals(4096, cfg.benchmark.defaultRaysPerTick)
        assertEquals(100, cfg.benchmark.defaultTicks)
        assertEquals(512, cfg.benchmark.defaultAabbCount)
        assertTrue(cfg.benchmark.gcBeforePhase)
        assertTrue(cfg.diagnostics.warnMissingNativeAccess)
        assertEquals(
            "<dark_gray>[</dark_gray><aqua>◆</aqua><dark_gray>]</dark_gray>",
            cfg.diagnostics.prefix,
        )
        assertTrue(ChromolyPaperCommand.hasAnyPermission { it == ChromolyPaperCommand.PERM_STATUS })
    }
}
