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
 * - `chromoly.bench`  — `/chromoly bench <rays|entities>`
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
                        handleBenchUsage(ctx.source.sender)
                        Command.SINGLE_SUCCESS
                    }
                    .then(
                        Commands.literal("rays")
                            .executes { ctx ->
                                val cfg = configProvider().benchmark
                                handleBenchRays(ctx.source.sender, cfg.defaultRaysPerTick, cfg.defaultTicks)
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
                                        handleBenchRays(ctx.source.sender, rays, configProvider().benchmark.defaultTicks)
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
                                                handleBenchRays(ctx.source.sender, rays, ticks)
                                                Command.SINGLE_SUCCESS
                                            },
                                    ),
                            ),
                    )
                    .then(
                        Commands.literal("entities")
                            .executes { ctx ->
                                val cfg = configProvider().benchmark
                                handleBenchEntities(
                                    ctx.source.sender,
                                    cfg.defaultAabbCount,
                                    cfg.defaultRaysPerTick,
                                    cfg.defaultTicks,
                                )
                                Command.SINGLE_SUCCESS
                            }
                            .then(
                                Commands.argument(
                                    "entities",
                                    IntegerArgumentType.integer(
                                        EntityBenchmarkConfig.MIN_ENTITIES,
                                        EntityBenchmarkConfig.MAX_ENTITIES,
                                    ),
                                )
                                    .executes { ctx ->
                                        val entities = IntegerArgumentType.getInteger(ctx, "entities")
                                        val cfg = configProvider().benchmark
                                        handleBenchEntities(
                                            ctx.source.sender,
                                            entities,
                                            cfg.defaultRaysPerTick,
                                            cfg.defaultTicks,
                                        )
                                        Command.SINGLE_SUCCESS
                                    }
                                    .then(
                                        Commands.argument(
                                            "raysPerTick",
                                            IntegerArgumentType.integer(
                                                EntityBenchmarkConfig.MIN_RAYS_PER_TICK,
                                                EntityBenchmarkConfig.MAX_RAYS_PER_TICK,
                                            ),
                                        )
                                            .executes { ctx ->
                                                val entities = IntegerArgumentType.getInteger(ctx, "entities")
                                                val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                                handleBenchEntities(
                                                    ctx.source.sender,
                                                    entities,
                                                    rays,
                                                    configProvider().benchmark.defaultTicks,
                                                )
                                                Command.SINGLE_SUCCESS
                                            }
                                            .then(
                                                Commands.argument(
                                                    "ticks",
                                                    IntegerArgumentType.integer(
                                                        EntityBenchmarkConfig.MIN_TICKS,
                                                        EntityBenchmarkConfig.MAX_TICKS,
                                                    ),
                                                )
                                                    .executes { ctx ->
                                                        val entities = IntegerArgumentType.getInteger(ctx, "entities")
                                                        val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                                        val ticks = IntegerArgumentType.getInteger(ctx, "ticks")
                                                        handleBenchEntities(ctx.source.sender, entities, rays, ticks)
                                                        Command.SINGLE_SUCCESS
                                                    },
                                            ),
                                    ),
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
            lines.add(ChromolyPalette.render("  <$w>/chromoly bench</$w> <$d>—</$d> <$s>run rays or moving-entity benchmarks</$s>"))
        }
        if (sender.hasPermission(PERM_RELOAD)) {
            lines.add(ChromolyPalette.render("  <$w>/chromoly reload</$w> <$d>—</$d> <$s>reload config and bump epoch_gen</$s>"))
        }
        emitCard(sender, lines)
    }

    private fun handleBenchUsage(sender: CommandSender) {
        val s = ChromolyPalette.SLATE
        val w = ChromolyPalette.WHITE
        val d = ChromolyPalette.DIM
        emitCard(
            sender,
            listOf(
                ChromolyPalette.header(prefix(), "Chromoly Benchmark"),
                ChromolyPalette.render("  <$w>/chromoly bench rays [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>static 512-AABB raycast benchmark</$s>"),
                ChromolyPalette.render("  <$w>/chromoly bench entities [entities] [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>moving-entity hitbox snapshot benchmark</$s>"),
            ),
        )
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
        val rings = rt.ringStats()
        val resident = rt.residentMemoryStats()
        val cmdUtilColor = utilizationColor(rings.cmdUtilizationPct)
        val cplUtilColor = utilizationColor(rings.cplUtilizationPct)
        val resUtilColor = utilizationColor(resident.utilizationPct)
        val mb = 1024.0 * 1024.0
        val dropNote = if (rings.fullRingDrops > 0L) {
            " <$d>·</$d> <$warn>${rings.fullRingDrops}</$warn> <$s>full drops</$s>"
        } else {
            ""
        }
        val rejectNote = if (resident.rejectedAllocs > 0L) {
            " <$d>·</$d> <$warn>${resident.rejectedAllocs}</$warn> <$s>cap rejects</$s>"
        } else {
            ""
        }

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
                    "  <$s>Cmd ring:</$s> <$cmdUtilColor>${"%.1f".format(rings.cmdUtilizationPct)}%</$cmdUtilColor>" +
                        " <$s>(${rings.cmdUsed}/${rings.cmdCapacity} · peak ${"%.1f".format(rings.cmdPeakPct)}% · ${startupCfg.ringSizeMb} MB)</$s>$dropNote",
                ),
                ChromolyPalette.render(
                    "  <$s>Verdict ring:</$s> <$cplUtilColor>${"%.1f".format(rings.cplUtilizationPct)}%</$cplUtilColor>" +
                        " <$s>(${rings.cplUsed}/${rings.cplCapacity} · peak ${"%.1f".format(rings.cplPeakPct)}% · ${startupCfg.ringSizeMb} MB)</$s>",
                ),
                ChromolyPalette.render(
                    "  <$s>Resident RAM:</$s> <$resUtilColor>${"%.2f".format(resident.usedBytes / mb)}</$resUtilColor>" +
                        "<$s>/${"%.0f".format(resident.capBytes / mb)} MB (peak ${"%.2f".format(resident.peakBytes / mb)} MB)</$s>$rejectNote",
                ),
                ChromolyPalette.render(
                    "  <$s>Slab:</$s> <$slabColor>$freeSlots/$totalSlots</$slabColor> <$s>partitions free</$s> <$s>(${startupCfg.slabSizeMb} MB)</$s>" +
                        " <$d>·</$d> <$s>shutdown timeout</$s> <$w>${startupCfg.workerShutdownTimeoutMs} ms</$w>",
                ),
                ChromolyPalette.render("  <$s>Native access:</$s> $accessText"),
            ),
        )
    }

    private fun utilizationColor(pct: Double): String = when {
        pct < 50.0 -> ChromolyPalette.EMERALD
        pct < 80.0 -> ChromolyPalette.WHITE
        else -> ChromolyPalette.AMBER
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

    private fun handleBenchRays(sender: CommandSender, raysPerTick: Int, ticks: Int) {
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
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark · Rays"),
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
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark · Rays"),
                    ChromolyPalette.error("Invalid arguments: ${ex.message}"),
                    ChromolyPalette.render("  <$s>Usage:</$s> <$w>/chromoly bench rays [raysPerTick] [ticks]</$w>"),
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
                    add(ChromolyPalette.header(prefix(), "Chromoly Benchmark · Rays"))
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
            ChromolyPalette.header(prefix(), "Chromoly Benchmark · Rays"),
            ChromolyPalette.render(
                "  <$s>Workload:</$s> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$d>·</$d> <$w>${ProtocolConstants.AABB_SCENE_COUNT}</$w> <$s>static AABBs (${"%.1f".format(totalTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (config.raysPerTick > EntityBenchmarkConfig.HEAVY_RAYS_THRESHOLD || config.ticks > EntityBenchmarkConfig.HEAVY_TICKS_THRESHOLD) {
            lines.add(ChromolyPalette.warn("Note: large benchmark counts may briefly stall the main thread."))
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

    private fun handleBenchEntities(sender: CommandSender, entities: Int, raysPerTick: Int, ticks: Int) {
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
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark · Entities"),
                    ChromolyPalette.warn("Native runtime is inactive; benchmark aborted."),
                ),
            )
            return
        }

        val config = try {
            EntityBenchmarkConfig.validate(entities, raysPerTick, ticks)
        } catch (ex: IllegalArgumentException) {
            emitCard(
                sender,
                listOf(
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark · Entities"),
                    ChromolyPalette.error("Invalid arguments: ${ex.message}"),
                    ChromolyPalette.render("  <$s>Usage:</$s> <$w>/chromoly bench entities [entities] [raysPerTick] [ticks]</$w>"),
                ),
            )
            return
        }

        if (service.maxRaysPerEntityBatch(config.entities) < 1) {
            emitCard(
                sender,
                listOf(
                    ChromolyPalette.header(prefix(), "Chromoly Benchmark · Entities"),
                    ChromolyPalette.error(
                        "${config.entities} entities exceed off-heap slab partition capacity (${rt.slab.maxInputBytesPerBatch} bytes).",
                    ),
                ),
            )
            return
        }

        val batches = (0 until config.ticks).map { tick ->
            RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, tick)
        }

        val jvmStats = EntityBenchmarkRunner.runJvmBaseline(
            config = config,
            batches = batches,
            gcBeforePhase = benchCfg.gcBeforePhase,
        )
        val rustStats = try {
            EntityBenchmarkRunner.runRustBenchmark(
                config = config,
                batches = batches,
                service = service,
                gcBeforePhase = benchCfg.gcBeforePhase,
            )
        } catch (t: Throwable) {
            emitCard(
                sender,
                buildList {
                    add(ChromolyPalette.header(prefix(), "Chromoly Benchmark · Entities"))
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
            ChromolyPalette.header(prefix(), "Chromoly Benchmark · Entities"),
            ChromolyPalette.render(
                "  <$s>Workload:</$s> <$w>${config.entities}</$w> <$s>moving entities</$s>" +
                    " <$d>·</$d> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$s>(${"%.1f".format(config.totalSlabTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (config.isHeavyWorkload()) {
            lines.add(ChromolyPalette.warn("Note: large entity/ray counts may briefly stall the main thread."))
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
