package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.attribution.atRest
import io.pfaumc.pfauprotect.attribution.backAsAir
import io.pfaumc.pfauprotect.attribution.blockOf
import io.pfaumc.pfauprotect.attribution.quiet
import io.pfaumc.pfauprotect.capture.block.Difference
import io.pfaumc.pfauprotect.capture.block.lootWaitsIn
import io.pfaumc.pfauprotect.capture.block.tableIn
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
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

/**
 * What a rollback of an earlier one undid of it: at `place`, by the row of `at`, so many of the form put in, or below zero
 * taken out again; the whole of a block or an entity where no form is said. `spot` is where that is in the world, `posting`
 * the one given back with it.
 */
class Undid(
    val place: Holder,
    val spot: WorldBlock,
    val at: Long,
    val formId: Long? = null,
    val qty: Int = 0,
    val posting: PostingRef? = null,
)

/** An item entity that fell out of what came back, and what that was. */
class Fell(val pile: UUID, val place: Holder)

/** Work on a live entity, done on its own thread once every chunk has had its turn. */
class EntityJob(val entity: Entity, private val work: (Tally) -> Unit) {
    /** Against the tally of the whole rollback, and [then] either way: one gone by now is counted as gone, one that failed as that. */
    // Whatever one entity fails with, the others are still to be worked on.
    @Suppress("TooGenericExceptionCaught")
    fun start(plugin: Plugin, total: Tally, then: () -> Unit) {
        val gone = {
            synchronized(total) { total.entitiesGoneSince++ }
            then()
        }
        val run = {
            try {
                work(total)
            } catch (failure: Throwable) {
                plugin.logger.log(Level.SEVERE, "a rollback could not change ${entity.uniqueId}", failure)
                synchronized(total) { total.failed++ }
            }
            then()
        }
        entity.scheduler.run(plugin, { if (entity.isValid) run() else gone() }, gone) ?: gone()
    }
}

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

    // Those of them that go on holding what they hold: a chest put back over another in its place.
    val kept = HashSet<WorldBlock>()
    val traces = ArrayList<Trace>()
    val piles = ArrayList<Fell>()
    val breaks = ArrayList<LedgerEntry>()

    // What commands did to piles, but for what fell out of a block that goes back; set on the total.
    val births = ArrayList<LedgerEntry>()
    val jobs = ArrayList<EntityJob>()

    val undid = ArrayList<Undid>()

    // The latest time a chunk filed its rows at, which may be past the clock.
    var stamp = 0L

    // What crossed the hands of the players `action:inventory` or `action:item` names.
    internal val hands = ArrayList<HandMove>()

    internal fun count(moves: List<HandMove>) {
        hands += moves
        slots += moves.count { it.back && !it.unread }
    }

    // Mobs brought back out of a bucket, whose bucket goes back to what it was.
    val buckets = ArrayList<Bucketed>()

    /** An entity is brought back, or would be; one that did not come back is in its bucket still. */
    internal fun back(plan: EntityPlan) {
        piles += plan.fallen
        undid += plan.undid
        plan.bucket?.takeIf { plan.undoes == null }?.let { buckets += it }
    }

    /** What left the slots of an entity that goes back, and is looked for with whoever has it: all whose form is [known]. */
    internal fun follow(plan: EntityPlan, known: (Long) -> Boolean) {
        val left = plan.slots.filter { known(it.itemFormId) && !plan.settled(it.timestamp) }
            .map { Trace(it.counterparty, it.itemFormId, -it.qty, Leaving(it.holder, it.txId, it.timestamp)) }
        synchronized(this) { traces += left }
    }

    /** Counts a position the rollback has changed, or would, with what follows from its block. */
    internal fun countChanged(plan: PositionPlan, decision: Decision) {
        changed++
        if (decision.reshaped) {
            undone += plan.at
            traces += plan.gone.plants
            val undoes = plan.gone.undoes
            // Only where the walk back went through it: a block somebody took since is not there to be taken out again.
            if (undoes != null && plan.steps.indexOf(undoes) <= plan.steps.indexOf(decision.settled.back)) {
                undid += Undid(plan.at, plan.at, undoes.timestamp)
            }
        }
    }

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
        kept += other.kept
        traces += other.traces
        piles += other.piles
        breaks += other.breaks
        undid += other.undid
        stamp = maxOf(stamp, other.stamp)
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

private fun settled(standing: String, payload: ByteArray?, written: Settled?, plan: PositionPlan): Settled = when {
    readsAsFirst(standing, payload, plan) -> Settled(null, conflict = false)
    remounted(standing, plan.steps, plan.origin) -> Settled(null, conflict = true)
    else -> written ?: settle(standing, plan.steps, plan.originFor(payload))
}

// Nor is a table its loot is still to be rolled from in any posting: one a command wiped comes back, and one it brought goes.
private fun retags(back: Step?, payload: ByteArray?, hasSlots: () -> Boolean, plan: PositionPlan): Boolean {
    if (back?.payloadBefore?.contentEquals(payload) != false) return false
    if (!hasSlots()) return true
    fun labels(tag: ByteArray?) = writtenIn(tag).filterKeys { it in LABELS }
    val waits = lootWaitsIn(payload)
    // Its name and its lock are in no posting either.
    val relabelled = labels(back.payloadBefore) != labels(payload) && (!waits || tableIn(payload) == tableIn(back.payloadBefore))
    return relabelled || if (waits) plan.brought(payload) else plan.wiped && !plan.stayed && back === plan.steps.last()
}

internal fun decide(
    standing: String,
    payload: ByteArray?,
    hasSlots: () -> Boolean,
    plan: PositionPlan,
    contents: List<Pair<ItemKey, Int>?>? = null,
): Decision {
    val sameBlock = plan.steps.firstOrNull()?.let { blockOf(it.after) == blockOf(standing) } == true
    val written = payload.takeIf { sameBlock }?.let { settleText(standing, writtenOn(it, plan), plan.steps) }
    val settled = settled(standing, payload, written, plan)
    val target = settled.back?.before?.let { if (backAsAir(it)) "minecraft:air" else atRest(it) }
    // A signal is the neighbours' to set, not the rollback's to put back or to count as a difference.
    val reshaped = target != null && quiet(target) != quiet(standing)
    // A container standing where it stood keeps what it holds: its contents are the slot
    // postings' business, and its tag would hand back what they already give back. A lectern's page is in no posting.
    val page = pageBack(standing, target, settled.back, byWriting = written != null)
    val retagged = !reshaped && if (page != null) page != pageOf(payload) else retags(settled.back, payload, hasSlots, plan)
    // Where nothing would change, an earlier rollback has put the block back already, and nobody is in the way.
    if (settled.back != null && plan.inTheWay(standing, target, contents)) {
        val stopped = Settled(null, conflict = reshaped || retagged || settled.conflict)
        return Decision(stopped, target = null, reshaped = false, retagged = false)
    }
    return Decision(settled, target, reshaped, retagged, page)
}

/** Says whether the rollback changes anything there; where not, the position is counted already. */
internal fun Tally.count(plan: PositionPlan, decision: Decision): Boolean {
    if (decision.settled.conflict) conflicts++
    if (!decision.reshaped && !decision.retagged) {
        // One stopped by a later change is counted there, not again as already as it was.
        if (plan.steps.isNotEmpty() && !decision.settled.conflict) unchanged++
        return false
    }
    return true
}

/** What follows from `moved` of one posting given back, or taken out where it is below zero. */
internal fun Tally.follow(refill: Refill, moved: Int) {
    val undoes = refill.undoes
    if (undoes == null) {
        traces += Trace(refill, moved)
        return
    }
    val n = minOf(abs(undoes), abs(moved))
    if (n == 0) return
    val spot = checkNotNull(refill.at.block)
    undid += Undid(wholeOf(refill.at), spot, refill.timestamp, refill.formId, if (moved > 0) n else -n, refill.posting)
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

/** What a container held before the rollback: of an earlier rollback's giving back, no more goes back out than is still there. */
internal class Held(contents: List<Pair<ItemKey, Int>?>?) {
    private val left = contents.orEmpty().filterNotNull().groupingBy { ItemKey(it.first.form, null) }.fold(0) { sum, (_, n) -> sum + n }
        .toMutableMap()

    fun movedOf(refill: Refill): Int {
        if (refill.undoes == null) return refill.qty
        val key = ItemKey(refill.form, null)
        val moved = if (refill.qty < 0) maxOf(refill.qty, -(left[key] ?: 0)) else refill.qty
        left.merge(key, moved, Int::plus)
        return moved
    }
}

/** Gives one slot posting back into `container`, through `move`, or writes it off with the container gone. */
internal fun Tally.giveBack(refill: Refill, container: Slots?, removedHere: Held?, given: GivenBack, move: (Slots) -> Int) {
    if (refill.qty == 0) return given.add(refill)
    // What arrived in a container this rollback took away went with it, and the reading
    // below writes it off: that is this posting given back, not one that found nothing.
    // What left it is followed like any other: a hopper the griefer set under a chest is a stop on the
    // way, and where the far end is undone as well the two make up one hop that nobody owes.
    if (container == null && removedHere != null) {
        given.add(refill)
        follow(refill, removedHere.movedOf(refill))
        return
    }
    val moved = if (container == null) 0 else move(container)
    if (moved < abs(refill.qty)) missed++
    if (moved > 0) {
        // What went in and came out again leaves the container as it was: nothing moves to carry
        // the mark on.
        given.add(refill)
        follow(refill, if (refill.qty > 0) moved else -moved)
    }
}

internal fun rollbackDifference(world: UUID, actor: UUID?, timestamp: Long) =
    Difference(world, Cause.ROLLBACK, Cause.ROLLBACK, Cause.ROLLBACK, Kind.TRANSFER, actor, timestamp)

/**
 * Files what the rollback of one chunk did, each of [moves] as a transaction of its own, and writes off what the
 * blocks it replaced were built from.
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
    difference.writeOff(placed)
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

/** Which places what is owed went back to. Whatever is taken answers for them in turn, a place at a time. */
internal class Shares(all: List<Share> = emptyList()) {
    private val left = ArrayDeque(all.groupBy { it.place }.values.flatMap(::net))

    /** What was paid already with what the rollback took back out of places of the taker's own, and which place it was. */
    val paid: List<Pair<Share, Holder>>

    init {
        val (own, back) = left.partition { it.qty < 0 }
        if (back.isNotEmpty()) left.removeAll(own)
        paid = if (back.isEmpty()) emptyList() else own.flatMap { from -> take(-from.qty).map { it to from.place } }
    }

    val rest: List<Share> get() = left.toList()

    // One place's shares, those of one posting as one, with what was taken out again there gone from them.
    private fun net(place: List<Share>): List<Share> {
        val sum = place.sumOf { it.qty }
        if (sum <= 0) return if (sum == 0) emptyList() else listOf(Share(place.first().place, sum))
        var rest = sum
        return place.filter { it.qty > 0 }.groupBy { it.got }.values.mapNotNull { some ->
            val n = minOf(rest, some.sumOf { it.qty })
            rest -= n
            some.first().of(n).takeIf { n > 0 }
        }
    }

    /** The same, each part with the posting it was come by: [pieces] are so many by each, in turn. */
    fun along(pieces: List<Pair<PostingRef?, Int>>): Shares {
        val queue = ArrayDeque(pieces)
        return Shares(
            rest.flatMap { share ->
                val parts = ArrayList<Share>()
                var need = share.qty
                while (need > 0) {
                    val (got, n) = queue.removeFirstOrNull() ?: (null to need)
                    val part = minOf(n, need)
                    if (n > part) queue.addFirst(got to n - part)
                    need -= part
                    parts += Share(share.place, part, got)
                }
                parts
            },
        )
    }

    /** The next [n] of them, or as many as there are; signed as they are. */
    @Synchronized
    fun take(n: Int): List<Share> = buildList {
        var need = n
        while (need > 0) {
            val next = left.removeFirstOrNull() ?: break
            val part = minOf(need, abs(next.qty))
            need -= part
            add(next.of(if (next.qty > 0) part else -part))
            if (abs(next.qty) > part) left.addFirst(next.of(if (next.qty > 0) next.qty - part else next.qty + part))
        }
    }
}
