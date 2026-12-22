package io.pfaumc.pfauprotect.check

import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

private const val SWEEP_ENTRIES = 2000
private const val SWEEP_GAPS_LOGGED = 5
private const val PLANE_POSTINGS = 2000

private const val ROUND_LIMIT_EN = "  stopped on the round limit; run it again to cover the rest."
private const val ROUND_LIMIT_RU = "  остановлено на пределе раундов; запусти ещё раз, чтобы пройти остальное."

/**
 * The self-checks over the ledger and over the two planes. A line is said as an English and a Russian text, and the
 * caller picks the one it needs: the lines go to a sender in their language and to the server log in English. They
 * carry no Phrase because check/ may not depend on the root package.
 */
internal class SelfChecks(
    private val ledger: RocksItemLog,
    private val planes: PlaneSync,
    private val logger: Logger,
    private val worldName: (UUID) -> String,
    private val placeOf: (WorldBlock, Boolean) -> String,
) {
    // An overdrawn position shows up on every pass until new rows change its sums, so the periodic pass
    // names each overdraft once a start: what it names after the first cycle is news.
    private val overdraftsNamed: MutableSet<Overdraft> = ConcurrentHashMap.newKeySet()

    fun logLedgerPass() = logPass { checkLedger(1, it) }

    fun logPlanePass() = logPass { checkPlanes(1, false, it) }

    // A periodic pass that found something is a warning; a clean one is only the news that it came round.
    private fun logPass(pass: ((String, String) -> Unit) -> Boolean) {
        val lines = ArrayList<String>()
        val level = if (pass { en, _ -> lines += en }) Level.WARNING else Level.INFO
        for (line in lines) logger.log(level, line)
    }

    // A gap means one end of a movement was written and the other was not, which is a hole in the
    // capture rather than anything a player did. The periodic pass is one round, reported as it is found
    // rather than once the ledger is already being read in anger; /pp verify runs rounds to the end.
    // [hide]: the one reading may not see coordinates, and a ledger gap names its holders by them.
    fun checkLedger(rounds: Int, report: (String, String) -> Unit, hide: Boolean = false): Boolean {
        val reports = inRounds(rounds, { it.reachedEnd }) { ledger.sweep(SWEEP_ENTRIES) }
        val checked = reports.sumOf { it.checked }
        val unreadable = reports.sumOf { it.unreadable }
        val gaps = reports.flatMap { it.gaps }
        val reachedEnd = reports.last().reachedEnd
        // Rows this build cannot decode are not rows without gaps. Left unsaid, a ledger that has
        // become unreadable would keep reporting clean passes.
        val found = gaps.isNotEmpty() || unreadable > 0
        val whole = rounds > 1
        if (!whole && !found && !(reachedEnd && checked > 0)) return false
        report(
            "Transaction invariant: $checked entries, ${gaps.size} gaps, $unreadable unreadable.",
            "Инвариант транзакций: записей $checked, разрывов ${gaps.size}, нечитаемых $unreadable.",
        )
        // One line for a hidden reader, not a line per gap that says nothing; the gaps themselves go to the log.
        if (hide && gaps.isNotEmpty()) {
            report("  ${gaps.size} gaps, see the server log", "  разрывов: ${gaps.size}, смотри лог сервера")
        }
        sayGaps(gaps, if (hide) { en: String, _: String -> logger.warning(en) } else report) { "  gap: $it" to "  разрыв: $it" }
        if (whole && !reachedEnd) report(ROUND_LIMIT_EN, ROUND_LIMIT_RU)
        return found
    }

    // A position where the two planes disagree is a change that reached one of them and not the other,
    // which from inside either plane on its own reads as perfectly consistent.
    fun checkPlanes(rounds: Int, judgeRecent: Boolean, report: (String, String) -> Unit, hide: Boolean = false): Boolean {
        // Reading as though a settle window's worth of time had already passed is what lets a position
        // touched a moment ago be judged at all.
        val now = System.currentTimeMillis() + if (judgeRecent) SETTLE_MILLIS else 0
        val reports = inRounds(rounds, { it.reachedEnd }) { planes.pass(PLANE_POSTINGS, now) }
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
        val whole = rounds > 1
        // A last page of nothing but positions too fresh to judge is still the end of the cycle; a
        // busy piston clock keeps its own positions fresh for ever, and staying quiet then read as a
        // cursor that never came round.
        if (!whole && !found && !(reachedEnd && (checked > 0 || unrecorded > 0 || settling > 0))) return false
        report(
            "Two planes: $checked positions compared, ${gaps.size} gaps, ${overdrawn.size} overdrawn, " +
                "$unrecorded the block plane never recorded, $settling too recent to judge, " +
                "$unreadable unreadable.",
            "Две плоскости: сравнено позиций $checked, разрывов ${gaps.size}, перерасходов ${overdrawn.size}, " +
                "не записано плоскостью блоков $unrecorded, слишком свежих $settling, нечитаемых $unreadable.",
        )
        fun world(at: WorldBlock) = worldName(at.world)
        fun spot(at: WorldBlock) = placeOf(at, hide)
        sayGaps(gaps, report) { gap ->
            "  gap in ${world(gap.at)} at ${spot(gap.at)}: ${gap.standing} stands there, " +
                "the item plane holds ${gap.fact} confirmed and ${gap.inferred} inferred" to
                "  разрыв в ${world(gap.at)} на ${spot(gap.at)}: стоит ${gap.standing}, " +
                "в плоскости предметов подтверждённых ${gap.fact} и выведенных ${gap.inferred}"
        }
        fun overdraft(it: Overdraft) =
            "  overdrawn in ${world(it.at)} at ${spot(it.at)}: the item plane holds ${it.fact} confirmed and ${it.inferred} inferred" to
                "  перерасход в ${world(it.at)} на ${spot(it.at)}: в плоскости предметов подтверждённых ${it.fact} и выведенных ${it.inferred}"
        // A single round is the periodic pass, which names each position once rather than every pass.
        if (whole) {
            sayGaps(overdrawn, report, ::overdraft)
        } else {
            // A few a pass, so a start facing many still names every one without flooding the log.
            for (fresh in overdrawn.filter { it !in overdraftsNamed }.take(SWEEP_GAPS_LOGGED)) {
                overdraftsNamed += fresh
                overdraft(fresh).let { (en, ru) -> report(en, ru) }
            }
        }
        if (whole && settling > 0 && !judgeRecent) {
            report(
                "  $settling positions were touched too recently; 'verify recent' judges them too.",
                "  позиций, тронутых слишком недавно: $settling; их проверяет и 'verify recent'.",
            )
        }
        if (whole && !reachedEnd) report(ROUND_LIMIT_EN, ROUND_LIMIT_RU)
        return found
    }

    private inline fun <R> inRounds(rounds: Int, reachedEnd: (R) -> Boolean, round: () -> R): List<R> =
        buildList { do add(round()) while (size < rounds && !reachedEnd(last())) }

    private inline fun <T> sayGaps(gaps: List<T>, report: (String, String) -> Unit, line: (T) -> Pair<String, String>) {
        for (gap in gaps.take(SWEEP_GAPS_LOGGED)) line(gap).let { (en, ru) -> report(en, ru) }
        if (gaps.size > SWEEP_GAPS_LOGGED) {
            val more = gaps.size - SWEEP_GAPS_LOGGED
            report("  ... and $more more", "  ... и ещё $more")
        }
    }
}
