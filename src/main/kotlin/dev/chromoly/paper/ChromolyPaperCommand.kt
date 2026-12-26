package dev.chromoly.paper

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import dev.chromoly.core.compute.BenchmarkConfig
import dev.chromoly.core.compute.EntityBenchmarkConfig
import dev.chromoly.core.compute.EntityBenchmarkRunner
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.core.lifecycle.ChromolyEngine
import dev.chromoly.core.protocol.ProtocolConstants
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
class ChromolyPaperCommand(
    private val engine: ChromolyEngine,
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
                        emitCard(ctx.source.sender, PaperCardFormatter.statusLines(prefix(), engine.status()))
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
                                val cfg = engine.activeConfig.benchmark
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
                                        handleBenchRays(ctx.source.sender, rays, engine.activeConfig.benchmark.defaultTicks)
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
                                val cfg = engine.activeConfig.benchmark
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
                                        val cfg = engine.activeConfig.benchmark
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
                                                    engine.activeConfig.benchmark.defaultTicks,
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

    private fun prefix(): String = engine.activeConfig.diagnostics.prefix

    private fun handleHelp(sender: CommandSender) {
        val s = PaperCardFormatter.SLATE
        val w = PaperCardFormatter.WHITE
        val d = PaperCardFormatter.DIM
        val lines = mutableListOf<Component>(PaperCardFormatter.header(prefix(), "Chromoly Commands"))
        if (sender.hasPermission(PERM_STATUS)) {
            lines.add(PaperCardFormatter.render("  <$w>/chromoly status</$w> <$d>—</$d> <$s>view runtime health and off-heap stats</$s>"))
        }
        if (sender.hasPermission(PERM_BENCH)) {
            lines.add(PaperCardFormatter.render("  <$w>/chromoly bench</$w> <$d>—</$d> <$s>run rays or moving-entity benchmarks</$s>"))
        }
        if (sender.hasPermission(PERM_RELOAD)) {
            lines.add(PaperCardFormatter.render("  <$w>/chromoly reload</$w> <$d>—</$d> <$s>reload config and bump epoch_gen</$s>"))
        }
        emitCard(sender, lines)
    }

    private fun handleBenchUsage(sender: CommandSender) {
        val s = PaperCardFormatter.SLATE
        val w = PaperCardFormatter.WHITE
        val d = PaperCardFormatter.DIM
        emitCard(
            sender,
            listOf(
                PaperCardFormatter.header(prefix(), "Chromoly Benchmark"),
                PaperCardFormatter.render("  <$w>/chromoly bench rays [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>static 512-AABB raycast benchmark</$s>"),
                PaperCardFormatter.render("  <$w>/chromoly bench entities [entities] [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>moving-entity hitbox snapshot benchmark</$s>"),
            ),
        )
    }

    private fun handleReload(sender: CommandSender) {
        val outcome = engine.reload()
        val lines = mutableListOf<Component>(PaperCardFormatter.header(prefix(), "Chromoly Reload"))
        if (outcome.error != null) {
            lines.add(PaperCardFormatter.error("Reload failed: ${outcome.error}"))
            lines.add(PaperCardFormatter.field("Config", "Previous settings kept active", PaperCardFormatter.SLATE))
            emitCard(sender, lines)
            return
        }
        lines.add(PaperCardFormatter.field("Config", "Reloaded (benchmark and diagnostics applied live)", PaperCardFormatter.EMERALD))
        if (outcome.newEpoch != null) {
            lines.add(PaperCardFormatter.field("Epoch", "Bumped to ${outcome.newEpoch} (stale in-flight frames invalidated)"))
        } else {
            lines.add(PaperCardFormatter.field("Epoch", "Unchanged (runtime inactive)", PaperCardFormatter.SLATE))
        }
        if (outcome.restartRequiredKeys.isNotEmpty()) {
            lines.add(
                PaperCardFormatter.warn(
                    "Restart required: ${outcome.restartRequiredKeys.joinToString(", ")} changed (native library and Arena are not resized live).",
                ),
            )
        }
        emitCard(sender, lines)
    }

    private fun handleBenchRays(sender: CommandSender, raysPerTick: Int, ticks: Int) {
        val service = engine.raycastService
        val rt = engine.runtime
        val benchCfg = engine.activeConfig.benchmark
        val s = PaperCardFormatter.SLATE
        val d = PaperCardFormatter.DIM
        val w = PaperCardFormatter.WHITE
        val e = PaperCardFormatter.EMERALD
        val warn = PaperCardFormatter.AMBER

        if (service == null || rt == null) {
            emitCard(
                sender,
                listOf(
                    PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
                    PaperCardFormatter.warn("Native runtime is inactive; benchmark aborted."),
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
                    PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
                    PaperCardFormatter.error("Invalid arguments: ${ex.message}"),
                    PaperCardFormatter.render("  <$s>Usage:</$s> <$w>/chromoly bench rays [raysPerTick] [ticks]</$w>"),
                ),
            )
            return
        }

        val totalTests = config.raysPerTick.toLong() * config.ticks.toLong() * ProtocolConstants.AABB_SCENE_COUNT.toLong()
        val batches = (0 until config.ticks).map { RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, it) }
        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(config, batches, gcBeforePhase = benchCfg.gcBeforePhase)
        val rustStats = try {
            RaycastBenchmarkRunner.runRustBenchmark(config, batches, service, gcBeforePhase = benchCfg.gcBeforePhase)
        } catch (t: Throwable) {
            emitCard(
                sender,
                buildList {
                    add(PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"))
                    addAll(PaperCardFormatter.benchmarkLines(jvmStats, PaperCardFormatter.SLATE_HEADER, false))
                    add(PaperCardFormatter.error("Chromoly Rust failed: ${t.message ?: t::class.simpleName}"))
                },
            )
            return
        }

        val rustWinsMain = rustStats.avgMainMs < jvmStats.avgMainMs
        val mainSpeedup = if (rustStats.avgMainMs > 0.0) jvmStats.avgMainMs / rustStats.avgMainMs else 0.0
        val rtSpeedup = if (rustStats.avgRoundTripMs > 0.0) jvmStats.avgRoundTripMs / rustStats.avgRoundTripMs else 0.0
        val parityExact = jvmStats.hits == rustStats.hits && jvmStats.misses == rustStats.misses

        val lines = mutableListOf<Component>(
            PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
            PaperCardFormatter.render(
                "  <$s>Workload:</$s> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$d>·</$d> <$w>${ProtocolConstants.AABB_SCENE_COUNT}</$w> <$s>static AABBs (${"%.1f".format(totalTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (config.raysPerTick > EntityBenchmarkConfig.HEAVY_RAYS_THRESHOLD || config.ticks > EntityBenchmarkConfig.HEAVY_TICKS_THRESHOLD) {
            lines.add(PaperCardFormatter.warn("Note: large benchmark counts may briefly stall the main thread."))
        }
        lines.addAll(PaperCardFormatter.benchmarkLines(jvmStats, PaperCardFormatter.SLATE_HEADER, false))
        lines.addAll(PaperCardFormatter.benchmarkLines(rustStats, if (rustWinsMain) e else w, true))
        lines.add(PaperCardFormatter.render("  <$s><b>Summary</b></$s>"))
        lines.add(
            PaperCardFormatter.render(
                "    <$s>Speedup:</$s> <${if (rustWinsMain) e else warn}><b>${"%.2f".format(mainSpeedup)}×</b></${if (rustWinsMain) e else warn}> <$s>main-thread</$s>" +
                    " <$d>·</$d> <${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}><b>${"%.2f".format(rtSpeedup)}×</b></${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}> <$s>round-trip</$s>",
            ),
        )
        lines.add(
            PaperCardFormatter.render(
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
        val service = engine.raycastService
        val rt = engine.runtime
        val benchCfg = engine.activeConfig.benchmark
        val s = PaperCardFormatter.SLATE
        val d = PaperCardFormatter.DIM
        val w = PaperCardFormatter.WHITE
        val e = PaperCardFormatter.EMERALD
        val warn = PaperCardFormatter.AMBER

        if (service == null || rt == null) {
            emitCard(
                sender,
                listOf(
                    PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Entities"),
                    PaperCardFormatter.warn("Native runtime is inactive; benchmark aborted."),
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
                    PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Entities"),
                    PaperCardFormatter.error("Invalid arguments: ${ex.message}"),
                    PaperCardFormatter.render("  <$s>Usage:</$s> <$w>/chromoly bench entities [entities] [raysPerTick] [ticks]</$w>"),
                ),
            )
            return
        }

        if (service.maxRaysPerEntityBatch(config.entities) < 1) {
            emitCard(
                sender,
                listOf(
                    PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Entities"),
                    PaperCardFormatter.error(
                        "${config.entities} entities exceed off-heap slab partition capacity (${rt.slab.maxInputBytesPerBatch} bytes).",
                    ),
                ),
            )
            return
        }

        val batches = (0 until config.ticks).map { RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, it) }
        val jvmStats = EntityBenchmarkRunner.runJvmBaseline(config, batches, gcBeforePhase = benchCfg.gcBeforePhase)
        val rustStats = try {
            EntityBenchmarkRunner.runRustBenchmark(config, batches, service, gcBeforePhase = benchCfg.gcBeforePhase)
        } catch (t: Throwable) {
            emitCard(
                sender,
                buildList {
                    add(PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Entities"))
                    addAll(PaperCardFormatter.entityBenchmarkLines(jvmStats, PaperCardFormatter.SLATE_HEADER, false))
                    add(PaperCardFormatter.error("Chromoly Rust failed: ${t.message ?: t::class.simpleName}"))
                },
            )
            return
        }

        val rustWinsMain = rustStats.avgMainMs < jvmStats.avgMainMs
        val mainSpeedup = if (rustStats.avgMainMs > 0.0) jvmStats.avgMainMs / rustStats.avgMainMs else 0.0
        val rtSpeedup = if (rustStats.avgRoundTripMs > 0.0) jvmStats.avgRoundTripMs / rustStats.avgRoundTripMs else 0.0
        val parityExact = jvmStats.hits == rustStats.hits && jvmStats.misses == rustStats.misses

        val lines = mutableListOf<Component>(
            PaperCardFormatter.header(prefix(), "Chromoly Benchmark · Entities"),
            PaperCardFormatter.render(
                "  <$s>Workload:</$s> <$w>${config.entities}</$w> <$s>moving entities</$s>" +
                    " <$d>·</$d> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$s>(${"%.1f".format(config.totalSlabTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (config.isHeavyWorkload()) {
            lines.add(PaperCardFormatter.warn("Note: large entity/ray counts may briefly stall the main thread."))
        }
        lines.addAll(PaperCardFormatter.entityBenchmarkLines(jvmStats, PaperCardFormatter.SLATE_HEADER, false))
        lines.addAll(PaperCardFormatter.entityBenchmarkLines(rustStats, if (rustWinsMain) e else w, true))
        lines.add(PaperCardFormatter.render("  <$s><b>Summary</b></$s>"))
        lines.add(
            PaperCardFormatter.render(
                "    <$s>Speedup:</$s> <${if (rustWinsMain) e else warn}><b>${"%.2f".format(mainSpeedup)}×</b></${if (rustWinsMain) e else warn}> <$s>main-thread</$s>" +
                    " <$d>·</$d> <${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}><b>${"%.2f".format(rtSpeedup)}×</b></${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}> <$s>round-trip</$s>",
            ),
        )
        lines.add(
            PaperCardFormatter.render(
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

        fun hasAnyPermission(hasPermission: (String) -> Boolean): Boolean =
            hasPermission(PERM_WILDCARD) || ALL_SUB_PERMISSIONS.any(hasPermission)

        private fun hasAnyPermission(sender: CommandSender): Boolean =
            hasAnyPermission { node -> sender.hasPermission(node) }
    }
}
