package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.attribution.atRest
import io.pfaumc.pfauprotect.attribution.backAsAir
import io.pfaumc.pfauprotect.attribution.blockOf
import io.pfaumc.pfauprotect.attribution.quiet
import io.pfaumc.pfauprotect.capture.block.Difference
import io.pfaumc.pfauprotect.capture.block.lootWaitsIn
import io.pfaumc.pfauprotect.capture.block.tableIn
import io.pfaumc.pfauprotect.capture.item.ENTITY_ITEM_SLOT
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import io.pfaumc.pfauprotect.storage.RocksItemLog
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Level
import kotlin.math.abs
import kotlin.math.sign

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

    // The slots of what a dispenser put down that is taken away: the item it was goes with it, and nobody has it.
    val goneAlong = HashSet<Holder>()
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
        goneAlong += other.goneAlong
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

/**
 * What a rollback does at one position given what stands there: `target` is the state it puts back, `setting` what the block
 * is set to beside that. `resets` where its tag goes back, and `differs` where it is set to something else now.
 */
internal class Decision(
    val settled: Settled,
    val target: String?,
    val reshaped: Boolean,
    private val resets: Boolean,
    val setting: Setting? = null,
    differs: Boolean = false,
) {
    val retagged = !reshaped && (resets || differs)

    /** At most the setting goes back: the tag, loaded whole, would take a lectern's book or cut short what a crafter makes. */
    val settingOnly = setting != null && !reshaped && !resets

    /** The state to set; null where the block stays and at most its tag goes back. */
    val state: String? get() = target.takeIf { reshaped }

    /** The same where the slots [held] are not empty once the items are back: they stay on, and that is a conflict. */
    fun without(held: Set<Int>, payload: ByteArray?): Decision {
        if (setting == null || held.isEmpty()) return this
        val rest = setting.without(held)
        return Decision(Settled(settled.back, conflict = true), target, reshaped, resets, rest, differs = rest != Setting.of(payload))
    }
}

private const val LECTERN = "minecraft:lectern"

// A lectern whose book this rollback puts back on it reads as when the book was taken: left out, the page it was turned
// to before that would look like somebody else's later change.
private fun writtenOn(payload: ByteArray, plan: PositionPlan): ByteArray {
    val turned = plan.steps.first().payloadAfter
    val returns = blockOf(plan.steps.first().after) == LECTERN && plan.refills.any { it.qty > 0 }
    return if (turned != null && returns && pageOf(payload) == null) turned else payload
}

// What a block is set to goes back with it. On a lectern the states alone led back to, the book may be another player's, put
// there after theirs was broken, and so may a crafter be, unless it is [asLeft].
private fun setBack(standing: String, target: String?, back: Step?, asLeft: Boolean): Setting? {
    val theirs = asLeft || blockOf(standing) != blockOf(target ?: standing)
    return back?.payloadBefore?.takeIf { theirs }?.let(Setting::of)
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
    // postings' business, and its tag would hand back what they already give back. A lectern's page is in no posting,
    // and neither are a crafter's slots.
    val setting = setBack(standing, target, settled.back, asLeft = written != null || plan.putThere(payload))
    val resets = setting?.page == null && retags(settled.back, payload, hasSlots, plan)
    val decision = Decision(settled, target, reshaped, resets, setting, differs = setting != null && setting != Setting.of(payload))
    // Where nothing would change, an earlier rollback has put the block back already, and nobody is in the way.
    if (settled.back != null && plan.inTheWay(standing, target, contents)) {
        val stopped = Settled(null, conflict = reshaped || decision.retagged || settled.conflict)
        return Decision(stopped, target = null, reshaped = false, resets = false)
    }
    return decision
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

    // Those of them by which a dispenser gets back what it put down, or gives it up again, and how much did.
    private val dispensed = ArrayList<Pair<Refill, Int>>()
    var marker: ByteArray? = null

    /** [landed], how much of it went into a container, and not away with one: below zero, out of it. */
    fun add(refill: Refill, landed: Int = 0) {
        postings += refill.posting
        val returned = refill.qty > 0 && (refill.lead as? EntitySlot)?.slot == ENTITY_ITEM_SLOT
        if (landed != 0 && (returned || refill.dispensed)) dispensed += refill to landed
        marker = marker ?: refill.form
    }

    /**
     * What dispensers got back for what they had put down, or gave up for it anew, out of the [difference] and each a
     * transaction of its own: two stands out of one slot come back to it as one movement, and the undoing of one would take the
     * other's item too.
     */
    fun apart(difference: Difference): List<List<Transfer>> = dispensed.map { (refill, n) ->
        postings -= refill.posting
        listOf(difference.takeApart(refill.at, ItemKey(refill.form, refill.damage), n, refill.posting))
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
        val landed = if (refill.qty > 0) moved else -moved
        given.add(refill, landed)
        follow(refill, landed)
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
        marker == null || given.postings.isEmpty() -> emptyList()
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

/**
 * What the traces of one plan already put on a pile or on a posting out of it, by uuid or ref: two losses
 * that merged into one pile share what lies there and what left it, not each get all of it. `asked` is what earlier
 * rollbacks have had already. A take claims on one thread what a trace may still be read by on another.
 */
internal class Spent(asked: Map<out Any, Int> = emptyMap()) {
    private val amounts = HashMap<Any, Int>(asked)
    private val wholes = HashMap<Any, Int>()

    @Synchronized
    fun of(key: Any): Int = amounts.getOrDefault(key, 0)

    @Synchronized
    fun add(key: Any, qty: Int) {
        amounts.merge(key, qty, Int::plus)
    }

    /** As it stands, to try something out on. */
    @Synchronized
    fun copy() = Spent(amounts)

    /** Whether `key` was never heard of; it is from now on. */
    @Synchronized
    fun first(key: Any): Boolean = amounts.putIfAbsent(key, 0) == null

    /** As much of `need` as is left of `whole`, spent from now on. */
    @Synchronized
    fun take(key: Any, whole: Int, need: Int): Int {
        val n = minOf(need, whole - of(key))
        if (n <= 0) return 0
        add(key, n)
        return n
    }

    /**
     * The same where [whole] is only what one of those who ask knows of: a loss of later on knows nothing of what was put
     * there before it. It is the most any of them knew of.
     */
    @Synchronized
    fun within(key: Any, whole: Int, need: Int): Int = take(key, wholes.merge(key, whole, ::maxOf) ?: whole, need)

    /** `need` covered out of `rows` in their order, `each` told what came out of which. How much was covered. */
    inline fun share(rows: List<LedgerEntry>, need: Int, each: (LedgerEntry, Int) -> Unit): Int {
        var left = need
        for (row in rows) {
            if (left <= 0) break
            val n = take(row.ref, abs(row.qty), left)
            left -= n
            if (n > 0) each(row, n)
        }
        return need - left
    }
}

/**
 * The rollback of the transaction [txId] undid [n] of a load, by [rows], and had [most] out of that place in all: what others
 * had out before, it did not find.
 */
internal class Undone(val txId: Long, val n: Int, val most: Int, val rows: List<LedgerEntry>)

/**
 * What moved in and out of the containers and the entities for good, form by form. What a rollback or its undoing gave back is with
 * what gave it as if it never moved, whole: one row says by how much all it undid changed a slot, and some of that may be older
 * than what is read. What was only laid into another slot has not moved either, nor what came back as it had gone out.
 */
internal class StoreNetting(private val ledger: RocksItemLog, private val histories: Histories) {
    // The rows of one place, oldest first, and how much of each stands but for what came back.
    private inner class Place(at: Holder, formId: Long) {
        val rows = histories.wholeStore(at, formId).sortedBy { it.txId }
        val given = ledger.compensated(rows.map { it.ref })
        val stands = standing(rows, given) { histories.booked(listOf(at), formId) - rows.sumOf { it.qty } }
        val ways by lazy { rows.map(::otherEnd) }

        /** Where those after a transaction start. */
        fun after(txId: Long) = -rows.binarySearch { if (it.txId > txId) 1 else -1 } - 1
    }

    private val places = HashMap<Pair<Holder, Long>, Place>()
    private val onlyBetween = HashMap<Hop, Boolean>()

    private fun placeOf(at: Holder, formId: Long) = places.getOrPut(at to formId) { Place(at, formId) }

    /**
     * How much of each row of a place after the transaction [since] was for good, oldest first. Of what went out, what is
     * [settled] already is no more to come back.
     */
    fun since(at: Holder, formId: Long, since: Long, settled: (LedgerEntry) -> Int = { 0 }): List<Pair<LedgerEntry, Int>> {
        val place = placeOf(at, formId)
        val from = place.after(since)
        val rows = place.rows.subList(from, place.rows.size)
        val left = place.stands.copyOfRange(from, place.rows.size)
        for ((i, row) in rows.withIndex()) if (left[i] < 0) left[i] = minOf(0, left[i] + settled(row))
        offset(left, { it < 0 }) { place.ways[from + it] }
        return rows.zip(left.asList())
    }

    /** What the rollbacks took out again of the first [qty] that the transactions [puts] put into a place. */
    fun undone(at: Holder, formId: Long, puts: Set<Long>, qty: Int): List<Undone> {
        val place = placeOf(at, formId)
        val gone = LinkedHashMap<Long, Int>()
        var open = qty
        for (put in place.rows.filter { it.qty > 0 && it.txId in puts }) {
            val n = minOf(open, put.qty)
            open -= n
            if (n > 0) place.given[put.ref]?.let { gone.merge(it, n, Int::plus) }
        }
        return gone.map { (txId, n) ->
            val rows = place.rows.filter { it.txId == txId }
            // By less, where it put something back there as well: that it had out all the same.
            val back = place.rows.filter { it.qty < 0 && place.given[it.ref] == txId }.sumOf { -it.qty }
            Undone(txId, n, maxOf(0, back - rows.sumOf { it.qty }), rows)
        }
    }

    /** The same of all [rows] of a place, where [before] were, but that what [player] had out and in again is counted each time. */
    fun of(rows: List<LedgerEntry>, given: Map<PostingRef, Long>, before: Int, player: UUID): List<Pair<LedgerEntry, Int>> {
        val left = standing(rows, given) { before }
        offset(left, { it < 0 }) { i -> if (rows[i].counterparty.isOf(player)) null else otherEnd(rows[i]) }
        return rows.zip(left.asList())
    }

    private fun standing(rows: List<LedgerEntry>, given: Map<PostingRef, Long>, before: () -> Int): IntArray {
        val here = rows.mapTo(HashSet()) { it.txId }
        val givers = rows.mapNotNullTo(HashSet()) { given[it.ref] }
        // Of what is undone nothing need be written here where it comes to nothing. But where it does not, it went back elsewhere: into
        // somebody's hands, or the place was gone by then.
        val elsewhere = rows.filter { row -> given[row.ref]?.let { it !in here } == true }.groupBy { given[it.ref] }
            .filterValues { all -> all.sumOf { it.qty } != 0 }.keys
        val back = { row: LedgerEntry -> given[row.ref]?.let { it !in elsewhere } == true }
        val left = IntArray(rows.size) { i -> if (back(rows[i]) || rows[i].txId in givers) 0 else rows[i].qty }
        // The balance is of all its history: not to be read where no rollback was.
        if (givers.isNotEmpty()) emptied(rows, given, givers, before(), left)
        offset(left, { it != 0 }) { rows[it].txId }
        return left
    }

    // A block that a rollback took away went with all that was in it, what it did not undo as well.
    private fun emptied(rows: List<LedgerEntry>, given: Map<PostingRef, Long>, givers: Set<Long>, before: Int, left: IntArray) {
        var lying = before
        for ((i, row) in rows.withIndex()) {
            lying += row.qty
            if (row.txId !in givers || lying > 0 || rows.getOrNull(i + 1)?.txId == row.txId) continue
            var more = rows.filter { it.txId == row.txId || given[it.ref] == row.txId }.sumOf { it.qty }
            for (k in i downTo 0) if (rows[k].txId == row.txId && rows[k].qty < 0 && more < 0) {
                left[k] = maxOf(more, rows[k].qty)
                more -= left[k]
            }
        }
    }

    // Each against the last before it of the same key that is still open and went the other way.
    private fun offset(left: IntArray, open: (Int) -> Boolean, key: (Int) -> Any?) {
        val earlier = HashMap<Any, ArrayDeque<Int>>()
        for (i in left.indices) {
            val others = earlier.getOrPut((if (left[i] == 0) null else key(i)) ?: continue, ::ArrayDeque)
            while (left[i] != 0 && others.isNotEmpty() && left[i].sign != left[others.last()].sign) {
                val n = left[i].sign * minOf(abs(left[i]), abs(left[others.last()]))
                left[i] -= n
                left[others.last()] += n
                if (left[others.last()] == 0) others.removeLast()
            }
            if (open(left[i])) others += i
        }
    }

    // Whom it can come back from as it went: a player, by whichever slot, or another place that machines hand it to.
    private fun otherEnd(row: LedgerEntry): Any? = when (val end = wholeOf(row.counterparty)) {
        is PlayerHolder -> end.uuid
        is Container, is EntitySlot -> end.takeIf { onlyBack(wholeOf(row.holder), it, row.itemFormId) }
        else -> null
    }

    /**
     * Whether what went from one place to another came out of there only back, so that it is counted as never gone: where somebody
     * had any of it out since, what comes from there may be others'.
     */
    fun onlyBack(here: Holder, end: Holder, formId: Long): Boolean =
        onlyBetween.getOrPut(Hop(here, end, formId)) { givesOnlyBack(here, end, formId) }

    private fun givesOnlyBack(here: Holder, end: Holder, formId: Long): Boolean {
        // Not to be read whole for this: that would leave all of the form alone.
        val there = histories.storeRows(end, formId)?.let { placeOf(end, formId) }
        val from = there?.rows?.indexOfFirst { it.qty > 0 && wholeOf(it.counterparty) == here } ?: -1
        if (there == null || from < 0) return false
        val left = there.stands.copyOfRange(from, there.rows.size)
        // Who put theirs in and had them out again took none of it.
        offset(left, { it != 0 }) { (there.rows[from + it].counterparty as? PlayerHolder)?.uuid }
        return left.indices.none { left[it] < 0 && wholeOf(there.rows[from + it].counterparty) != here }
    }
}
