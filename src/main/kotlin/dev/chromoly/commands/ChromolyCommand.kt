package dev.chromoly.commands

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import dev.chromoly.compute.ChromolyRuntime
import dev.chromoly.compute.RaycastService
import dev.chromoly.ffi.NativeAccessCheck
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import org.bukkit.command.CommandSender
import java.util.logging.Logger

/**
 * Paper 1.21+ Brigadier command tree for `/chromoly` (permission: `chromoly.admin`).
 *
 * Subcommands:
 * - `/chromoly status`
 * - `/chromoly bench [raysPerTick] [ticks]` (defaults: `4096` rays/tick, `100` ticks)
 */
class ChromolyCommand(
    private val runtimeProvider: () -> ChromolyRuntime?,
    private val raycastProvider: () -> RaycastService?,
    private val logger: Logger,
) {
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
                                handleBench(
                                    ctx.source.sender,
                                    rays,
                                    BenchmarkConfig.DEFAULT_TICKS,
                                )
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
        if (rt == null) {
            emit(sender, "Chromoly status: INACTIVE | nativeAccess=$nativeAccess")
            return
        }
        emit(
            sender,
            "Chromoly status: ACTIVE | epoch=${rt.epochTracker.current()} | " +
                "completed=${rt.completedBatches()} | pending=${rt.pendingCount()} | " +
                "droppedStale=${rt.droppedStaleFrames()} | slabFree=${rt.slab.availableSlots()} | " +
                "nativeAccess=$nativeAccess",
        )
    }

    private fun handleBench(sender: CommandSender, raysPerTick: Int, ticks: Int) {
        val service = raycastProvider()
        val rt = runtimeProvider()
        if (service == null || rt == null) {
            emit(sender, "Chromoly native runtime is inactive; benchmark aborted.")
            return
        }

        val config = try {
            BenchmarkConfig.validate(raysPerTick, ticks)
        } catch (ex: IllegalArgumentException) {
            emit(sender, "Invalid benchmark arguments: ${ex.message}")
            return
        }

        val totalRays = config.raysPerTick.toLong() * config.ticks.toLong()
        emit(
            sender,
            "=== Chromoly Benchmark (${config.raysPerTick} rays/tick x ${config.ticks} ticks = $totalRays rays) ===",
        )

        val batches = (0 until config.ticks).map { tick ->
            RaycastBenchmarkRunner.buildRayBatch(config.raysPerTick, tick)
        }

        val jvmStats = RaycastBenchmarkRunner.runJvmBaseline(config, batches)
        val rustStats = try {
            RaycastBenchmarkRunner.runRustBenchmark(config, batches, service)
        } catch (t: Throwable) {
            emit(sender, jvmStats.formatLine())
            emit(sender, "[Chromoly Rust] FAILED: ${t.message ?: t::class.simpleName}")
            return
        }

        val speedup = if (rustStats.avgTickMs > 0.0) jvmStats.avgTickMs / rustStats.avgTickMs else 0.0
        emit(sender, jvmStats.formatLine())
        emit(sender, rustStats.formatLine())
        emit(sender, "Speedup (avg tick): ${"%.2f".format(speedup)}x | epoch=${rt.epochTracker.current()}")
    }

    private fun emit(sender: CommandSender, message: String) {
        sender.sendPlainMessage(message)
        logger.info(message)
    }

    companion object {
        const val PERMISSION: String = "chromoly.admin"
    }
}
