package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.capture.block.Difference
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.LOGGER
import io.pfaumc.pfauprotect.storage.PlacedForms
import org.bukkit.entity.Entity
import org.rocksdb.RocksDBException
import java.util.UUID
import java.util.logging.Level
import kotlin.math.abs

/**
 * Something a rollback gave back, and where it had gone: `qty` above zero was put back and is followed
 * from `lead` to whoever holds it now; below zero it was taken back out of what `lead` had put in, which
 * is that much of the lead's debt already settled. `left` is how it got there, or for what is taken back where it stood.
 */
class Trace(val lead: Holder, val formId: Long, val qty: Int, val left: Leaving = Leaving()) {
    internal constructor(refill: Refill, qty: Int) :
        this(refill.lead, refill.formId, qty, Leaving(refill.at, refill.posting.txId, refill.timestamp))
}

/** Work on a live entity, done on its own thread once every chunk has had its turn. */
class EntityJob(val entity: Entity, val run: (Tally) -> Unit)

/** What a rollback did, or in a preview would do, counted over every chunk it touched. */
class Tally {
    // When the window opened; set on the total, for following what a thief put away since.
    var since = 0L
    var changed = 0
    var unchanged = 0
    var conflicts = 0
    var slots = 0
    var missed = 0
    var failed = 0

    // Positions of chunks a /pp cancel stopped before they began.
    var skipped = 0
    var entitiesBack = 0
    var entitiesTaken = 0
    var entitiesReverted = 0
    var entitiesAlready = 0
    var entitiesGoneSince = 0

    // Frames somebody put another item into since.
    var entitiesStopped = 0

    // What a rollback gave back, for taking it back from whoever carried it off: positions whose block
    // came back, what moved in slots, the item entities that fell out of what came back, and the breaks
    // the plan read there.
    val restored = LinkedHashSet<WorldBlock>()

    // Every position whose block the rollback changes: a block a thief set there from what they owe goes
    // with it, and is not owed again.
    val undone = ArrayList<WorldBlock>()
    val traces = ArrayList<Trace>()
    val piles = ArrayList<UUID>()
    val breaks = ArrayList<LedgerEntry>()
    val jobs = ArrayList<EntityJob>()

    // What crossed the hands of the players `action:inventory` or `action:item` names.
    internal val hands = ArrayList<HandMove>()

    // Mobs brought back out of a bucket, whose bucket goes back to what it was.
    val buckets = ArrayList<Bucketed>()

    // What a preview would put back, for the previewing player to see.
    val ghosts = ArrayList<Ghost>()

    // What the containers a preview gives back to would hold after it, for a right click to show.
    val contents = HashMap<WorldBlock, Contents>()

    @Synchronized
    fun add(other: Tally) {
        changed += other.changed
        unchanged += other.unchanged
        conflicts += other.conflicts
        slots += other.slots
        missed += other.missed
        failed += other.failed
        skipped += other.skipped
        entitiesBack += other.entitiesBack
        entitiesTaken += other.entitiesTaken
        entitiesReverted += other.entitiesReverted
        entitiesAlready += other.entitiesAlready
        entitiesGoneSince += other.entitiesGoneSince
        entitiesStopped += other.entitiesStopped
        restored += other.restored
        undone += other.undone
        traces += other.traces
        piles += other.piles
        breaks += other.breaks
        jobs += other.jobs
        buckets += other.buckets
        ghosts += other.ghosts
        contents += other.contents
    }
}

/** What a rollback does at one position given what stands there: `target` is the state it puts back, `page` a lectern's. */
internal class Decision(
    val settled: Settled,
    val target: String?,
    val reshaped: Boolean,
    val retagged: Boolean,
    val page: Int? = null,
) {
    /** The state to set; null where the block stays and at most its tag goes back. */
    val state: String? get() = target.takeIf { reshaped }
}

private const val LECTERN = "minecraft:lectern"

// A lectern whose book this rollback puts back on it reads as when the book was taken: left out, the page it was turned
// to before that would look like somebody else's later change.
private fun writtenOn(payload: ByteArray, plan: PositionPlan): ByteArray {
    val turned = plan.steps.first().payloadAfter
    val returns = blockOf(plan.steps.first().after) == LECTERN && plan.refills.any { it.qty > 0 }
    return if (turned != null && returns && pageOf(payload) == null) turned else payload
}

// On a lectern the states alone led back to, the book may be another player's, put there after theirs was broken.
private fun pageBack(standing: String, target: String?, back: Step?, byWriting: Boolean): Int? {
    val theirs = byWriting || blockOf(standing) != LECTERN
    return back?.payloadBefore?.takeIf { theirs && blockOf(target ?: standing) == LECTERN }?.let(::pageOf)
}

private fun settled(standing: String, payload: ByteArray?, written: Settled?, plan: PositionPlan): Settled {
    val walked = when {
        readsAsFirst(standing, payload, plan) -> Settled(null, conflict = false)
        remounted(standing, plan.steps, plan.origin) -> Settled(null, conflict = true)
        else -> written ?: settle(standing, plan.steps, plan.originFor(payload))
    }
    // Air is nobody's: what the players broke goes back whoever emptied the place after them.
    val theirs = plan.retaken && walked.back != null && blockOf(standing) != "minecraft:air"
    return if (theirs) Settled(null, conflict = true) else walked
}

internal fun decide(standing: String, payload: ByteArray?, hasSlots: () -> Boolean, plan: PositionPlan): Decision {
    val sameBlock = plan.steps.firstOrNull()?.let { blockOf(it.after) == blockOf(standing) } == true
    val written = payload.takeIf { sameBlock }?.let { settleText(standing, writtenOn(it, plan), plan.steps) }
    val settled = settled(standing, payload, written, plan)
    val target = settled.back?.before?.let { if (backAsAir(it)) "minecraft:air" else quiet(it) }
    // A signal is the neighbours' to set, not the rollback's to put back or to count as a difference.
    val reshaped = target != null && target != quiet(standing)
    // A container standing where it stood keeps what it holds: its contents are the slot
    // postings' business, and its tag would hand back what they already give back. A lectern's page is in no posting.
    val page = pageBack(standing, target, settled.back, byWriting = written != null)
    val retagged = !reshaped &&
        if (page != null) page != pageOf(payload) else settled.back?.payloadBefore?.contentEquals(payload) == false && !hasSlots()
    return Decision(settled, target, reshaped, retagged, page)
}

/** Counts the position in the tally, and says whether the rollback changes anything there. */
internal fun Tally.count(plan: PositionPlan, decision: Decision): Boolean {
    if (decision.settled.conflict) conflicts++
    if (!decision.reshaped && !decision.retagged) {
        // One stopped by a later change is counted there, not again as already as it was.
        if (plan.steps.isNotEmpty() && !decision.settled.conflict) unchanged++
        return false
    }
    changed++
    if (decision.reshaped) {
        undone += plan.at
        traces += plan.gone.plants
    }
    return true
}

/** The postings a chunk gives back, and the form a bare mark of them is written under when no slot moves to carry it. */
internal class GivenBack {
    val postings = ArrayList<PostingRef>()
    var marker: ByteArray? = null

    fun add(refill: Refill) {
        postings += refill.posting
        marker = marker ?: refill.form
    }
}

/**
 * What the rows of the boxes given back still need, each box once: given, taken and given again within one rollback it
 * holds what the last giving made, and taken for good it needs nothing. The last by time, the newest undone first: the
 * places are gone through in no such order. A hopper's own move is one transaction at both ends: it ends where it left.
 */
internal class Restocks {
    private val moved = ArrayList<Refill>()

    fun moved(refill: Refill) {
        moved += refill
    }

    fun rows(timestamp: Long, actor: UUID?): List<Transfer> = moved.groupBy { ItemKey(it.form, null) }.values
        .map { box -> box.minWith(compareBy<Refill> { it.posting.txId }.thenByDescending { it.qty }) }.filter { it.qty > 0 }
        .flatMap { it.made?.restock.orEmpty() }.map { it.row(timestamp, actor) }
}

/** Gives one slot posting back into `container`, through `move`, or writes it off with the container gone. */
internal fun Tally.giveBack(refill: Refill, container: Slots?, removedHere: Boolean, given: GivenBack, move: (Slots) -> Int) {
    // What arrived in a container this rollback took away went with it, and the reading
    // below writes it off: that is this posting given back, not one that found nothing.
    // What left it is followed like any other: a hopper the griefer set under a chest is a stop on the
    // way, and where the far end is undone as well the two make up one hop that nobody owes.
    if (container == null && removedHere) {
        given.add(refill)
        traces += Trace(refill, refill.qty)
        return
    }
    val moved = if (container == null) 0 else move(container)
    if (moved < abs(refill.qty)) missed++
    if (moved > 0) {
        // What went in and came out again leaves the container as it was: nothing moves to carry
        // the mark on.
        given.add(refill)
        traces += Trace(refill, if (refill.qty > 0) moved else -moved)
    }
}

internal fun rollbackDifference(world: UUID, actor: UUID?, timestamp: Long) =
    Difference(world, Cause.ROLLBACK, Cause.ROLLBACK, Cause.ROLLBACK, Kind.TRANSFER, actor, timestamp)

/**
 * Files what the rollback of one chunk did, each of [moves] as a transaction of its own, and writes off what the
 * blocks it replaced were built from. That too in the region's own task, on the one batched read it takes: left to
 * a later one, a block put down in between would have its own item written off.
 */
internal fun file(
    difference: Difference,
    moves: List<List<Transfer>>,
    log: BlockLog?,
    placed: PlacedForms,
    sink: (List<Transfer>) -> Unit,
) {
    if (difference.rows.isNotEmpty()) log?.submit(difference.rows)
    moves.filter { it.isNotEmpty() }.forEach(sink)
    try {
        difference.writeOff(placed, sink, difference.replaced)
    } catch (failure: RocksDBException) {
        // The blocks are back and their rows filed: that stands, and what was given back is still to be taken.
        LOGGER.log(Level.SEVERE, "the items of the blocks a rollback replaced were not written off", failure)
    }
}

internal fun givenBackRows(difference: Difference, given: GivenBack, actor: UUID?): List<Transfer> {
    val marker = given.marker
    return when {
        difference.moved -> difference.transfers(given.postings)
        marker == null -> emptyList()
        // Containers taken away empty, the griefer's dispensers fired out: nothing moves, but the postings are
        // given back all the same, or every rollback after this one counts them again.
        else -> listOf(
            Transfer(Cause.ROLLBACK, Void, Void, marker, null, 1, difference.timestamp, actor = actor, reverts = given.postings),
        )
    }
}
