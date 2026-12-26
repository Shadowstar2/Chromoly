package dev.chromoly.velocity

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.builder.RequiredArgumentBuilder
import com.velocitypowered.api.command.BrigadierCommand
import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.proxy.ConsoleCommandSource
import dev.chromoly.core.compute.BenchmarkConfig
import dev.chromoly.core.compute.EntityBenchmarkConfig
import dev.chromoly.core.compute.RaycastBenchmarkRunner
import dev.chromoly.core.lifecycle.ChromolyEngine
import dev.chromoly.core.protocol.ProtocolConstants
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.slf4j.Logger

/**
 * Velocity 3.x Brigadier command tree for `/chromoly`:
 * - `/chromoly status` (`chromoly.status`)
 * - `/chromoly reload` (`chromoly.reload`)
 * - `/chromoly bench rays [raysPerTick] [ticks]` (`chromoly.bench`)
 *
 * Entity/world-specific benchmarks are intentionally omitted on the proxy.
 */
class ChromolyVelocityCommand(
    private val engine: ChromolyEngine,
    private val logger: Logger,
) {
    private val plain = PlainTextComponentSerializer.plainText()

    fun createBrigadierCommand(): BrigadierCommand {
        val root = LiteralArgumentBuilder.literal<CommandSource>("chromoly")
            .requires { hasAnyPermission(it) }
            .executes { ctx ->
                handleHelp(ctx.source)
                Command.SINGLE_SUCCESS
            }
            .then(
                LiteralArgumentBuilder.literal<CommandSource>("status")
                    .requires { it.hasPermission(PERM_STATUS) || it.hasPermission(PERM_WILDCARD) }
                    .executes { ctx ->
                        emitCard(ctx.source, VelocityCardFormatter.statusLines(prefix(), engine.status()))
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                LiteralArgumentBuilder.literal<CommandSource>("reload")
                    .requires { it.hasPermission(PERM_RELOAD) || it.hasPermission(PERM_WILDCARD) }
                    .executes { ctx ->
                        handleReload(ctx.source)
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                LiteralArgumentBuilder.literal<CommandSource>("bench")
                    .requires { it.hasPermission(PERM_BENCH) || it.hasPermission(PERM_WILDCARD) }
                    .executes { ctx ->
                        handleBenchUsage(ctx.source)
                        Command.SINGLE_SUCCESS
                    }
                    .then(
                        LiteralArgumentBuilder.literal<CommandSource>("rays")
                            .executes { ctx ->
                                val cfg = engine.activeConfig.benchmark
                                handleBenchRays(ctx.source, cfg.defaultRaysPerTick, cfg.defaultTicks)
                                Command.SINGLE_SUCCESS
                            }
                            .then(
                                RequiredArgumentBuilder.argument<CommandSource, Int>(
                                    "raysPerTick",
                                    IntegerArgumentType.integer(
                                        BenchmarkConfig.MIN_RAYS_PER_TICK,
                                        BenchmarkConfig.MAX_RAYS_PER_TICK,
                                    ),
                                )
                                    .executes { ctx ->
                                        val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                        handleBenchRays(ctx.source, rays, engine.activeConfig.benchmark.defaultTicks)
                                        Command.SINGLE_SUCCESS
                                    }
                                    .then(
                                        RequiredArgumentBuilder.argument<CommandSource, Int>(
                                            "ticks",
                                            IntegerArgumentType.integer(
                                                BenchmarkConfig.MIN_TICKS,
                                                BenchmarkConfig.MAX_TICKS,
                                            ),
                                        )
                                            .executes { ctx ->
                                                val rays = IntegerArgumentType.getInteger(ctx, "raysPerTick")
                                                val ticks = IntegerArgumentType.getInteger(ctx, "ticks")
                                                handleBenchRays(ctx.source, rays, ticks)
                                                Command.SINGLE_SUCCESS
                                            },
                                    ),
                            ),
                    ),
            )
            .build()

        return BrigadierCommand(root)
    }

    private fun prefix(): String = engine.activeConfig.diagnostics.prefix

    private fun handleHelp(source: CommandSource) {
        val s = VelocityCardFormatter.SLATE
        val w = VelocityCardFormatter.WHITE
        val d = VelocityCardFormatter.DIM
        val lines = mutableListOf<Component>(VelocityCardFormatter.header(prefix(), "Chromoly Commands (Velocity)"))
        if (source.hasPermission(PERM_STATUS) || source.hasPermission(PERM_WILDCARD)) {
            lines.add(VelocityCardFormatter.render("  <$w>/chromoly status</$w> <$d>—</$d> <$s>view runtime health and off-heap stats</$s>"))
        }
        if (source.hasPermission(PERM_BENCH) || source.hasPermission(PERM_WILDCARD)) {
            lines.add(VelocityCardFormatter.render("  <$w>/chromoly bench rays [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>static 512-AABB raycast benchmark</$s>"))
        }
        if (source.hasPermission(PERM_RELOAD) || source.hasPermission(PERM_WILDCARD)) {
            lines.add(VelocityCardFormatter.render("  <$w>/chromoly reload</$w> <$d>—</$d> <$s>reload config and bump epoch_gen</$s>"))
        }
        emitCard(source, lines)
    }

    private fun handleBenchUsage(source: CommandSource) {
        val s = VelocityCardFormatter.SLATE
        val w = VelocityCardFormatter.WHITE
        val d = VelocityCardFormatter.DIM
        emitCard(
            source,
            listOf(
                VelocityCardFormatter.header(prefix(), "Chromoly Benchmark (Velocity)"),
                VelocityCardFormatter.render("  <$w>/chromoly bench rays [raysPerTick] [ticks]</$w> <$d>—</$d> <$s>static 512-AABB raycast benchmark</$s>"),
                VelocityCardFormatter.render("  <$s>Entity/world benchmarks are available on Paper servers only.</$s>"),
            ),
        )
    }

    private fun handleReload(source: CommandSource) {
        val outcome = engine.reload()
        val lines = mutableListOf<Component>(VelocityCardFormatter.header(prefix(), "Chromoly Reload"))
        if (outcome.error != null) {
            lines.add(VelocityCardFormatter.error("Reload failed: ${outcome.error}"))
            lines.add(VelocityCardFormatter.field("Config", "Previous settings kept active", VelocityCardFormatter.SLATE))
            emitCard(source, lines)
            return
        }
        lines.add(VelocityCardFormatter.field("Config", "Reloaded (benchmark and diagnostics applied live)", VelocityCardFormatter.EMERALD))
        if (outcome.newEpoch != null) {
            lines.add(VelocityCardFormatter.field("Epoch", "Bumped to ${outcome.newEpoch} (stale in-flight frames invalidated)"))
        } else {
            lines.add(VelocityCardFormatter.field("Epoch", "Unchanged (runtime inactive)", VelocityCardFormatter.SLATE))
        }
        if (outcome.restartRequiredKeys.isNotEmpty()) {
            lines.add(
                VelocityCardFormatter.warn(
                    "Restart required: ${outcome.restartRequiredKeys.joinToString(", ")} changed (native library and Arena are not resized live).",
                ),
            )
        }
        emitCard(source, lines)
    }

    private fun handleBenchRays(source: CommandSource, raysPerTick: Int, ticks: Int) {
        val service = engine.raycastService
        val rt = engine.runtime
        val benchCfg = engine.activeConfig.benchmark
        val s = VelocityCardFormatter.SLATE
        val d = VelocityCardFormatter.DIM
        val w = VelocityCardFormatter.WHITE
        val e = VelocityCardFormatter.EMERALD
        val warn = VelocityCardFormatter.AMBER

        if (service == null || rt == null) {
            emitCard(
                source,
                listOf(
                    VelocityCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
                    VelocityCardFormatter.warn("Native runtime is inactive; benchmark aborted."),
                ),
            )
            return
        }

        val config = try {
            BenchmarkConfig.validate(raysPerTick, ticks)
        } catch (ex: IllegalArgumentException) {
            emitCard(
                source,
                listOf(
                    VelocityCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
                    VelocityCardFormatter.error("Invalid arguments: ${ex.message}"),
                    VelocityCardFormatter.render("  <$s>Usage:</$s> <$w>/chromoly bench rays [raysPerTick] [ticks]</$w>"),
                ),
            )
            return
        }

        val totalTests = config.raysPerTick.toLong() * config.ticks.toLong() * ProtocolConstants.AABB_SCENE_COUNT.toLong()
        val batches = (0 until config.ticks).map { RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, it) }
        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(config, batches, gcBeforePhase = benchCfg.gcBeforePhase)
        val rustStats = try {
            RaycastBenchmarkRunner.runRustBenchmark(
                config = config,
                batches = batches,
                service = service,
                gcBeforePhase = benchCfg.gcBeforePhase,
                accessWrapper = { block -> engine.withSpscAccess(block) },
            )
        } catch (t: Throwable) {
            emitCard(
                source,
                buildList {
                    add(VelocityCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"))
                    addAll(VelocityCardFormatter.benchmarkLines(jvmStats, VelocityCardFormatter.SLATE_HEADER, false))
                    add(VelocityCardFormatter.error("Chromoly Rust failed: ${t.message ?: t::class.simpleName}"))
                },
            )
            return
        }

        val rustWinsMain = rustStats.avgMainMs < jvmStats.avgMainMs
        val mainSpeedup = if (rustStats.avgMainMs > 0.0) jvmStats.avgMainMs / rustStats.avgMainMs else 0.0
        val rtSpeedup = if (rustStats.avgRoundTripMs > 0.0) jvmStats.avgRoundTripMs / rustStats.avgRoundTripMs else 0.0
        val parityExact = jvmStats.hits == rustStats.hits && jvmStats.misses == rustStats.misses

        val lines = mutableListOf<Component>(
            VelocityCardFormatter.header(prefix(), "Chromoly Benchmark · Rays"),
            VelocityCardFormatter.render(
                "  <$s>Workload:</$s> <$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s>" +
                    " <$d>·</$d> <$w>${ProtocolConstants.AABB_SCENE_COUNT}</$w> <$s>static AABBs (${"%.1f".format(totalTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )
        if (config.raysPerTick > EntityBenchmarkConfig.HEAVY_RAYS_THRESHOLD || config.ticks > EntityBenchmarkConfig.HEAVY_TICKS_THRESHOLD) {
            lines.add(VelocityCardFormatter.warn("Note: large benchmark counts may briefly spike proxy command latency."))
        }
        lines.addAll(VelocityCardFormatter.benchmarkLines(jvmStats, VelocityCardFormatter.SLATE_HEADER, false))
        lines.addAll(VelocityCardFormatter.benchmarkLines(rustStats, if (rustWinsMain) e else w, true))
        lines.add(VelocityCardFormatter.render("  <$s><b>Summary</b></$s>"))
        lines.add(
            VelocityCardFormatter.render(
                "    <$s>Speedup:</$s> <${if (rustWinsMain) e else warn}><b>${"%.2f".format(mainSpeedup)}×</b></${if (rustWinsMain) e else warn}> <$s>main-thread</$s>" +
                    " <$d>·</$d> <${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}><b>${"%.2f".format(rtSpeedup)}×</b></${if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w}> <$s>round-trip</$s>",
            ),
        )
        lines.add(
            VelocityCardFormatter.render(
                "    <$s>Hit parity:</$s> " +
                    if (parityExact) {
                        "<$e>Exact</$e> <$s>(${rustStats.hits} hits · ${rustStats.misses} misses)</$s>"
                    } else {
                        "<$warn>Mismatch</$warn> <$s>(jvm=${jvmStats.hits} vs rust=${rustStats.hits})</$s>"
                    },
            ),
        )
        emitCard(source, lines)
    }

    private fun emitCard(source: CommandSource, lines: List<Component>) {
        for (line in lines) {
            source.sendMessage(line)
            if (source !is ConsoleCommandSource) {
                logger.info(plain.serialize(line))
            }
        }
    }

    companion object {
        const val PERM_WILDCARD: String = "chromoly.*"
        const val PERM_STATUS: String = "chromoly.status"
        const val PERM_BENCH: String = "chromoly.bench"
        const val PERM_RELOAD: String = "chromoly.reload"

        fun hasAnyPermission(source: CommandSource): Boolean =
            source.hasPermission(PERM_WILDCARD) ||
                source.hasPermission(PERM_STATUS) ||
                source.hasPermission(PERM_BENCH) ||
                source.hasPermission(PERM_RELOAD)
    }
}
