package io.pfaumc.pfauprotect.check

import io.pfaumc.pfauprotect.attribution.AIRS
import io.pfaumc.pfauprotect.attribution.LIQUIDS
import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.BlockPostings
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.Walk

// The states that can stand in a position without an item ever having been made into one. A block row
// stores a number standing for the whole state string, and the check has to be answerable against a
// database at rest, where there is no server to ask what a state is, so this is a set of strings
// rather than a lookup. Water belongs in it for the case worth catching rather than by oversight:
// breaking a waterlogged block leaves water standing where the block was.
private val BACKS_NO_ITEM = AIRS + LIQUIDS + setOf(
    "minecraft:fire",
    "minecraft:soul_fire",
    "minecraft:nether_portal",
    "minecraft:end_portal",
    "minecraft:end_gateway",
    "minecraft:moving_piston",
    // A piston puts its head down and takes it back without either being an item, so a position it
    // stands in holds nothing, exactly as one it moved through does.
    "minecraft:piston_head",
)

// The ways for a block to come to stand that always book the item it came from. Behind any other (a command, creative
// mode, growth, a rollback) there may be none, and taking such a block writes off what was never given.
private val BOOKS_ITEM = setOf(Cause.BLK_PLAYER_PLACE, Cause.BLK_PISTON_EXTEND, Cause.BLK_PISTON_RETRACT)

// The ways that put a block in place of the one standing, whose item is written off if it had one. Any other change of a
// standing block (bark stripped, copper gone green) leaves its item where it was.
private val REPLACES = setOf(Cause.BLK_COMMAND, Cause.BLK_CREATIVE_PLACE, Cause.BLK_PLUGIN, Cause.ROLLBACK)

/**
 * Whether a position holding this state emptied: what stands there is something no item was ever made
 * into. The capture and this check must agree on it, or every change one lets through reads as debt in
 * the other plane.
 */
internal fun emptied(state: String) = blockNameOf(state) in BACKS_NO_ITEM

// The two planes are written by two writer threads and the item side goes through a tick coalescer,
// so for a while after a break the block plane already says air while the item plane still holds the
// item. A position touched inside this window is left for a later pass rather than accused.
internal const val SETTLE_MILLIS = 60_000L

data class PlaneGap(
    val at: WorldBlock,
    // The block state the block plane still shows, which no item could have come out of.
    val standing: String,
    // Kept apart so a guess cannot cancel a confirmed credit.
    val fact: Int,
    val inferred: Int,
)

// A position the item plane wrote off more than it was ever given, with what it holds there: below zero.
data class Overdraft(val at: WorldBlock, val fact: Int, val inferred: Int)

data class PlaneReport(
    val checked: Int,
    val settling: Int,
    val unreadable: Int,
    // Positions the block plane holds no row for, such as everything placed before it existed: not a comparison.
    val unrecorded: Int,
    // Positions the item plane wrote off more than it was ever given: not a holding, so not compared.
    val overdrawn: List<Overdraft>,
    val gaps: List<PlaneGap>,
    val reachedEnd: Boolean,
)

private enum class Outcome { CHECKED, SETTLING, UNREADABLE, UNRECORDED, OVERDRAWN }

/**
 * Finds positions where the block plane says the block is gone while the item plane still books an item
 * there, a miss neither plane can see on its own. Only that direction is walked, from the item plane's
 * postings: the item plane books no liquid, fire, portal, growth or creative placement, so a block
 * standing where nothing is booked is the ordinary state of most of a world.
 */
class PlaneSync(private val ledger: RocksItemLog, private val blocks: BlockLogs) {

    fun pass(limit: Int, now: Long, own: Walk? = null): PlaneReport {
        val page = ledger.blockPostings(limit, own)
        val gaps = ArrayList<PlaneGap>()
        val overdrawn = ArrayList<Overdraft>()
        val counts = page.positions.groupingBy { settle(it, now, gaps, overdrawn) }.eachCount()
        fun count(outcome: Outcome) = counts[outcome] ?: 0
        return PlaneReport(
            count(Outcome.CHECKED),
            count(Outcome.SETTLING),
            count(Outcome.UNREADABLE),
            count(Outcome.UNRECORDED),
            overdrawn,
            gaps,
            page.reachedEnd,
        )
    }

    private fun settle(position: BlockPostings, now: Long, gaps: MutableList<PlaneGap>, overdrawn: MutableList<Overdraft>): Outcome {
        val at = position.at
        if (at == null || position.unreadable > 0) return Outcome.UNREADABLE
        val (facts, inferences) = position.entries.partition { it.confidence == Confidence.FACT }
        val fact = facts.sumOf { it.qty }
        val inferred = inferences.sumOf { it.qty }
        val newest = position.entries.maxOfOrNull { it.timestamp } ?: 0L
        return when {
            fact == 0 && inferred == 0 -> Outcome.CHECKED
            newest > now - SETTLE_MILLIS -> Outcome.SETTLING
            fact <= 0 && inferred <= 0 -> writtenOff(Overdraft(at, fact, inferred), overdrawn)
            else -> compare(at, fact, inferred, now, gaps)
        }
    }

    // Nothing is held: the item plane only wrote off, so there is no holding to compare with what stands.
    private fun writtenOff(owed: Overdraft, overdrawn: MutableList<Overdraft>): Outcome {
        val log = blocks.get(owed.at.world) ?: return Outcome.UNREADABLE
        val outcome = overspent(log, owed.at, -(owed.fact + owed.inferred))
        if (outcome == Outcome.OVERDRAWN) overdrawn += owed
        return outcome
    }

    private fun compare(at: WorldBlock, fact: Int, inferred: Int, now: Long, gaps: MutableList<PlaneGap>): Outcome {
        val standing = blocks.get(at.world)?.standingAt(at.x, at.y, at.z)
        if (standing == null || standing.torn) return Outcome.UNREADABLE
        val row = standing.row
        return when {
            // A block placed before this plane existed, or by a path the block capture does not cover, is
            // not this check's business, and reporting it would drown the finding that is.
            row == null -> Outcome.UNRECORDED
            row.timestamp > now - SETTLE_MILLIS -> Outcome.SETTLING
            else -> stateOf(row.stateAfter)?.let { state ->
                if (emptied(state)) gaps += PlaneGap(at, state, fact, inferred)
                Outcome.CHECKED
            } ?: Outcome.UNREADABLE
        }
    }

    // Below zero is the opposite fault, unless as many blocks came to stand there with no item booked for them, or
    // one stood there before the block plane first saw the position.
    private fun overspent(log: BlockLog, at: WorldBlock, owed: Int): Outcome {
        var outcome = Outcome.OVERDRAWN
        var unbooked = 0
        var first = true
        log.walkAt(at.x, at.y, at.z) { row ->
            val before = row?.let { stateOf(it.stateBefore) }
            val after = row?.let { stateOf(it.stateAfter) }
            when {
                before == null || after == null -> outcome = Outcome.UNREADABLE
                first && !emptied(before) -> outcome = Outcome.UNRECORDED
                unbooked(row.cause, before, after) -> unbooked++
            }
            first = false
            if (unbooked >= owed) outcome = Outcome.CHECKED
            outcome == Outcome.OVERDRAWN
        }
        return outcome
    }

    private fun unbooked(cause: Cause, before: String, after: String) = cause !in BOOKS_ITEM && !emptied(after) &&
        (emptied(before) || cause in REPLACES && blockNameOf(after) != blockNameOf(before))

    private fun stateOf(id: Int): String? = ledger.registries.keyOf(RegistryNamespace.BLOCK_STATE, id)
}
