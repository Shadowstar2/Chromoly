package dev.chromoly.commands

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
import dev.chromoly.config.ChromolyConfig
import dev.chromoly.config.ReloadOutcome
import dev.chromoly.ffi.NativeAccessCheck
import dev.chromoly.protocol.ProtocolConstants
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import java.util.logging.Logger

/**
 * Paper 1.21+ Brigadier command tree for `/chromoly` with granular LuckPerms nodes:
 * - `chromoly.*` (default: op; children: `chromoly.status`, `chromoly.bench`, `chromoly.reload`)
 * - `chromoly.status` — `/chromoly status`
 * - `chromoly.bench`  — `/chromoly bench [raysPerTick] [ticks]`
 * - `chromoly.reload` — `/chromoly reload`
 */
class ChromolyCommand(
    private val runtimeProvider: () -> ChromolyRuntime?,
    private val raycastProvider: () -> RaycastService?,
    private val configProvider: () -> ChromolyConfig,
    private val startupRuntimeProvider: () -> ChromolyConfig,
    private val reloadAction: () -> ReloadOutcome,
    private val logger: Logger,
) {
    private val plain = PlainTextComponentSerializer.plainText()

    fun buildLiteral(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("chromoly")
            .requires { hasAnyPermission(it.sender) }
            .executes { ctx ->
                handleHelp(ctx.source.sender)
                Command.SINGLE_SUCCESS
            }
            .then(
                Commands.literal("status")
                    .requires { it.sender.hasPermission(PERM_STATUS) }
                    .executes { ctx ->
                        handleStatus(ctx.source.sender)
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("reload")
                    .requires { it.sender.hasPermission(PERM_RELOAD) }
                    .executes { ctx ->
                        handleReload(ctx.source.sender)
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("bench")
                    .requires { it.sender.hasPermission(PERM_BENCH) }
                    .executes { ctx ->
                        val cfg = configProvider().benchmark
                        handleBench(ctx.source.sender, cfg.defaultRaysPerTick, cfg.defaultTicks)
                        Command.SINGLE_SUCCESS
                    }
                    .then(
                        Commands.argument(
                            "raysPerTick",
                            IntegerArgumentType.integer(
                                BenchmarkConfig.MIN_RAYS_PER_TICK,
                                BenchmarkConfig.MAX_RAYS_PER_TICK,
                            ),
                        )
                            .executes { ctx ->
                                val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                handleBench(ctx.source.sender, rays, configProvider().benchmark.defaultTicks)
                                Command.SINGLE_SUCCESS
                            }
                            .then(
                                Commands.argument(
                                    "ticks",
                                    IntegerArgumentType.integer(
                                        BenchmarkConfig.MIN_TICKS,
                                        BenchmarkConfig.MAX_TICKS,
                                    ),
                                )
                                    .executes { ctx ->
                                        val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                        val ticks = IntegerArgumentType.getInteger(ctx, "ticks")
                                        handleBench(ctx.source.sender, rays, ticks)
                                        Command.SINGLE_SUCCESS
                                    },
                            ),
                    ),
            )
            .build()

    private fun prefix(): String = configProvider().diagnostics.prefix

    private fun handleHelp(sender: CommandSender) {
        val s = ChromolyPalette.SLATE
        val w = ChromolyPalette.WHITE
        val d = ChromolyPalette.DIM
        val lines = mutableListOf<Component>(
            ChromolyPalette.header(prefix(), "Chromoly Commands"),
        )
        if (sender.hasPermission(PERM_STATUS)) {
            lines.add(ChromolyPalette.render("  <$w>/chromoly status</$w> <$d>—</$d> <$s>view runtime health and off-heap stats</$s>"))
        }
        if (sender.hasPermission(PERM_BENCH)) {
            lines.add(ChromolyPalette.render("  <$w>/chromoly bench [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>run 512-AABB slab benchmark</$s>"))
        }
        if (sender.hasPermission(PERM_RELOAD)) {
            lines.add(ChromolyPalette.render("  <$w>/chromoly reload</$w> <$d>—</$d> <$s>reload config and bump epoch_gen</$s>"))
        }
        emitCard(sender, lines)
    }

    private fun handleStatus(sender: CommandSender) {
        val rt = runtimeProvider()
        val startupCfg = startupRuntimeProvider().runtime
        val nativeAccess = NativeAccessCheck.isEnabled(ChromolyCommand::class.java)
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        val e = ChromolyPalette.EMERALD
        val warn = ChromolyPalette.AMBER

        val accessText = if (nativeAccess) {
            "<$e>Enabled</$e>"
        } else {
            "<$warn>Disabled</$warn> <$s>(pass --enable-native-access=ALL-UNNAMED)</$s>"
        }

        if (rt == null) {
            emitCard(
                sender,
                listOf(
                    ChromolyPalette.header(prefix(), "Chromoly Status"),
                    ChromolyPalette.field("State", "Inactive (native bridge not started)", warn),
                    ChromolyPalette.render("  <$s>Native access:</$s> $accessText"),
                ),
            )
            return
        }

        val freeSlots = rt.slab.availableSlots()
        val totalSlots = rt.slab.partitionCount
        val slabColor = if (freeSlots == 0) warn else w

        emitCard(
            sender,
            listOf(
                ChromolyPalette.header(prefix(), "Chromoly Status"),
                ChromolyPalette.field("State", "Active", e),
                ChromolyPalette.field("Epoch", "${rt.epochTracker.current()}", w),
                ChromolyPalette.render(
                    "  <$s>Batches:</$s> <$w>${rt.completedBatches()}</$w> <$s>done</$s>" +
                        " <$d>·</$d> <$w>${rt.pendingCount()}</$w> <$s>pending</$s>" +
                        " <$d>·</$d> <$w>${rt.droppedStaleFrames()}</$w> <$s>stale dropped</$s>",
                ),
                ChromolyPalette.render(
                    "  <$s>Slab:</$s> <$slabColor>$freeSlots/$totalSlots</$slabColor> <$s>partitions free</$s> <$s>(${startupCfg.slabSizeMb} MB)</$s>",
                ),
                ChromolyPalette.render(
                    "  <$s>Ring:</$s> <$w>${startupCfg.ringCapacity}</$w> <$s>slots</$s>" +
                        " <$d>·</$d> <$s>shutdown timeout</$s> <$w>${startupCfg.workerShutdownTimeoutMs} ms</$w>",
                ),
                ChromolyPalette.render("  <$s>Native access:</$s> $accessText"),
            ),
        )
    }

    private fun handleReload(sender: CommandSender) {
        val outcome = reloadAction()
        val lines = mutableListOf<Component>(
            ChromolyPalette.header(prefix(), "Chromoly Reload"),
        )

        if (outcome.error != null) {
            lines.add(ChromolyPalette.error("Reload failed: ${outcome.error}"))
            lines.add(ChromolyPalette.field("Config", "Previous settings kept active", ChromolyPalette.SLATE))
            emitCard(sender, lines)
            return
        }

        lines.add(
            ChromolyPalette.field(
                "Config",
                "Reloaded (benchmark and diagnostics applied live)",
                ChromolyPalette.EMERALD,
            ),
        )
        if (outcome.newEpoch != null) {
            lines.add(
                ChromolyPalette.field(
                    "Epoch",
                    "Bumped to ${outcome.newEpoch} (stale in-flight frames invalidated)",
                    ChromolyPalette.WHITE,
                ),
            )
        } else {
            lines.add(
                ChromolyPalette.field("Epoch", "Unchanged (runtime inactive)", ChromolyPalette.SLATE),
            )
        }

        if (outcome.restartRequiredKeys.isNotEmpty()) {
            lines.add(
                ChromolyPalette.warn(
                    "Restart required: ${outcome.restartRequiredKeys.joinToString(", ")} changed (native library and Arena are not resized live).",
                ),
            )
        }

        emitCard(sender, lines)
    }

    private fun handleBench(sender: CommandSender, raysPerTick: Int, ticks: Int) {
        val service = raycastProvider()
        val rt = runtimeProvider()
        val benchCfg = configProvider().benchmark
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        val e = ChromolyPalette.EMERALD
        val warn = ChromolyPalette.AMBER

        if (service == null || rt == null) {
            emitCard(
                sender,
                listOf(
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark"),
                    ChromolyPalette.warn("Native runtime is inactive; benchmark aborted."),
                ),
            )
            return
        }

        val config = try {
            BenchmarkConfig.validate(raysPerTick, ticks)
        } catch (ex: IllegalArgumentException) {
            emitCard(
                sender,
                listOf(
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark"),
                    ChromolyPalette.error("Invalid arguments: ${ex.message}"),
                    ChromolyPalette.render("  <$s>Usage:</$s> <$w>/chromoly bench [raysPerTick] [ticks]</$w>"),
                ),
            )
            return
        }

        val totalRays = config.raysPerTick.toLong() * config.ticks.toLong()
        val totalTests = totalRays * ProtocolConstants.AABB_SCENE_COUNT.toLong()
        val batches = (0 until config.ticks).map { tick ->
            RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, tick)
        }

        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(
            config = config,
            batches = batches,
            gcBeforePhase = benchCfg.gcBeforePhase,
        )
        val rustStats = try {
            RaycastBenchmarkRunner.runRustBenchmark(
                config = config,
                batches = batches,
                service = service,
                gcBeforePhase = benchCfg.gcBeforePhase,
            )
        } catch (t: Throwable) {
            emitCard(
                sender,
                buildList {
                    add(ChromolyPalette.header(prefix(), "Chromoly Benchmark"))
                    addAll(jvmStats.toCardLines(SLATE_HEADER, includeSeparateRoundTrip = false))
                    add(ChromolyPalette.error("Chromoly Rust failed: ${t.message ?: t::class.simpleName}"))
                },
            )
            return
        }

        val rustWinsMain = rustStats.avgMainMs < jvmStats.avgMainMs
        val mainSpeedup = if (rustStats.avgMainMs > 0.0) jvmStats.avgMainMs / rustStats.avgMainMs else 0.0
        val rtSpeedup = if (rustStats.avgRoundTripMs > 0.0) jvmStats.avgRoundTripMs / rustStats.avgRoundTripMs else 0.0
        val mainColor = if (rustWinsMain) e else warn
        val rtColor = if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w
        val parityExact = jvmStats.hits == rustStats.hits && jvmStats.misses == rustStats.misses

        val lines = mutableListOf<Component>(
            ChromolyPalette.header(prefix(), "Chromoly Benchmark"),
            ChromolyPalette.render(
                "  <$s>Workload:</$s> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$d>·</$d> <$w>${ProtocolConstants.AABB_SCENE_COUNT}</$w> <$s>AABBs (${"%.1f".format(totalTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (benchCfg.defaultAabbCount != ProtocolConstants.AABB_SCENE_COUNT) {
            lines.add(
                ChromolyPalette.warn(
                    "Note: config benchmark.default-aabb-count=${benchCfg.defaultAabbCount}, but v1.0.0 Rust kernel uses ${ProtocolConstants.AABB_SCENE_COUNT}.",
                ),
            )
        }
        lines.addAll(jvmStats.toCardLines(SLATE_HEADER, includeSeparateRoundTrip = false))
        lines.addAll(
            rustStats.toCardLines(
                highlightColor = if (rustWinsMain) e else w,
                includeSeparateRoundTrip = true,
            ),
        )
        lines.add(ChromolyPalette.render("  <$s><b>Summary</b></$s>"))
        lines.add(
            ChromolyPalette.render(
                "    <$s>Speedup:</$s> <$mainColor><b>${"%.2f".format(mainSpeedup)}×</b></$mainColor> <$s>main-thread</$s>" +
                    " <$d>·</$d> <$rtColor><b>${"%.2f".format(rtSpeedup)}×</b></$rtColor> <$s>round-trip</$s>",
            ),
        )
        lines.add(
            ChromolyPalette.render(
                "    <$s>Hit parity:</$s> " +
                    if (parityExact) {
                        "<$e>Exact</$e> <$s>(${rustStats.hits} hits · ${rustStats.misses} misses)</$s>"
                    } else {
                        "<$warn>Mismatch</$warn> <$s>(jvm=${jvmStats.hits} vs rust=${rustStats.hits})</$s>"
                    },
            ),
        )
        emitCard(sender, lines)
    }

    private fun emitCard(sender: CommandSender, lines: List<Component>) {
        for (line in lines) {
            sender.sendMessage(line)
            if (sender !is ConsoleCommandSender) {
                logger.info(plain.serialize(line))
            }
        }
    }

    companion object {
        const val PERM_WILDCARD: String = "chromoly.*"
        const val PERM_STATUS: String = "chromoly.status"
        const val PERM_BENCH: String = "chromoly.bench"
        const val PERM_RELOAD: String = "chromoly.reload"

        val ALL_SUB_PERMISSIONS: List<String> = listOf(PERM_STATUS, PERM_BENCH, PERM_RELOAD)

        private const val SLATE_HEADER: String = "#cbd5e1"

        fun hasAnyPermission(hasPermission: (String) -> Boolean): Boolean =
            hasPermission(PERM_WILDCARD) || ALL_SUB_PERMISSIONS.any(hasPermission)

        private fun hasAnyPermission(sender: CommandSender): Boolean =
            hasAnyPermission { node -> sender.hasPermission(node) }
    }
}
