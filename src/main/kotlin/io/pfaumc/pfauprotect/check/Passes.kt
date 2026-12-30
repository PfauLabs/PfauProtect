package io.pfaumc.pfauprotect.check

import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.SweepReport
import io.pfaumc.pfauprotect.storage.Walk
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

private const val SWEEP_ENTRIES = 2000
private const val SWEEP_GAPS_LOGGED = 5
private const val PLANE_POSTINGS = 2000

private const val ROUND_LIMIT_EN = "  stopped on the round limit; run it again to cover the rest."
private const val ROUND_LIMIT_RU = "  остановлено на пределе раундов; запусти ещё раз, чтобы пройти остальное."

// A line in English and in Russian, said as `report(en, ru)`: the caller picks the one it needs. Phrase is not
// used because check/ may not depend on the root package.
private typealias Report = (en: String, ru: String) -> Unit

private typealias Line = Pair<String, String>

// What the rounds of one pass add up to.
private class LedgerTotals(reports: List<SweepReport>) {
    val checked = reports.sumOf { it.checked }
    val unreadable = reports.sumOf { it.unreadable }
    val gaps = reports.flatMap { it.gaps }
    val reachedEnd = reports.last().reachedEnd

    // Rows this build cannot decode are not rows without gaps. Left unsaid, a ledger that has
    // become unreadable would keep reporting clean passes.
    val found = gaps.isNotEmpty() || unreadable > 0

    val cameRound = reachedEnd && checked > 0
}

private class PlaneTotals(reports: List<PlaneReport>) {
    val checked = reports.sumOf { it.checked }
    val unrecorded = reports.sumOf { it.unrecorded }
    val settling = reports.sumOf { it.settling }
    val unreadable = reports.sumOf { it.unreadable }
    val overdrawn = reports.flatMap { it.overdrawn }
    val gaps = reports.flatMap { it.gaps }
    val reachedEnd = reports.last().reachedEnd

    // Positions this build cannot read are not positions that agree, and overdrawn ones (the item plane
    // took items out of a position it was never told held any) are as much a hole as a gap.
    val found = gaps.isNotEmpty() || unreadable > 0 || overdrawn.isNotEmpty()

    // A last page of nothing but positions too fresh to judge is still the end of the cycle; a
    // busy piston clock keeps its own positions fresh for ever, and staying quiet then read as a
    // cursor that never came round.
    val cameRound = reachedEnd && (checked > 0 || unrecorded > 0 || settling > 0)
}

/** The self-checks over the ledger and over the two planes; the lines go to a sender and, in English, to the log. */
internal class Passes(
    private val ledger: RocksItemLog,
    private val planes: PlaneSync,
    private val logger: Logger,
    private val worldName: (UUID) -> String,
    private val placeOf: (WorldBlock, Boolean) -> String,
) {
    // An overdrawn position shows up on every pass until new rows change its sums, so the periodic pass
    // names each overdraft once a start: what it names after the first cycle is news.
    private val overdraftsNamed: MutableSet<Overdraft> = ConcurrentHashMap.newKeySet()

    // Of a pass run by hand: from the first row on, and after the round limit from where the last one stopped. One at a time,
    // or each of two would skip what the other read and call it checked.
    private val ledgerWalk = Walk()
    private val planeWalk = Walk()

    // What was settling as the other went by is behind that one.
    private val recentWalk = Walk()

    fun logLedgerPass() = logPass { checkLedger(1, it) }

    fun logPlanePass() = logPass { checkPlanes(1, false, it) }

    // A periodic pass that found something is a warning; a clean one is only the news that it came round.
    private fun logPass(pass: (Report) -> Boolean) {
        val lines = ArrayList<String>()
        val level = if (pass { en, _ -> lines += en }) Level.WARNING else Level.INFO
        for (line in lines) logger.log(level, line)
    }

    // A gap means one end of a movement was written and the other was not, which is a hole in the
    // capture rather than anything a player did. The periodic pass is one round, reported as it is found
    // rather than once the ledger is already being read in anger; /pp verify runs rounds to the end.
    // [hide]: the one reading may not see coordinates, and a ledger gap names its holders by them.
    fun checkLedger(rounds: Int, report: (String, String) -> Unit, hide: Boolean = false): Boolean {
        val whole = rounds > 1
        val totals = LedgerTotals(
            inRounds(rounds, { it.reachedEnd }, ledgerWalk.takeIf { whole }) { ledger.sweep(SWEEP_ENTRIES, it) },
        )
        if (!whole && !totals.found && !totals.cameRound) return false
        report(
            "Transaction invariant: ${totals.checked} entries, ${totals.gaps.size} gaps, ${totals.unreadable} unreadable.",
            "Инвариант транзакций: записей ${totals.checked}, разрывов ${totals.gaps.size}, нечитаемых ${totals.unreadable}.",
        )
        // One line for a hidden reader, not a line per gap that says nothing; the gaps themselves go to the log.
        if (hide && totals.gaps.isNotEmpty()) {
            report("  ${totals.gaps.size} gaps, see the server log", "  разрывов: ${totals.gaps.size}, смотри лог сервера")
        }
        val gapsTo: Report = if (hide) { en, _ -> logger.warning(en) } else report
        reportAll(totals.gaps, gapsTo) { "  gap: $it" to "  разрыв: $it" }
        if (whole && !totals.reachedEnd) report(ROUND_LIMIT_EN, ROUND_LIMIT_RU)
        return totals.found
    }

    // A position where the two planes disagree is a change that reached one of them and not the other,
    // which from inside either plane on its own reads as perfectly consistent.
    fun checkPlanes(rounds: Int, judgeRecent: Boolean, report: (String, String) -> Unit, hide: Boolean = false): Boolean {
        // Reading as though a settle window's worth of time had already passed is what lets a position
        // touched a moment ago be judged at all.
        val ahead = if (judgeRecent) SETTLE_MILLIS else 0
        val whole = rounds > 1
        val totals = PlaneTotals(
            inRounds(rounds, { it.reachedEnd }, (if (judgeRecent) recentWalk else planeWalk).takeIf { whole }) {
                planes.pass(PLANE_POSTINGS, System.currentTimeMillis() + ahead, it)
            },
        )
        if (!whole && !totals.found && !totals.cameRound) return false
        reportPlaneTotals(totals, report)
        reportAll(totals.gaps, report) { gapLine(it, hide) }
        if (whole) {
            reportAll(totals.overdrawn, report) { overdraftLine(it, hide) }
        } else {
            reportNewOverdrafts(totals.overdrawn, report, hide)
        }
        if (whole && totals.settling > 0 && !judgeRecent) {
            report(
                "  ${totals.settling} positions were touched too recently; 'verify recent' judges them too.",
                "  позиций, тронутых слишком недавно: ${totals.settling}; их проверяет и 'verify recent'.",
            )
        }
        if (whole && !totals.reachedEnd) report(ROUND_LIMIT_EN, ROUND_LIMIT_RU)
        return totals.found
    }

    private fun reportPlaneTotals(totals: PlaneTotals, report: Report) = with(totals) {
        report(
            "Two planes: $checked positions compared, ${gaps.size} gaps, ${overdrawn.size} overdrawn, " +
                "$unrecorded the block plane never recorded, $settling too recent to judge, " +
                "$unreadable unreadable.",
            "Две плоскости: сравнено позиций $checked, разрывов ${gaps.size}, перерасходов ${overdrawn.size}, " +
                "не записано плоскостью блоков $unrecorded, слишком свежих $settling, нечитаемых $unreadable.",
        )
    }

    // A single round is the periodic pass, which names each position once rather than every pass. A few a pass,
    // so a start facing many still names every one without flooding the log.
    private fun reportNewOverdrafts(overdrawn: List<Overdraft>, report: Report, hide: Boolean) {
        for (fresh in overdrawn.filter { it !in overdraftsNamed }.take(SWEEP_GAPS_LOGGED)) {
            overdraftsNamed += fresh
            val (en, ru) = overdraftLine(fresh, hide)
            report(en, ru)
        }
    }

    private fun gapLine(gap: PlaneGap, hide: Boolean): Line {
        val world = worldName(gap.at.world)
        val spot = placeOf(gap.at, hide)
        return "  gap in $world at $spot: ${gap.standing} stands there, " +
            "the item plane holds ${gap.fact} confirmed and ${gap.inferred} inferred" to
            "  разрыв в $world на $spot: стоит ${gap.standing}, " +
            "в плоскости предметов подтверждённых ${gap.fact} и выведенных ${gap.inferred}"
    }

    private fun overdraftLine(overdraft: Overdraft, hide: Boolean): Line {
        val world = worldName(overdraft.at.world)
        val spot = placeOf(overdraft.at, hide)
        return "  overdrawn in $world at $spot: the item plane holds ${overdraft.fact} confirmed and ${overdraft.inferred} inferred" to
            "  перерасход в $world на $spot: в плоскости предметов подтверждённых ${overdraft.fact} и выведенных ${overdraft.inferred}"
    }

    private inline fun <R> inRounds(rounds: Int, reachedEnd: (R) -> Boolean, walk: Walk?, round: (Walk?) -> R): List<R> =
        synchronized(walk ?: Any()) { buildList { do add(round(walk)) while (size < rounds && !reachedEnd(last())) } }

    private inline fun <T> reportAll(items: List<T>, report: Report, line: (T) -> Line) {
        for (item in items.take(SWEEP_GAPS_LOGGED)) {
            val (en, ru) = line(item)
            report(en, ru)
        }
        if (items.size > SWEEP_GAPS_LOGGED) {
            val more = items.size - SWEEP_GAPS_LOGGED
            report("  ... and $more more", "  ... и ещё $more")
        }
    }
}
