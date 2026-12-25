package dev.chromoly.commands

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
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
 * Paper 1.21+ Brigadier command tree for `/chromoly` (permission: `chromoly.admin`).
 *
 * Output uses clean Adventure/MiniMessage colors (soft cyan headers, muted slate labels,
 * mint/emerald for Chromoly wins, warm amber for warnings/timeouts, crisp white values).
 */
class ChromolyCommand(
    private val runtimeProvider: () -> ChromolyRuntime?,
    private val raycastProvider: () -> RaycastService?,
    private val logger: Logger,
) {
    private val plain = PlainTextComponentSerializer.plainText()

    fun buildLiteral(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("chromoly")
            .requires { it.sender.hasPermission(PERMISSION) }
            .executes { ctx ->
                handleStatus(ctx.source.sender)
                Command.SINGLE_SUCCESS
            }
            .then(
                Commands.literal("status")
                    .executes { ctx ->
                        handleStatus(ctx.source.sender)
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("bench")
                    .executes { ctx ->
                        handleBench(
                            ctx.source.sender,
                            BenchmarkConfig.DEFAULT_RAYS_PER_TICK,
                            BenchmarkConfig.DEFAULT_TICKS,
                        )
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
                                handleBench(ctx.source.sender, rays, BenchmarkConfig.DEFAULT_TICKS)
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

    private fun handleStatus(sender: CommandSender) {
        val rt = runtimeProvider()
        val nativeAccess = NativeAccessCheck.isEnabled(ChromolyCommand::class.java)
        val a = ChromolyPalette.AQUA
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        val accessColor = if (nativeAccess) ChromolyPalette.EMERALD else ChromolyPalette.AMBER

        if (rt == null) {
            emit(
                sender,
                ChromolyPalette.render(
                    "<$a><b>Chromoly</b></$a> <$d>│</$d> <${ChromolyPalette.AMBER}>INACTIVE</${ChromolyPalette.AMBER}> " +
                        "<$d>│</$d> <$s>nativeAccess</$s> <$accessColor>$nativeAccess</$accessColor>",
                ),
            )
            return
        }

        emit(
            sender,
            ChromolyPalette.render(
                "<$a><b>Chromoly</b></$a> <$d>│</$d> <${ChromolyPalette.EMERALD}>ACTIVE</${ChromolyPalette.EMERALD}> " +
                    "<$d>│</$d> <$s>epoch</$s> <$w>${rt.epochTracker.current()}</$w> " +
                    "<$d>│</$d> <$s>done</$s> <$w>${rt.completedBatches()}</$w> " +
                    "<$d>│</$d> <$s>pending</$s> <$w>${rt.pendingCount()}</$w> " +
                    "<$d>│</$d> <$s>stale</$s> <$w>${rt.droppedStaleFrames()}</$w> " +
                    "<$d>│</$d> <$s>slabFree</$s> <$w>${rt.slab.availableSlots()}</$w> " +
                    "<$d>│</$d> <$s>nativeAccess</$s> <$accessColor>$nativeAccess</$accessColor>",
            ),
        )
    }

    private fun handleBench(sender: CommandSender, raysPerTick: Int, ticks: Int) {
        val service = raycastProvider()
        val rt = runtimeProvider()
        val a = ChromolyPalette.AQUA
        val s = ChromolyPalette.SLATE
        val d = ChromolyPalette.DIM
        val w = ChromolyPalette.WHITE
        val e = ChromolyPalette.EMERALD
        val warn = ChromolyPalette.AMBER

        if (service == null || rt == null) {
            emit(
                sender,
                ChromolyPalette.render("<$warn>Chromoly native runtime is inactive; benchmark aborted.</$warn>"),
            )
            return
        }

        val config = try {
            BenchmarkConfig.validate(raysPerTick, ticks)
        } catch (ex: IllegalArgumentException) {
            emit(
                sender,
                ChromolyPalette.render("<$warn>Invalid benchmark arguments: ${ex.message}</$warn>"),
            )
            return
        }

        val totalRays = config.raysPerTick.toLong() * config.ticks.toLong()
        val totalTests = totalRays * ProtocolConstants.AABB_SCENE_COUNT.toLong()
        emit(
            sender,
            ChromolyPalette.render(
                "<$a><b>━━ Chromoly Benchmark</b></$a> <$d>│</$d> " +
                    "<$w>${config.raysPerTick}</$w> <$s>rays/tick ×</$s> <$w>${config.ticks}</$w> <$s>ticks</$s> " +
                    "<$d>│</$d> <$w>${ProtocolConstants.AABB_SCENE_COUNT}</$w> <$s>AABBs/ray</$s> " +
                    "<$s>(${"%.1f".format(totalTests / 1_000_000.0)}M slab tests)</$s>",
            ),
        )

        val batches = (0 until config.ticks).map { tick ->
            RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, tick)
        }

        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(config, batches)
        val rustStats = try {
            RaycastBenchmarkRunner.runRustBenchmark(config, batches, service)
        } catch (t: Throwable) {
            emit(sender, jvmStats.toComponent(SLATE_HEADER))
            emit(
                sender,
                ChromolyPalette.render("<$warn><b>Chromoly Rust</b> failed: ${t.message ?: t::class.simpleName}</$warn>"),
            )
            return
        }

        val rustWinsMain = rustStats.avgMainMs < jvmStats.avgMainMs
        val mainSpeedup = if (rustStats.avgMainMs > 0.0) jvmStats.avgMainMs / rustStats.avgMainMs else 0.0
        val rtSpeedup = if (rustStats.avgRoundTripMs > 0.0) jvmStats.avgRoundTripMs / rustStats.avgRoundTripMs else 0.0
        val speedupColor = if (rustWinsMain) e else warn
        val rtColor = if (rustStats.avgRoundTripMs < jvmStats.avgRoundTripMs) e else w
        val rustLabelColor = if (rustWinsMain) e else w

        emit(sender, jvmStats.toComponent(SLATE_HEADER))
        emit(sender, rustStats.toComponent(rustLabelColor))
        emit(
            sender,
            ChromolyPalette.render(
                "<$s>Result</$s> <$d>│</$d> <$s>main speedup</$s> <$speedupColor><b>${"%.2f".format(mainSpeedup)}×</b></$speedupColor> " +
                    "<$d>│</$d> <$s>rt speedup</$s> <$rtColor><b>${"%.2f".format(rtSpeedup)}×</b></$rtColor> " +
                    "<$d>│</$d> <$s>parity</$s> " +
                    if (jvmStats.hits == rustStats.hits && jvmStats.misses == rustStats.misses) {
                        "<$e>EXACT</$e>"
                    } else {
                        "<$warn>MISMATCH (${jvmStats.hits} vs ${rustStats.hits})</$warn>"
                    } +
                    " <$d>│</$d> <$s>epoch</$s> <$w>${rt.epochTracker.current()}</$w>",
            ),
        )
    }

    private fun emit(sender: CommandSender, component: Component) {
        sender.sendMessage(component)
        if (sender !is ConsoleCommandSender) {
            logger.info(plain.serialize(component))
        }
    }

    companion object {
        const val PERMISSION: String = "chromoly.admin"
        private const val SLATE_HEADER: String = "#cbd5e1"
    }
}
