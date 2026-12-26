package dev.chromoly.paper

import dev.chromoly.core.compute.BenchmarkStats
import dev.chromoly.core.compute.EntityBenchmarkStats
import dev.chromoly.core.lifecycle.ChromolyStatusSnapshot
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage

/**
 * Spark-inspired Adventure/MiniMessage card renderer strictly for Paper (`dev.chromoly.paper`).
 */
internal object PaperCardFormatter {
    val mm: MiniMessage = MiniMessage.miniMessage()

    const val SLATE_HEADER: String = "#cbd5e1"
    const val SLATE: String = "#94a3b8"
    const val DIM: String = "#64748b"
    const val WHITE: String = "#f8fafc"
    const val EMERALD: String = "#6ee7b7"
    const val AMBER: String = "#fcd34d"
    const val RED: String = "#f87171"

    fun render(template: String): Component = mm.deserialize(template)

    fun header(prefix: String, title: String): Component =
        render("$prefix <$WHITE><b>$title</b></$WHITE>")

    fun field(label: String, value: String, valueColor: String = WHITE, indent: String = "  "): Component =
        render("$indent<$SLATE>$label:</$SLATE> <$valueColor>$value</$valueColor>")

    fun warn(text: String, indent: String = "  "): Component =
        render("$indent<$AMBER>$text</$AMBER>")

    fun error(text: String, indent: String = "  "): Component =
        render("$indent<$RED>$text</$RED>")

    fun statusLines(prefix: String, snap: ChromolyStatusSnapshot): List<Component> {
        val accessText = if (snap.nativeAccessEnabled) {
            "<$EMERALD>Enabled</$EMERALD>"
        } else {
            "<$AMBER>Disabled</$AMBER> <$SLATE>(pass --enable-native-access=ALL-UNNAMED)</$SLATE>"
        }
        if (!snap.active) {
            return listOf(
                header(prefix, "Chromoly Status"),
                field("State", "Inactive (native bridge not started)", AMBER),
                render("  <$SLATE>Native access:</$SLATE> $accessText"),
            )
        }

        val rings = snap.rings
        val resident = snap.resident
        val mb = 1024.0 * 1024.0
        val slabColor = if (snap.slabFreePartitions == 0) AMBER else WHITE
        val lines = mutableListOf(
            header(prefix, "Chromoly Status"),
            field("State", "Active (Paper)", EMERALD),
            field("Epoch", "${snap.epoch}", WHITE),
            render(
                "  <$SLATE>Batches:</$SLATE> <$WHITE>${snap.completedBatches}</$WHITE> <$SLATE>done</$SLATE>" +
                    " <$DIM>·</$DIM> <$WHITE>${snap.pendingBatches}</$WHITE> <$SLATE>pending</$SLATE>" +
                    " <$DIM>·</$DIM> <$WHITE>${snap.droppedStaleFrames}</$WHITE> <$SLATE>stale dropped</$SLATE>",
            ),
        )
        if (rings != null) {
            val dropNote = if (rings.fullRingDrops > 0L) {
                " <$DIM>·</$DIM> <$AMBER>${rings.fullRingDrops}</$AMBER> <$SLATE>full drops</$SLATE>"
            } else {
                ""
            }
            lines.add(
                render(
                    "  <$SLATE>Cmd ring:</$SLATE> <${utilColor(rings.cmdUtilizationPct)}>${"%.1f".format(rings.cmdUtilizationPct)}%</${utilColor(rings.cmdUtilizationPct)}>" +
                        " <$SLATE>(${rings.cmdUsed}/${rings.cmdCapacity} · peak ${"%.1f".format(rings.cmdPeakPct)}% · ${snap.ringSizeMb} MB)</$SLATE>$dropNote",
                ),
            )
            lines.add(
                render(
                    "  <$SLATE>Verdict ring:</$SLATE> <${utilColor(rings.cplUtilizationPct)}>${"%.1f".format(rings.cplUtilizationPct)}%</${utilColor(rings.cplUtilizationPct)}>" +
                        " <$SLATE>(${rings.cplUsed}/${rings.cplCapacity} · peak ${"%.1f".format(rings.cplPeakPct)}% · ${snap.ringSizeMb} MB)</$SLATE>",
                ),
            )
        }
        if (resident != null) {
            val rejectNote = if (resident.rejectedAllocs > 0L) {
                " <$DIM>·</$DIM> <$AMBER>${resident.rejectedAllocs}</$AMBER> <$SLATE>cap rejects</$SLATE>"
            } else {
                ""
            }
            lines.add(
                render(
                    "  <$SLATE>Resident RAM:</$SLATE> <${utilColor(resident.utilizationPct)}>${"%.2f".format(resident.usedBytes / mb)}</${utilColor(resident.utilizationPct)}>" +
                        "<$SLATE>/${"%.0f".format(resident.capBytes / mb)} MB (peak ${"%.2f".format(resident.peakBytes / mb)} MB)</$SLATE>$rejectNote",
                ),
            )
        }
        lines.add(
            render(
                "  <$SLATE>Slab:</$SLATE> <$slabColor>${snap.slabFreePartitions}/${snap.slabTotalPartitions}</$slabColor>" +
                    " <$SLATE>partitions free (${snap.slabSizeMb} MB)</$SLATE>" +
                    " <$DIM>·</$DIM> <$SLATE>shutdown timeout</$SLATE> <$WHITE>${snap.shutdownTimeoutMs} ms</$WHITE>",
            ),
        )
        lines.add(render("  <$SLATE>Native access:</$SLATE> $accessText"))
        return lines
    }

    fun benchmarkLines(stats: BenchmarkStats, highlightColor: String, includeSeparateRoundTrip: Boolean): List<Component> {
        val heapMb = stats.heapDeltaBytes / BenchmarkStats.BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val lines = ArrayList<Component>(4)
        lines.add(render("  <$highlightColor><b>${stats.label}</b></$highlightColor>"))
        lines.add(
            render(
                "    <$SLATE>Main-thread:</$SLATE> <$WHITE>${"%.3f".format(stats.avgMainMs)} ms</$WHITE> <${budgetColor(stats.avgMainBudgetPct)}>(${"%.1f".format(stats.avgMainBudgetPct)}% of 50 ms)</${budgetColor(stats.avgMainBudgetPct)}>" +
                    " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.p99MainMs)} ms</$WHITE> <$SLATE>p99</$SLATE> <${budgetColor(stats.p99MainBudgetPct)}>(${"%.1f".format(stats.p99MainBudgetPct)}%)</${budgetColor(stats.p99MainBudgetPct)}>",
            ),
        )
        if (includeSeparateRoundTrip) {
            lines.add(
                render(
                    "    <$SLATE>Round-trip:</$SLATE> <$WHITE>${"%.3f".format(stats.avgRoundTripMs)} ms</$WHITE> <${budgetColor(stats.avgRoundTripBudgetPct)}>(${"%.1f".format(stats.avgRoundTripBudgetPct)}% of 50 ms)</${budgetColor(stats.avgRoundTripBudgetPct)}>" +
                        " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.p99RoundTripMs)} ms</$WHITE> <$SLATE>p99</$SLATE> <${budgetColor(stats.p99RoundTripBudgetPct)}>(${"%.1f".format(stats.p99RoundTripBudgetPct)}%)</${budgetColor(stats.p99RoundTripBudgetPct)}>",
                ),
            )
        }
        lines.add(
            render(
                "    <$SLATE>Memory:</$SLATE> <$WHITE>${sign}${"%.2f".format(heapMb)} MB</$WHITE> <$SLATE>net</$SLATE>" +
                    " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.allocMbPerTick)} MB/tick</$WHITE> <$SLATE>(${"%.2f".format(stats.allocMbPerSec)} MB/s)</$SLATE>",
            ),
        )
        return lines
    }

    fun entityBenchmarkLines(
        stats: EntityBenchmarkStats,
        highlightColor: String,
        includeSeparateRoundTrip: Boolean,
    ): List<Component> {
        val heapMb = stats.heapDeltaBytes / BenchmarkStats.BYTES_PER_MB
        val sign = if (heapMb >= 0.0) "+" else ""
        val lines = ArrayList<Component>(5)
        lines.add(render("  <$highlightColor><b>${stats.label}</b></$highlightColor>"))
        lines.add(
            render(
                "    <$SLATE>Snapshot/pack:</$SLATE> <$WHITE>${"%.3f".format(stats.avgSnapshotMs)} ms</$WHITE> <$SLATE>avg</$SLATE>" +
                    " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.p99SnapshotMs)} ms</$WHITE> <$SLATE>p99</$SLATE>",
            ),
        )
        lines.add(
            render(
                "    <$SLATE>Main-thread:</$SLATE> <$WHITE>${"%.3f".format(stats.avgMainMs)} ms</$WHITE> <${budgetColor(stats.avgMainBudgetPct)}>(${"%.1f".format(stats.avgMainBudgetPct)}% of 50 ms)</${budgetColor(stats.avgMainBudgetPct)}>" +
                    " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.p99MainMs)} ms</$WHITE> <$SLATE>p99</$SLATE> <${budgetColor(stats.p99MainBudgetPct)}>(${"%.1f".format(stats.p99MainBudgetPct)}%)</${budgetColor(stats.p99MainBudgetPct)}>",
            ),
        )
        if (includeSeparateRoundTrip) {
            lines.add(
                render(
                    "    <$SLATE>Round-trip:</$SLATE> <$WHITE>${"%.3f".format(stats.avgRoundTripMs)} ms</$WHITE> <${budgetColor(stats.avgRoundTripBudgetPct)}>(${"%.1f".format(stats.avgRoundTripBudgetPct)}% of 50 ms)</${budgetColor(stats.avgRoundTripBudgetPct)}>" +
                        " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.p99RoundTripMs)} ms</$WHITE> <$SLATE>p99</$SLATE> <${budgetColor(stats.p99RoundTripBudgetPct)}>(${"%.1f".format(stats.p99RoundTripBudgetPct)}%)</${budgetColor(stats.p99RoundTripBudgetPct)}>",
                ),
            )
        }
        lines.add(
            render(
                "    <$SLATE>Memory:</$SLATE> <$WHITE>${sign}${"%.2f".format(heapMb)} MB</$WHITE> <$SLATE>net</$SLATE>" +
                    " <$DIM>·</$DIM> <$WHITE>${"%.3f".format(stats.allocMbPerTick)} MB/tick</$WHITE> <$SLATE>(${"%.2f".format(stats.allocMbPerSec)} MB/s)</$SLATE>",
            ),
        )
        return lines
    }

    private fun budgetColor(pct: Double): String = when {
        pct < 25.0 -> EMERALD
        pct < 80.0 -> WHITE
        else -> AMBER
    }

    private fun utilColor(pct: Double): String = when {
        pct < 50.0 -> EMERALD
        pct < 80.0 -> WHITE
        else -> AMBER
    }
}
