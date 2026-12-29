package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.EntryPage
import io.pfaumc.pfauprotect.storage.FormKey
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import java.util.TreeMap
import java.util.UUID
import kotlin.math.abs

// How many hops of an item are followed: a pile merged into another, a hopper, the chest under it. Past this it has
// gone further than a rollback should reach for it.
internal const val MAX_HOPS = 4

// Enough of an item entity's life to follow it: a pile is born, merges and is picked up a handful of
// times, not thousands.
internal const val ENTITY_ROWS = 1000

// Enough of what a container did with one form in one rollback's window, and how many rows of other forms the read may
// step over to find it.
private const val STORE_ROWS = 10_000
private const val STORE_STEPS = 200_000

// The form of a pile not one row of which can be read.
private const val UNNAMED = -1L

/** Who holds what a rollback put back: a player, or a pile still lying in the world. */
sealed interface Taker

data class Carrier(val player: UUID) : Taker

data class Lying(val entity: UUID) : Taker {
    /** Where it fell, by its rows; says nothing of which pile it is. */
    var spot: WorldBlock? = null
        private set

    constructor(entity: UUID, spot: WorldBlock?) : this(entity) {
        this.spot = spot
    }
}

// Nobody: the pile burned, despawned or fell out of the world. Nothing can be taken back from it, and what a
// player is owed of it can only be given out of nothing, as it exists nowhere any more. [paidFor]: a rollback took it for what
// this player was to give up.
data class Vanished(val entity: UUID, val paidFor: UUID? = null) : Taker

// The container or the entity it went into, at slot 0: a chest, a hopper, a donkey, a mob that picked it up. Taken out of
// there, and what is no longer there is beyond reach.
data class Stored(val at: Holder) : Taker

class Owed internal constructor(
    val taker: Taker,
    val formId: Long,
    val qty: Int,
    val trail: Trail,
    val since: Long,
    internal val shares: Shares,
) {
    constructor(taker: Taker, formId: Long, qty: Int, trail: Trail = Trail(), since: Long = 0) :
        this(taker, formId, qty, trail, since, Shares())

    /** The same, as what [place] got back. */
    internal fun at(place: Holder) = came(listOf(Share(place, qty)))

    /** The same for several places, each part of it by the way it came to the taker. */
    internal fun came(places: List<Share>) = answering(Shares(places).along(trail.ways.map { it.got to it.qty }))

    internal fun of(n: Int) = Owed(taker, formId, n, trail, since, shares)

    internal fun answering(shares: Shares) = Owed(taker, formId, qty, trail, since, shares)
}

/**
 * A container or an entity a carrier put their loot into, and how many there are theirs by the record: past those it is
 * others'. With [inside] they are in the bundle or the shulker box of that name, which is there as an item.
 */
data class Stash(val at: Holder, val most: Int, val inside: UUID? = null) {
    private var room: Room? = null

    internal constructor(at: Holder, room: Room, inside: UUID? = null) : this(at, room.most, inside) {
        this.room = room
    }

    /** As much of [need] as may still be looked for there; what is not found is [unused] again. */
    internal fun claim(need: Int): Int = room?.claim(need) ?: minOf(need, most)

    internal fun unused(n: Int) {
        room?.unused(n)
    }
}

/**
 * How many of what lies in one place are a carrier's loot, [most] as one loss counts them, for all the losses together: those
 * have the [whole] between them, or the most any of them knows of.
 */
internal class Room(val most: Int, private val key: Any, private val spent: Spent, private val whole: Int = most) {
    fun claim(need: Int): Int = spent.within(key, whole, minOf(need, most))

    fun unused(n: Int) = spent.add(key, -n)
}

/** A bundle or a shulker box with loot in it that was left lying. */
class Boxed internal constructor(val pile: Lying, internal val room: Room)

/**
 * Where a carrier's loot went since the window opened. `stashes` are where they put it, newest first: what is not in their
 * hands any more is looked for there, so a thief who put the loot in a chest of their own does not keep it while the owner
 * gets it back. `boxes` are the piles of the bundles and the shulker boxes among them that were left lying, the loot still
 * inside. `passed` is who has what they let go of, asked last: what they still hold is likelier the loot than what they
 * gave away. `ways` is how it got to the taker. With `inside`, only what is in the bundle or the box of that name is meant.
 */
class Trail(
    val stashes: List<Stash> = emptyList(),
    val conversions: List<Conversion> = emptyList(),
    val boxes: List<Boxed> = emptyList(),
    val passed: List<Owed> = emptyList(),
    internal val ways: List<Way> = emptyList(),
    val inside: UUID? = null,
) {
    /** This one and those it leads on to. */
    internal val all: List<Trail> get() = listOf(this) + passed.flatMap { it.trail.all } + conversions.flatMap { it.trail.all }

    val leads: Boolean get() = stashes.isNotEmpty() || boxes.isNotEmpty() || conversions.isNotEmpty() || passed.isNotEmpty()
}

/** A posting or a pile a load went through, and how much of it went there in all. */
internal class Gate(val key: Any, val whole: Int)

/**
 * One way `qty` of a loss came to who has it. `spent` is the whole rollback's: what two losses may each be looked for in is
 * asked for once between them, by the one that comes to need it first.
 */
class Way internal constructor(internal val qty: Int, private val gates: List<Gate>, private val spent: Spent) {
    /** The posting by which whoever has it got it, where it came out of a pile or a chest or is in a bundle. */
    internal val got: PostingRef? get() = gates.lastOrNull()?.key as? PostingRef

    /** Whether it went on from where the player had put it. */
    internal val onward: Boolean get() = gates.size > 1

    /** As much of [need] as nobody has asked for along this way. */
    internal fun claim(need: Int): Int = synchronized(spent) {
        val n = gates.fold(minOf(need, qty)) { most, gate -> minOf(most, gate.whole - spent.of(gate.key)) }
        if (n > 0) gates.forEach { spent.add(it.key, n) }
        maxOf(n, 0)
    }
}

/** As much of [need] as can still be asked for, way by way. */
internal fun Owed.claim(need: Int): List<Pair<PostingRef?, Int>> {
    var left = need
    return trail.ways.map { way -> way.got to way.claim(left).also { left -= it } }.filter { (_, n) -> n > 0 }
}

/** What a carrier made of the item: [inputs] of it became [outputs] of `made`, and where they went since. */
class Conversion(
    val made: Long,
    private val inputs: Int,
    private val outputs: Int,
    val trail: Trail = Trail(),
    // All that is known to have been made; more than anybody has, where the rows were too many to read them all.
    internal val most: Int = outputs,
) {
    /** As many made ones as stand for [n] of the item, and no more than were made: the rest are the maker's own. */
    fun outOf(n: Int) = minOf(ratio(n, outputs, inputs), most)

    /** As many of the item as [n] made ones stand for. One of several made of one item is all that is left of it. */
    fun standsFor(n: Int) = ratio(n, inputs, outputs)

    /** All that was made so in one, [ways] of one form. */
    constructor(ways: List<Conversion>, trail: Trail, whole: Boolean) : this(
        ways.first().made,
        ways.sumOf { it.inputs },
        ways.sumOf { it.outputs },
        trail,
        most = if (whole) ways.sumOf { it.outputs } else Int.MAX_VALUE,
    )

    private fun ratio(n: Int, times: Int, by: Int): Int =
        Math.ceilDiv(n.toLong() * times, by.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/** The same taker and form owed more than once, as one amount. */
internal fun merged(owed: List<Owed>): List<Owed> = owed.groupBy { Triple(it.taker, it.formId, it.trail.inside) }.map { (key, all) ->
    val trails = all.map { it.trail }
    val trail = Trail(
        trails.flatMap { it.stashes }.groupBy { it.at to it.inside }.map { (_, same) -> same.maxBy { it.most } },
        trails.flatMap { it.conversions }.groupBy { it.made }.map { (_, same) -> same.maxBy { it.most } },
        trails.flatMap { it.boxes }.groupBy { it.pile }.map { (_, same) -> same.maxBy { it.room.most } },
        trails.flatMap { it.passed },
        trails.flatMap { it.ways },
        key.third,
    )
    // From the earliest of them: a taker who is offline is followed again on their join, from there.
    val since = all.filter { it.since > 0 }.minOfOrNull { it.since } ?: 0
    Owed(key.first, key.second, all.sumOf { it.qty }, trail, since, Shares(all.flatMap { it.shares.rest }))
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

/** The holder as one place, whichever of its slots was used. */
internal fun wholeOf(holder: Holder): Holder = when (holder) {
    is Container -> holder.copy(slot = 0)
    is EntitySlot -> holder.copy(slot = 0)
    else -> holder
}

// The crafting grid is booked to the player as an entity's slot, and is no place to put things away.
internal fun Holder.isOf(player: UUID) = this is PlayerHolder && uuid == player || this is EntitySlot && uuid == player

// What somebody had out and put back has never left: a stack taken up and laid into another slot.
private fun lasting(rows: List<LedgerEntry>, except: UUID? = null): List<Pair<LedgerEntry, Int>> {
    val left = rows.mapTo(ArrayList()) { it.qty }
    val outs = HashMap<UUID, ArrayDeque<Int>>()
    for ((i, row) in rows.withIndex()) {
        val who = (row.counterparty as? PlayerHolder)?.uuid?.takeIf { it != except } ?: continue
        val earlier = outs.getOrPut(who, ::ArrayDeque)
        if (row.qty < 0) earlier += i
        while (left[i] > 0 && earlier.isNotEmpty()) {
            val out = earlier.last()
            val n = minOf(left[i], -left[out])
            left[i] -= n
            left[out] += n
            if (left[out] == 0) earlier.removeLast()
        }
    }
    return rows.zip(left)
}

private fun keptIn(holder: Holder, player: UUID) = holder is Container || holder is EntitySlot && holder.uuid != player

/**
 * What the piles, entities and containers one rollback's items went through did, each read once. [since] is when its
 * window opened: what a container did before that says nothing of where the items are.
 */
internal class Histories(
    private val ledger: RocksItemLog,
    private val since: Long,
    settled: Lazy<Map<Holder?, List<Settlement>>> = lazy(ledger::settledBySource),
) {
    private val piles = HashMap<Holder, EntryPage>()
    private val stores = HashMap<Pair<Holder, Long>, EntryPage>()
    private val lasting = HashMap<Pair<Holder, Long>, List<Pair<LedgerEntry, Int>>>()

    /**
     * The forms a giving back is refused for, a history it rests on being cut short: a plan over part of it gives back
     * what is still somewhere, out of nothing.
     */
    val cut = HashSet<Long>()

    private val laid by lazy { ledger.laidSince(since) }

    /** What was settled so far, by the place it came out of: every item followed asks. */
    val settled by settled

    private val dues by lazy {
        val notes = ledger.runs().flatMap { ledger.handsOf(it.start) }.filter { it.hands is PlayerInv }
        val filed = notes.associateBy { it.txId }
        // A giving back takes away from who had got it each time it is undone, whoever gets it then; a taking away, each time
        // it stands again.
        val debtors = notes.associate { note ->
            val chain = generateSequence(note) { filed[it.mark.txId] }.toList()
            (note.run to note.hands) to chain.last().takeIf { it.back == (chain.size % 2 == 0) }
        }
        this.settled.values.flatten().filter { it.share.qty > 0 }
            .mapNotNull { one -> debtors[one.run to one.share.place]?.let { one.party.ref to it.player } }.toMap()
    }

    /** Whose hands were to give up what [out] took, or, where it was put down again since, what took it then. */
    fun paidFor(out: LedgerEntry): UUID? {
        if (out.cause != Cause.ROLLBACK) return null
        val later = laid[out.ref].orEmpty().flatMap { rowsOf(it.party.who as ItemEntityRef, out.itemFormId) }.filter { it.qty < 0 }
        return dues[out.ref] ?: later.firstNotNullOfOrNull(::paidFor)
    }

    /**
     * As much as [need] of what an earlier rollback, or a command, had taken off the ground by [out], as the piles the undoing
     * of that put down for it.
     */
    fun laidAgain(out: LedgerEntry, need: Int): List<Pair<Holder, Int>> {
        if (out.cause != Cause.ROLLBACK && !out.commandTaken || out.holder !is ItemEntityRef) return emptyList()
        val found = ArrayList<Pair<Holder, Int>>()
        fun left() = need - found.sumOf { it.second }
        for (again in laid[out.ref].orEmpty()) {
            val pile = again.party.who as ItemEntityRef
            val n = minOf(left(), -again.share.qty)
            if (n > 0) found += pile to n
            // The rest was taken from there by the undoing of that, and put down anew where this was undone in its turn; or
            // somebody had picked it up, got it back with that, and has it still.
            for (row in rowsOf(pile, out.itemFormId)) if (row.qty < 0 && left() > 0) {
                val taken = row.cause == Cause.ROLLBACK || row.commandTaken
                if (taken) found += laidAgain(row, left()) else if (n == 0) found += pile to minOf(left(), -row.qty)
            }
        }
        return found
    }

    /** What happened to a pile, asked for the sake of [form]: it is what is cut where not one of the rows reads. */
    fun rowsOf(pile: ItemEntityRef, form: Long = UNNAMED): List<LedgerEntry> {
        val page = piles.getOrPut(pile) { ledger.holderPage(pile, 0, Long.MAX_VALUE, limit = ENTITY_ROWS) }
        if (!page.complete || page.unreadable > 0) cut += page.entries.map { it.itemFormId }.ifEmpty { listOf(form) }
        return page.entries
    }

    private fun pageOf(at: Holder, formId: Long): EntryPage = stores.getOrPut(at to formId) {
        ledger.holderPage(at, since, Long.MAX_VALUE, limit = STORE_ROWS, keep = { it.itemFormId == formId }, steps = STORE_STEPS)
    }

    /** What a container or an entity did with one form since; null where that is more than one rollback reads. */
    fun storeRows(at: Holder, formId: Long) = pageOf(at, formId).takeIf { it.complete && it.unreadable == 0 }?.entries

    /** What went through a player's hands of one form from `from` on, the cursor and the ender chest among them, oldest first. */
    fun handRows(player: UUID, formId: Long, from: Long): List<LedgerEntry> =
        listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player), PlayerEnder(player, 0)).flatMap { hand ->
            val page = pageOf(hand, formId)
            if (!page.complete || page.unreadable > 0) cut += formId
            page.entries
        }.filter { it.timestamp >= from }.sortedBy { it.txId }

    private val hands = HashMap<UUID, List<LedgerEntry>>()

    /** What went through a player's hands of whatever form, but for the ender chest, hand by hand. */
    fun anyHandRows(player: UUID, from: Long): List<LedgerEntry> = hands.getOrPut(player) {
        listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player)).flatMap { hand ->
            val page = ledger.holderPage(hand, since, Long.MAX_VALUE, limit = STASH_ROWS)
            if (!page.complete || page.unreadable > 0) busy += player
            page.entries
        }
    }.filter { it.timestamp >= from }

    /** The players whose hands [anyHandRows] did not read to the end. */
    val busy = HashSet<UUID>()

    /** How many of a form the ledger has in a player's hands and in the [places] they put it into. */
    fun booked(player: UUID, formId: Long, places: List<Holder>): Int {
        val hands = listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player), PlayerEnder(player, 0))
        return booked(hands + places, formId)
    }

    /** The same of [places] alone. */
    fun booked(places: List<Holder>, formId: Long): Int {
        val form = FormKey(ledger.form(formId) ?: return 0)
        return ledger.slotBalances(places, Long.MAX_VALUE).values.sumOf { maxOf(0, it[form] ?: 0) }
    }

    /**
     * What each of the [rows] of a place moved for good, oldest first. What an undoing laid back there, or a rollback, has never
     * left it either.
     */
    fun lastingAt(at: Holder, formId: Long, rows: List<LedgerEntry>): List<Pair<LedgerEntry, Int>> = lasting.getOrPut(at to formId) {
        val all = rows.sortedBy { it.txId }
        val here = all.mapTo(HashSet()) { it.txId }
        val given = ledger.compensated(all.filter { it.qty < 0 }.map { it.ref }).filterValues(here::contains)
        val givers = given.values.toHashSet()
        lasting(all.filterNot { it.ref in given || it.qty > 0 && it.txId in givers })
    }

    /** The same, of a place somebody's loss is counted from. */
    fun wholeStore(at: Holder, formId: Long): List<LedgerEntry> = storeRows(at, formId) ?: emptyList<LedgerEntry>().also { cut += formId }
}

/** So many of one form on their way; `via` is what they went through. */
internal class Load(val formId: Long, val qty: Int, val via: List<Gate> = emptyList()) {
    fun of(n: Int) = Load(formId, n, via)

    fun through(key: Any, whole: Int) = Load(formId, qty, via + Gate(key, whole))
}

/** How they left the last place: which one, where that is known, in what transaction and when. */
class Leaving(val from: Holder? = null, val txId: Long = 0, val at: Long = 0)

/** One form gone from one place to another. */
internal data class Hop(val from: Holder, val to: Holder, val formId: Long)

/**
 * Finds where what left a place is now. A player holding it is the end; a dropped pile is followed through what it did,
 * what still lies there first, then merges and pickups in the order they happened; a hopper, a chest or a mob that took
 * it, through what it gave up since. [back] is how much of each hop this same rollback undoes at its far end.
 */
internal class Tracer(
    val histories: Histories,
    val spent: Spent = Spent(),
    val back: Map<Hop, Int> = emptyMap(),
    // What the ways found are claimed from.
    val whole: Spent = spent,
) {

    /**
     * One for everything looked for beside: each finds what the others before it have not, so that together they can cover
     * what they are all short of.
     */
    val beside by lazy { aside() }

    /** One that finds nothing this one has found already, and takes nothing from what this one is still to find. */
    fun aside() = Tracer(histories, spent.copy(), back, whole)

    private fun found(taker: Taker, load: Load, since: Long = 0) =
        Owed(taker, load.formId, load.qty, Trail(ways = listOf(Way(load.qty, load.via, whole))), since)

    fun trace(lead: Holder, load: Load, leaving: Leaving = Leaving(), hops: Int = 0): List<Owed> {
        val to = wholeOf(lead)
        val left = load.of(load.qty - undoneThere(leaving.from, to, load))
        return when {
            // From slot to slot of one place it went nowhere.
            left.qty <= 0 || leaving.from == to -> emptyList()
            lead is PlayerHolder -> listOf(found(Carrier(lead.uuid), left, leaving.at))
            lead is ItemEntityRef -> if (hops < MAX_HOPS) outOfPile(lead, left, leaving, hops) else emptyList()
            lead is Container || lead is EntitySlot -> intoStore(to, left, leaving, hops)
            else -> emptyList()
        }
    }

    /** Where so much of what a player let go of since then went. */
    fun letGo(player: UUID, load: Load, since: Long): List<Owed> {
        val found = ArrayList<Owed>()
        val hands = PlayerInv(player, 0)
        val outs = histories.handRows(player, load.formId, since)
            .filter { it.qty < 0 && (it.counterparty is ItemEntityRef || keptIn(it.counterparty, player)) }
        // What came back of it, the last of it first, the debt is without already.
        for (out in outs.asReversed()) {
            val back = undoneThere(hands, wholeOf(out.counterparty), load.of(maxOf(0, -out.qty - spent.of(out.ref))))
            spent.take(out.ref, -out.qty, back)
        }
        for (out in outs) {
            val n = spent.take(out.ref, -out.qty, load.qty - found.sumOf { it.qty })
            if (n > 0) found += trace(out.counterparty, load.of(n).through(out.ref, -out.qty), Leaving(null, out.txId, out.timestamp))
        }
        return found
    }

    /** A pile as a whole: what it was born with. */
    fun wholePile(pile: UUID): List<Owed> {
        val births = birthsOf(histories.rowsOf(ItemEntityRef(pile)))
        val formId = births.firstOrNull()?.itemFormId ?: return emptyList()
        return trace(ItemEntityRef(pile), Load(formId, births.sumOf { it.qty }))
    }

    private fun undoneThere(from: Holder?, to: Holder, load: Load): Int {
        val hop = Hop(from ?: return 0, to, load.formId)
        // Out of a player's hands it is by whichever slot of theirs.
        if (from !is PlayerHolder) return spent.take(hop, back[hop] ?: 0, load.qty)
        var left = load.qty
        for ((one, n) in back) if (one.copy(from = from) == hop && one.from.isOf(from.uuid)) left -= spent.take(one, n, left)
        return load.qty - left
    }

    private fun outOfPile(pile: ItemEntityRef, load: Load, leaving: Leaving, hops: Int): List<Owed> {
        val all = histories.rowsOf(pile, load.formId)
        val rows = all.filter { it.itemFormId == load.formId }
        val whole = rows.sumOf { it.qty }
        val lying = spent.take(pile.uuid, whole, load.qty)
        return buildList {
            val spot = all.firstNotNullOfOrNull { it.spot ?: it.counterparty.block }
            if (lying > 0) add(found(Lying(pile.uuid, spot), load.of(lying).through(pile.uuid, whole)))
            // Not what was picked up before it merged in here.
            val (before, since) = rows.sortedBy { it.txId }.partition { it.txId < leaving.txId }
            var left = load.qty - lying
            addAll(outsOf(pile, load.of(left), since, hops) { left -= it })
            // It lies here all the same, where what lies was counted for a load that came earlier: that one went earlier too.
            // Of those the last: who came for it before any of it was here took none.
            addAll(outsOf(pile, load.of(minOf(left, whole)), before.asReversed(), hops))
        }
    }

    private fun intoStore(at: Holder, load: Load, leaving: Leaving, hops: Int): List<Owed> {
        val rows = histories.storeRows(at, load.formId).takeIf { hops < MAX_HOPS } ?: return listOf(found(Stored(at), load))
        // What came the same way after it is part of the same load, not somebody else's.
        return outOfStore(at, load, rows, hops) {
            val sameLoad = if (leaving.from == Void) it.cause == Cause.ROLLBACK else it.qty > 0
            it.txId > leaving.txId && !(sameLoad && wholeOf(it.counterparty) == leaving.from)
        }
    }

    /**
     * What a container or an entity gave up of a load since is followed to whoever took it, newest deposits first out
     * (what others put in after counts against it), and the rest is still in there. [counts] says which rows are after it.
     */
    fun outOfStore(at: Holder, load: Load, rows: List<LedgerEntry>, hops: Int = 0, counts: (LedgerEntry) -> Boolean): List<Owed> {
        settleReturns(at, load.formId, rows)
        return buildList {
            // What another deposit's share of the losses already took is still in there for this one.
            var left = load.qty
            // What was put in after something was taken out was not there to be taken.
            var others = 0
            for ((row, n) in histories.lastingAt(at, load.formId, rows)) if (counts(row)) {
                others += n
                if (others < 0) addAll(outsOf(at, load.of(minOf(left, -others)), listOf(row), hops) { left -= it })
                others = maxOf(0, others)
            }
            if (left > 0) add(found(Stored(at), load.of(left)))
        }
    }

    // By [rows] in the order they come.
    // Each posting out of a place is spent once, however many loads went in before it. [gone] hears how much of the load left.
    private fun outsOf(from: Holder, load: Load, rows: List<LedgerEntry>, hops: Int, gone: (Int) -> Unit = {}): List<Owed> = buildList {
        spent.share(rows.filter { it.qty < 0 }, load.qty) { out, n ->
            gone(n)
            if (out.counterparty == Void && out.cause in INTO_HANDS) return@share
            if (out.counterparty == Void) {
                val again = histories.laidAgain(out, n)
                for ((pile, some) in again) addAll(trace(pile, load.of(some), Leaving(at = out.timestamp), hops + 1))
                val rest = n - again.sumOf { it.second }
                val last = (from as? ItemEntityRef)?.uuid ?: (from as? EntitySlot)?.uuid ?: NOBODY
                // What a command took can come back: whoever answers for it says so along the way it went.
                val lost = if (out.commandTaken) load.of(rest).through(out.ref, -out.qty) else null
                val nobody = Vanished(last, histories.paidFor(out))
                if (rest > 0) add(if (lost != null) found(nobody, lost) else Owed(nobody, load.formId, rest))
            } else {
                val leaving = Leaving(from, out.txId, out.timestamp)
                addAll(trace(out.counterparty, load.of(n).through(out.ref, -out.qty), leaving, hops + 1))
            }
        }
    }

    // A player who took some out and put it back later took nothing: their withdrawal is settled by the
    // return, once per container, so a later taker is the one followed.
    private fun settleReturns(at: Holder, formId: Long, rows: List<LedgerEntry>) {
        if (!spent.first(at to formId)) return
        val outs = HashMap<UUID, ArrayDeque<LedgerEntry>>()
        for (row in rows.sortedBy { it.txId }) {
            val who = (row.counterparty as? PlayerHolder)?.uuid ?: continue
            val earlier = outs.getOrPut(who) { ArrayDeque() }
            if (row.qty < 0) earlier.addLast(row)
            var back = row.qty
            while (back > 0 && earlier.isNotEmpty()) {
                val out = earlier.last()
                back -= spent.take(out.ref, -out.qty, back)
                if (spent.of(out.ref) >= -out.qty) earlier.removeLast()
            }
        }
    }
}

// Whose loss it was when a container's own use of it made an end of it, fuel burnt or a potion brewed; whose a debt is that only
// stands for what lies in the world, or what an undoing puts there out of nothing.
internal val NOBODY = UUID(0, 0)

internal fun birthsOf(rows: List<LedgerEntry>) = rows.filter { it.qty > 0 && it.cause != Cause.ITEM_MERGE }

// The packing of a broken box's contents is written at the end of the tick, the break itself at once.
private const val PACK_LAG_MILLIS = 1_000L

// What is taken out of a bundle in a player's hands is written by their next pass, not where it is settled.
private const val TAKE_LAG_MILLIS = 2_000L

// Enough of a player's slot history to find where they put things in one rollback's window.
private const val STASH_ROWS = 4096

// The ways a player makes one item out of others at a bench, whose result lands in their hands.
private val MAKING = setOf(Cause.CRAFT_RESULT, Cause.SMELT, Cause.STONECUTTER, Cause.SMITHING_TRANSFORM, Cause.ANVIL_COMBINE)

// The ways a player changes one item with the help of others: what comes out stands for that one, never for the dye or the ink.
private val CHANGING = setOf(Cause.DYE_ITEM, Cause.MAP_SCALE_LOCK, Cause.ENCHANT_APPLY) +
    setOf(Cause.GRINDSTONE, Cause.SMITHING_TRIM, Cause.LOOM, Cause.CARTOGRAPHY)

// What changes its type and stays what it was: dyed, or a book enchanted.
private val KINDS = listOf("shulker_box", "bundle", "book")

// The benches whose own slots hold what goes in, and whose result comes into the hands out of nothing. What they used up is
// in that result: no loss, or the item would be there twice.
private val INTO_HANDS = setOf(Cause.ANVIL_COMBINE, Cause.GRINDSTONE, Cause.SMITHING_TRANSFORM, Cause.SMITHING_TRIM) +
    setOf(Cause.STONECUTTER, Cause.LOOM, Cause.CARTOGRAPHY)

// A bench's inputs and what it made of them. The result is still in the hands, and its inputs given back as
// well would be the item twice; the result taken away would lose the inputs. Read neither way.
internal val STATIONS = MAKING + CHANGING + setOf(Cause.CRAFT_CONSUME, Cause.CRAFT_REMAINDER, Cause.BREW, Cause.ENCHANT_LAPIS_CONSUME) +
    setOf(Cause.BOOK_COPY, Cause.BANNER_DUPLICATE, Cause.MAP_CLONE)

// What was in a place goes out of it whole.
private val BREAKING = setOf(Cause.CONTAINER_BREAK_DROP, Cause.CONTAINER_BREAK_PACK)

/**
 * What is owed for what a rollback gave back: the slot postings it put back, followed to whoever holds
 * them, and what fell out of a block it put back. Only a break whose every position came back gives up
 * its drops: an explosion's drops cannot be told apart by position, and half a crater does not entitle
 * anyone to all of it. Two losses that ended in one place share it through `spent`. `paid` hears of what a taker owed that
 * this same rollback took back out of a place of theirs. Off the region thread: it reads the ledger.
 */
internal fun owedFor(
    ledger: RocksItemLog,
    tally: Tally,
    spent: Spent = Spent(),
    paid: (Owed, Share, from: Holder) -> Unit = { _, _, _ -> },
): List<Owed> {
    val claims = Claims(ledger, tally, spent)
    val all = merged(claims.all())
    for (item in all) for ((share, from) in item.shares.paid) paid(item, share, from)
    return all.mapNotNull(claims::standing)
}

/** What a rollback gave back, as so much asked of whoever has it. */
private class Claims(private val ledger: RocksItemLog, private val tally: Tally, spent: Spent) {
    private val given = tally.traces.filter { it.qty > 0 }
    private val takenBack = tally.traces.filter { it.qty <= 0 }
    private val tracer = Tracer(Histories(ledger, tally.since), spent, undoneHops(takenBack))
    private val trails = Trails(ledger, tracer)
    private val undone = tally.undone.toHashSet()
    private val emptied = undone - tally.kept
    private val commanded = Commanded(tally.births).also { it.even(spent) }

    // From when they got it: what they gave away before that was not this.
    fun all(): List<Owed> = (settled() + slots() + piles() + drops() + made()).map {
        val undated = it.taker is Carrier && it.qty > 0 && it.since <= 0
        if (undated) Owed(it.taker, it.formId, it.qty, it.trail, tally.since, it.shares) else it
    }

    // Taken back out of a container a player had put it into: that much of what the player owes is
    // already back, and taking it from their hands as well would take their own.
    private fun settled(): List<Owed> = takenBack.mapNotNull { one ->
        val payer = one.lead as? PlayerHolder ?: return@mapNotNull null
        val own = one.left.from?.let { listOf(Share(wholeOf(it), one.qty)) }.orEmpty()
        Owed(Carrier(payer.uuid), one.formId, one.qty).answering(Shares(own))
    }

    // A hopper moves one at a time: a hundred postings along one hop are one load.
    private fun slots(): List<Owed> =
        given.groupBy { Triple(it.left.from?.let(::wholeOf), wholeOf(it.lead), it.formId) }.flatMap { (hop, all) ->
            val (from, to, formId) = hop
            val left = Leaving(from, all.minOf { it.left.txId }, all.minOf { it.left.at })
            val found = tracer.trace(to, Load(formId, all.sumOf { it.qty }), left)
            if (from == null) found else found.map { it.at(from) }
        }

    // What fell out of what came back, as a whole pile each: what it was born with is what it owes. A pile
    // a slot posting already leads to is followed there and not twice.
    private fun piles(): List<Owed> {
        val led = given.mapNotNullTo(HashSet()) { (it.lead as? ItemEntityRef)?.uuid }
        return tally.piles.distinctBy { it.pile }.filter { it.pile !in led }
            .flatMap { fell -> tracer.wholePile(fell.pile).map { it.at(fell.place) } }
    }

    private fun drops(): List<Owed> = dropsOf(ledger, tally).flatMap { (drop, places) ->
        val shares = Shares(places)
        tracer.trace(drop.holder, Load(drop.itemFormId, drop.qty)).map { it.came(shares.take(it.qty)) }
    }

    // A pile it was put on may be somebody's: only as much as the command made, and of nobody who had theirs before that.
    private fun made(): List<Owed> = commanded.made.flatMap { (birth, qty) ->
        tracer.trace(birth.holder, Load(birth.itemFormId, qty), Leaving(txId = birth.txId)).map { it.at(birth.holder) }
    }

    // What nobody has any more cannot be taken back from anybody, nor what went with a container this same rollback
    // took away. What a carrier set as blocks it takes away is back already.
    fun standing(item: Owed): Owed? {
        val gone = item.taker is Vanished || (item.taker as? Stored)?.at?.block in emptied
        val carrier = (item.taker as? Carrier)?.player
        return if (item.qty <= 0 || gone) null else if (carrier == null) item else heldBy(carrier, item)
    }

    private fun heldBy(carrier: UUID, item: Owed): Owed? {
        val placed = trails.placedInto(carrier, item.formId, tally.since, undone)
        // ponytail: what a carrier set as blocks this rollback takes away answers for nothing on record. Undone where they
        // stood it comes back there; undone without it, the carrier is that much short.
        item.shares.take(placed)
        val qty = item.qty - placed
        return if (qty <= 0) null else trails.pursue(carrier, item.formId, qty, item.since).answering(item.shares)
    }
}

// The piles born of the breaks whose every position came back, each with the positions it answers for: those that gave up the
// same item first, then the others, one each; what fell beyond that is the first one's.
private fun dropsOf(ledger: RocksItemLog, tally: Tally): List<Pair<LedgerEntry, List<Share>>> {
    val restored = tally.restored.toHashSet()
    return tally.breaks.distinctBy { it.txId }.map(ledger::transactionEntries)
        .filter { whole -> restored.containsAll(whole.filter { it.qty < 0 }.mapNotNull { it.holder as? WorldBlock }) }
        .flatMap { whole ->
            val from = whole.filter { it.qty < 0 && it.holder is WorldBlock }
            val spent = Spent()
            whole.filter { it.holder is ItemEntityRef && it.qty > 0 }.map { drop ->
                val shares = ArrayList<Share>()
                val alike = from.sortedBy { it.itemFormId != drop.itemFormId }
                val covered = spent.share(alike, drop.qty) { at, n -> shares += Share(at.holder, n) }
                if (covered < drop.qty) from.firstOrNull()?.let { shares += Share(it.holder, drop.qty - covered) }
                drop to shares
            }
        }
}

// What the rollback took out again at the far end of a hop: it is back, and is not looked for past there.
private fun undoneHops(takenBack: List<Trace>): Map<Hop, Int> {
    val hops = HashMap<Hop, Int>()
    for (one in takenBack) one.left.from?.let { at -> hops.merge(Hop(wholeOf(one.lead), wholeOf(at), one.formId), -one.qty, Int::plus) }
    return hops
}

/**
 * What a player who was offline owes, followed as a rollback run while they were online would follow it,
 * from when its window opened; only what is nowhere to be found is forgiven. What somebody else has back already is looked
 * for past what they passed on as well, and so is what an undoing takes: it was put back where it lay, or was given to who
 * had paid, for the debt. What was only taken away from them, or no record says which, is not.
 */
internal fun trailsOf(ledger: RocksItemLog, player: UUID, owed: List<OwedItem>): Map<OwedItem, Owed> {
    val debts = owed.filter { it.qty > 0 }
    val since = debts.minOfOrNull { it.since } ?: 0
    val trails = Trails(ledger, Tracer(Histories(ledger, since), Spent(ledger.asked())))
    val undoings = ledger.runs().filter { it.undid.isNotEmpty() }.mapTo(HashSet()) { it.start }
    return debts.associateWith { item ->
        val shares = item.debt.answer?.shares.orEmpty()
        val returned = item.debt.answer?.run in undoings || shares.any { (it.place as? PlayerHolder)?.uuid != player }
        val followed = if (returned) trails::pursue else trails::follow
        followed(player, item.formId, item.qty, item.since).answering(Shares(shares))
    }
}

/** Finds where an item a player took went from their hands. Off the region thread: it reads the ledger. */
internal class Trails(private val ledger: RocksItemLog, private val tracer: Tracer) {
    /** What a player owes, with where they put it and what they made of it since the window opened. */
    fun follow(player: UUID, formId: Long, qty: Int, since: Long): Owed = followed(player, Load(formId, qty), Search(since, onward = false))

    /** [follow], and past what they let go of since to whoever has it: a pile picked up, a chest somebody else emptied. */
    fun pursue(player: UUID, formId: Long, qty: Int, since: Long): Owed = followed(player, Load(formId, qty), Search(since, onward = true))

    // From when on, whether also past what they let go of, and the forms looked for on the way here already: nine nuggets made
    // of an ingot may become an ingot again.
    private class Search(val since: Long, val onward: Boolean, val forms: MutableSet<Long> = HashSet())

    private fun followed(player: UUID, load: Load, search: Search, ways: List<Way> = emptyList()): Owed {
        search.forms += load.formId
        val found = PutAway(ledger, tracer, player, load.formId, search.since)
        val passed = if (search.onward) {
            passedBy(player, load, search.since, found) + found.others.map { onto(it, load) }
        } else {
            emptyList()
        }
        val trail = Trail(found.stashes, conversionsOf(player, load, search), found.piles, passed, ways)
        return Owed(Carrier(player), load.formId, load.qty, trail, search.since)
    }

    // As much as is owed, though their hands and the `places` they put it into are asked first: so nothing of it is
    // spent, or another's loss would find it taken where nobody took it: whoever comes to need it claims it then.
    private fun passedBy(player: UUID, load: Load, since: Long, put: PutAway): List<Owed> {
        if (since <= 0) return emptyList()
        // First what is left of it by those looked for before, as if none of them had any in hand; then whatever there is, for
        // where one of them did. The ways of both are the same, and nothing is claimed along them twice.
        val found = listOf(tracer.beside, tracer.aside()).map { merged(pastStashes(it.letGo(player, load, since), put)) }
        val passed = found.flatten()
            .filter { it.taker != Carrier(player) && it.taker !is Vanished }
            .groupBy { it.taker }.values.map { both -> merged(both).single().of(both.maxOf { one -> one.qty }) }
        // What a command took off the pile they let go of is theirs to answer for, as far as nothing else is there to: undone,
        // it does not come back a second time.
        val gone = found.first().filter { it.taker is Vanished }
        val elsewhere = passed.filter { (it.taker as? Stored)?.at !in put.places }.sumOf { it.qty }
        var short = if (gone.isEmpty()) 0 else load.qty - elsewhere - tracer.histories.booked(player, load.formId, put.places)
        for (one in gone) if (short > 0) short -= one.claim(minOf(short, one.qty)).sumOf { (_, n) -> n }
        return passed.map { onto(it, load) }
    }

    // What lies where they put it themselves is looked for there already: but for what came there another way as well, through
    // a hopper, as much as there is of it past that.
    private fun pastStashes(found: List<Owed>, put: PutAway): List<Owed> {
        val stored = found.filter { (it.taker as? Stored)?.at in put.places }.groupBy { (it.taker as Stored).at }
        val past = stored.flatMap { (at, all) ->
            var left = all.sumOf { it.qty } - put.stashes.filter { it.at == at && it.inside == null }.sumOf { it.most }
            all.filter { one -> one.trail.ways.all(Way::onward) }
                .map { one -> one.of(minOf(one.qty, maxOf(left, 0))).also { left -= it.qty } }
        }
        return found - stored.values.flatten().toSet() + past.filter { it.qty > 0 }
    }

    // Where the next one put it, but for what is in a bundle: that is followed as it is.
    private fun onto(item: Owed, load: Load): Owed {
        val next = (item.taker as? Carrier)?.takeIf { item.trail.inside == null } ?: return item
        return followed(next.player, load.of(item.qty), Search(item.since, onward = false), item.trail.ways)
    }

    /** How many of the item a player set as blocks since then, at positions among `undone`. */
    fun placedInto(player: UUID, formId: Long, since: Long, undone: Set<WorldBlock>): Int {
        if (since <= 0 || undone.isEmpty()) return 0
        return tracer.histories.handRows(player, formId, since).filter { it.qty < 0 && it.counterparty in undone }.sumOf { -it.qty }
    }

    // What a player made of this item since then: each result that reached their hands, by the result's own transaction, and
    // where it went in its turn. Nine diamonds into a block is a block that stands for nine of them, a block into nine
    // diamonds is nine that stand for it.
    private fun conversionsOf(player: UUID, load: Load, search: Search): List<Conversion> {
        if (search.since <= 0) return emptyList()
        val (results, whole) = madeBy(player, search.since)
        val ways = results.distinctBy { Triple(it.txId, it.itemFormId, it.cause) }.mapNotNull { result ->
            val all = ledger.transactionEntries(result)
            val used = all.filter { it.qty < 0 && it.itemFormId == load.formId }.sumOf { -it.qty }
            val made = all.filter { it.qty > 0 && it.itemFormId == result.itemFormId && it.cause == result.cause }.sumOf { it.qty }
            val stands = used > 0 && (result.cause !in CHANGING || sameItem(load.formId, result.itemFormId))
            if (stands) Conversion(result.itemFormId, used, made) else null
        }
        return ways.groupBy { it.made }.filterKeys(search.forms::add).map { (form, all) ->
            Conversion(all, followed(player, Load(form, Conversion(all, Trail(), whole).outOf(load.qty)), search).trail, whole)
        }
    }

    // And whether that is all of it.
    private fun madeBy(player: UUID, since: Long): Pair<List<LedgerEntry>, Boolean> {
        fun making(row: LedgerEntry) = row.cause in MAKING || row.cause in CHANGING
        val (made, had) = tracer.histories.anyHandRows(player, since).filter { it.qty > 0 }.partition(::making)
        // Taken out of the result slot afterwards: the making is that slot's row. A menu nobody owns (a plugin's window) and
        // the void keep no rows of their own to look in.
        val pages = had.filter { it.counterparty !is PlayerHolder && it.counterparty.addressable }
            .groupBy { it.counterparty to it.itemFormId }.map { (from, gains) ->
                val (station, form) = from
                ledger.holderPage(station, since, gains.maxOf { it.timestamp }, limit = STORE_ROWS, keep = {
                    making(it) && it.qty > 0 && it.itemFormId == form && (it.actor == null || it.actor == player)
                }, steps = STORE_STEPS)
            }
        return (made + pages.flatMap { it.entries }).distinctBy { it.ref } to
            (player !in tracer.histories.busy && pages.all { it.complete && it.unreadable == 0 })
    }

    // One and the same, changed: of the same kind, whatever its colour, and a book also with a charm on it.
    private fun sameItem(before: Long, after: Long): Boolean {
        val (one, other) = listOf(before, after).map { form -> itemTypeIdOf(ledger.form(form) ?: return false) }
        return one == other || kindOf(one).let { it != null && it == kindOf(other) }
    }

    private fun kindOf(type: Int): String? = ledger.registries.keyOf(RegistryNamespace.ITEM_TYPE, type)
        ?.let { name -> KINDS.firstOrNull { name == "minecraft:$it" || name.endsWith("_$it") } }
}

/** A shulker box broken at [at] with loot in it, by its [rows] there. */
private class Pack(val at: Container, val box: UUID, val rows: List<LedgerEntry>) {
    val txId = rows.minOf { it.txId }
    val time = rows.first().timestamp
    val qty = -rows.sumOf { it.qty }
}

/** Somebody who has taken [n] more out of a bundle than they put into it and have been asked for, [since] then, first by [ref]. */
private class Took(val who: UUID, val n: Int, val since: Long, val ref: PostingRef)

/** [n] of a loss are in the bundle or the box of that name; all the losses share the [gate] and the [room]. */
private class Packed(val name: UUID, val n: Int, val gate: Gate, val room: Room)

/** Who had a bundle or a shulker box itself, and where it went from them. */
private class Bearers(private val ledger: RocksItemLog, private val tracer: Tracer) {
    /** Past everybody who had the bundle or the box of that name and let go of it: each may have put it where another took it. */
    fun nowOf(name: UUID, item: Owed, since: Long, past: Set<UUID> = emptySet()): List<Owed> {
        val who = (item.taker as? Carrier)?.player?.takeIf { it !in past } ?: return listOf(item)
        val last = lastOf(name, who, since, Long.MAX_VALUE)
        if (last == null || last.qty > 0) return listOf(item)
        val left = Leaving(null, last.txId, last.timestamp)
        return Tracer(tracer.histories).trace(last.counterparty, Load(last.itemFormId, 1), left)
            .flatMap { nowOf(name, it, since, past + who) }
    }

    /** Whether a rollback took [row] out of it as [party] paid, who had it by then. */
    fun outOf(name: UUID, party: Party, row: LedgerEntry) = row.timestamp - party.at in 0..TAKE_LAG_MILLIS && had(party, name)

    // Whether it was in their hands as they paid.
    private fun had(party: Party, name: UUID): Boolean {
        val who = (party.who as? PlayerHolder)?.uuid ?: return false
        return lastOf(name, who, 0, party.at).let { it != null && it.qty > 0 }
    }

    // The last time they got that bundle or box itself or let go of it, by all that is theirs: their ender chest and their grid
    // as well. Changed in hand, it goes and comes at once.
    private fun lastOf(name: UUID, who: UUID, from: Long, to: Long): LedgerEntry? {
        val own = listOf(PlayerInv(who, 0), PlayerEquip(who, 0), PlayerCursor(who), PlayerEnder(who, 0), EntitySlot(who, 0))
        return own.flatMap { hand ->
            val ours = { row: LedgerEntry -> ledger.form(row.itemFormId)?.let(NestedItems::ownerIn) == name }
            ledger.holderPage(hand, from, to, reverse = true, limit = STASH_ROWS, keep = ours, steps = STORE_STEPS).entries
        }.filter { !it.counterparty.isOf(who) }.maxWithOrNull(compareBy({ it.txId }, { it.qty }))
    }
}

/**
 * How many of what is in a bundle or a shulker box are a player's loot. Others may have theirs in it besides, and what rollbacks
 * took out of it since on this player's account is there no more.
 */
private class Inside(
    private val ledger: RocksItemLog,
    private val tracer: Tracer,
    private val player: UUID,
    private val formId: Long,
) {
    val bearers = Bearers(ledger, tracer)

    /** By the bundle's own rows; [held] is what one loss knows of. */
    fun inBundle(name: UUID, held: Int): Packed? {
        val page = rowsIn(name) { it.cause != Cause.ROLLBACK && it.counterparty.isOf(player) }
        // The first of them, which stays the first whatever is put in after a rollback asked for some.
        val key = page.entries.firstOrNull { it.qty > 0 }?.ref ?: return null
        val put = if (page.complete) maxOf(held, page.entries.sumOf { it.qty }) else held
        return packed(name, held, put - takenOut(name), key)
    }

    /** Who else has taken more out of that bundle than they put into it, and how much of it since [from], when some of it was loot. */
    fun takersOf(name: UUID, from: Long): List<Took> {
        val byWhom = rowsIn(name) { it.cause != Cause.ROLLBACK && it.counterparty is PlayerHolder }.entries
            .groupBy { (it.counterparty as PlayerHolder).uuid }
        // What they were asked for is on the account of whoever had put it in.
        val puts = byWhom.values.flatten().filter { it.qty > 0 }.mapTo(HashSet()) { it.ref }
        val back = rowsIn(name) { it.cause == Cause.ROLLBACK && it.qty < 0 }.entries
        return (byWhom - player).mapNotNull { (who, rows) ->
            val later = rows.filter { it.timestamp >= from }
            val n = -maxOf(rows.sumOf { it.qty }, later.sumOf { it.qty }) - paidBy(name, who, puts, back)
            if (n <= 0) null else Took(who, n, later.first { it.qty < 0 }.timestamp, rows.first { it.qty < 0 }.ref)
        }
    }

    // Of what was put in by [puts]; but for what a rollback took [back] out of the bundle while they had it.
    private fun paidBy(name: UUID, who: UUID, puts: Set<PostingRef>, back: List<LedgerEntry>): Int {
        val paid = tracer.histories.settled.values.flatten().map { it.share to it.party }
            .filter { (share, party) -> share.qty > 0 && share.got in puts && party.who.isOf(who) }
        val within = back.filter { row ->
            paid.any { (_, party) -> party.ref == row.ref || party.ref == null && bearers.outOf(name, party, row) }
        }
        return maxOf(0, puts.sumOf { tracer.whole.of(who to it) } + within.sumOf { it.qty })
    }

    /** [theirs] of what [pack] put into a box, where nobody puts anything in until it is set down again, not before [until]. */
    fun inBox(pack: Pack, theirs: Int, until: Long): Packed? {
        val first = pack.rows.first()
        val key = ledger.transactionEntries(first).firstOrNull { it.holder is Nested && it.itemFormId == formId }?.ref ?: first.ref
        return packed(pack.box, theirs, theirs - takenOut(pack.box, first.timestamp, until), key)
    }

    /** Each time a box was broken at [at] with some of it inside. */
    fun packsAt(at: Container, since: Long): List<Pack> = ledger.holderPage(at, since, Long.MAX_VALUE, limit = STASH_ROWS, keep = {
        it.cause == Cause.CONTAINER_BREAK_PACK && it.qty < 0 && it.itemFormId == formId && it.counterparty is Nested
    }, steps = STORE_STEPS).entries.groupBy { (it.counterparty as Nested).ownerId to it.timestamp }
        .map { (key, rows) -> Pack(at, key.first, rows) }

    /** Each time a box was set down again with some of it inside, since it was first broken. */
    fun setDownAgain(box: UUID, packed: Long): List<LedgerEntry> =
        rowsIn(box, packed) { it.cause == Cause.CONTAINER_PLACE_UNPACK && it.qty < 0 && it.counterparty is Container }.entries

    private fun rowsIn(name: UUID, from: Long = 0, to: Long = Long.MAX_VALUE, keep: (LedgerEntry) -> Boolean): EntryPage {
        val ours = { row: LedgerEntry -> row.itemFormId == formId && keep(row) }
        return ledger.holderPage(Nested(name, 0), from, to, limit = STASH_ROWS, keep = ours, steps = STORE_STEPS)
    }

    // What was asked for of whoever else had it is known by the posting.
    private fun packed(name: UUID, held: Int, whole: Int, key: PostingRef): Packed? {
        val n = minOf(held, whole - tracer.whole.of(key))
        return if (n <= 0) null else Packed(name, n, Gate(key, whole), Room(n, key, tracer.whole, whole))
    }

    // What was taken for somebody else's loss was theirs, or is asked for by the posting already; what was laid back in is there.
    // Out of what a player held, a rollback notes only whom it took from and when: that is of somebody who had it by then.
    private fun takenOut(name: UUID, from: Long = 0, to: Long = Long.MAX_VALUE): Int {
        val back = rowsIn(name, from, to) { it.cause == Cause.ROLLBACK }.entries
        val rows = back.filter { it.qty < 0 }
        if (rows.isEmpty()) return 0
        // Undone, it is back in there, or in the hands of who had paid it.
        val laid = back.filter { it.qty > 0 }.mapTo(HashSet()) { it.txId }
        val undone = ledger.compensated(rows.map { it.ref }).filterValues(laid::contains)
        val paid = tracer.histories.settled.values.flatten().filter { it.formId == formId }.groupBy { it.party.ref }
        val byHand = paid[null].orEmpty().filter { !it.party.who.isOf(player) }
        val ours = rows.filter { row ->
            paid[row.ref]?.any { it.party.who.isOf(player) } ?: byHand.none { bearers.outOf(name, it.party, row) }
        }
        return -ours.filter { it.ref !in undone }.sumOf { it.qty }
    }
}

/**
 * What a player put into containers, entities, bundles and shulker boxes, wherever those are now: [places] are all they put
 * any into, [stashes] where some of it still is, [piles] the bundles and boxes with it that lie in the world, and [others]
 * who else has got one of those.
 */
private class PutAway(
    private val ledger: RocksItemLog,
    private val tracer: Tracer,
    private val player: UUID,
    private val formId: Long,
    private val since: Long,
) {
    val places: List<Holder>
    val stashes = ArrayList<Stash>()
    val piles = ArrayList<Boxed>()
    val others = ArrayList<Owed>()

    // How many of what each box was broken with were theirs, by the break.
    private val boxes = HashMap<UUID, TreeMap<Long, Int>>()
    private val inside = Inside(ledger, tracer, player, formId)

    init {
        val put = placesOf()
        val setDown = followBoxes(put.filterIsInstance<Container>())
        places = (put + setDown).distinct()
        stashes += standing()
        followBundles()
    }

    // The containers and the entities a player put an item into since then, newest first, by their own slots' rows: what
    // left their hands, the cursor among them, into one. Their own chest, a barrel, a shulker box standing as a block, a
    // donkey's pack.
    private fun placesOf(): List<Holder> {
        if (since <= 0) return emptyList()
        return tracer.histories.handRows(player, formId, since).asReversed()
            .filter { it.qty < 0 && keptIn(it.counterparty, player) }
            .map { wholeOf(it.counterparty) }
            .distinct()
    }

    private fun standing(): List<Stash> {
        return places.map { at ->
            // This same rollback may take some of it out there itself.
            val back = tracer.back.filterKeys { it.to == at && it.formId == formId && it.from.isOf(player) }.values.sum()
            Stash(at, Room(leftIn(at) - back, Triple(player, at, formId), tracer.whole))
        }.filter { it.most > 0 }
    }

    // What they put in before the transaction [until] and have not had out again: past that, what lies there is others', and in
    // the chest they stole it from just given back. What an earlier rollback gave back is as if it never moved, and what one took
    // out, [taken], as if they had, but for what is on record as another's: of an undoing undone nothing says whose it was.
    private fun leftIn(at: Holder, until: Long = Long.MAX_VALUE): Int {
        val whole = tracer.histories.storeRows(at, formId)?.sortedBy { it.txId } ?: return -tracer.histories
            .handRows(player, formId, since).filter { wholeOf(it.counterparty) == at && it.txId < until }.sumOf { it.qty }
        val others = tracer.histories.settled[at].orEmpty().filterNot { it.party.who.isOf(player) }.mapNotNullTo(HashSet()) { it.party.ref }
        val rows = whole.filter { it.txId < until }
        val unpacked = HashMap<Pair<UUID, Long>, Int>()
        // Of what a rollback took out of here, what its undoing gave into somebody's hands has left all the same.
        val here = rows.mapTo(HashSet()) { it.txId }
        val given = ledger.compensated(rows.map { it.ref }).filterValues(here::contains)
        val givers = given.values.toHashSet()
        val taken = rows.filter { it.cause == Cause.ROLLBACK && it.qty < 0 && it.ref !in others && it.txId !in givers }
            .mapTo(HashSet()) { it.ref }
        var all = tracer.histories.booked(listOf(at), formId) - whole.sumOf { it.qty }
        var left = 0
        for ((row, n) in lasting(rows, except = player)) {
            // What was given back, and what gave it, are to the rest of what lay there as if they never were.
            if (row.ref !in given && row.txId !in givers) all += n
            if (row.timestamp >= since && row.ref !in given) left += theirsOf(row, left, taken, unpacked)
            // Others had theirs out as well: what lies there since then is not it.
            left = minOf(left, maxOf(all, 0))
        }
        return left
    }

    // How many more of theirs there are with [row], where [left] were: of what came out of a box, as many as went into it as it was
    // last broken.
    private fun theirsOf(row: LedgerEntry, left: Int, taken: Set<PostingRef>, unpacked: MutableMap<Pair<UUID, Long>, Int>): Int {
        if (row.counterparty.isOf(player) || row.ref in taken) return row.qty
        // What was in a place that is broken goes out of it whole.
        if (row.cause in BREAKING) return if (row.qty < 0) minOf(0, -left) else row.qty
        val box = (row.counterparty as? Nested)?.ownerId
        val (pack, theirs) = boxes[box]?.lowerEntry(row.txId) ?: return 0
        val rest = unpacked[checkNotNull(box) to pack] ?: theirs
        return minOf(rest, row.qty).also { unpacked[box to pack] = rest - it }
    }

    // A box set down again is a container like any other, one put away as an item is looked into where it was put, and a box
    // left lying is a pile to take the loot out of. One back in the carrier's own hands is emptied there. Where they stand.
    private fun followBoxes(put: List<Container>): List<Container> {
        val setDown = ArrayList<Container>()
        val packs = ArrayList<Pack>()
        val unpacked = HashMap<UUID, Long>()
        // How many times over a box was set down is counted for each chest by itself: they may be many.
        val queue = ArrayDeque(put.map { it to 0 })
        val seen = HashSet(put)
        while (queue.isNotEmpty()) {
            val (stash, hops) = queue.removeFirst()
            val here = inside.packsAt(stash, since).also(packs::addAll)
            for ((box, all) in here.groupBy { it.box }) {
                val again = inside.setDownAgain(box, all.minOf { it.time })
                if (again.isNotEmpty()) unpacked.merge(box, again.maxOf { it.txId }, ::maxOf)
                val stands = again.map { (it.counterparty as Container).copy(slot = 0) }
                setDown += stands
                if (hops < MAX_HOPS) queue += stands.filter(seen::add).map { it to hops + 1 }
            }
        }
        fillBoxes(packs.sortedBy { it.txId }, unpacked)
        return setDown
    }

    // Break by break as they came: what was theirs in a box as it was set down is what was as it had been broken before. The
    // last break of one that was not set down since says how much of it is in the box now.
    private fun fillBoxes(packs: List<Pack>, unpacked: Map<UUID, Long>) {
        val next = HashMap<UUID, Long>()
        val until = packs.asReversed().associateWith { pack -> next.put(pack.box, pack.time) ?: Long.MAX_VALUE }
        for (pack in packs) {
            val theirs = inside.inBox(pack, minOf(pack.qty, leftIn(pack.at, pack.txId)), until.getValue(pack))
            boxes.getOrPut(pack.box, ::TreeMap)[pack.txId] = theirs?.n ?: 0
            val lies = theirs != null && (unpacked[pack.box] ?: 0) < pack.txId
            if (lies) for (now in boxNow(pack.box, pack.at, pack.time)) nowAt(now, checkNotNull(theirs))
        }
    }

    // The box a break dropped is born in the transaction its position gave it up in, and followed from there
    // to where it is.
    private fun boxNow(box: UUID, at: Container, packed: Long): List<Owed> {
        val shell = ledger.holderEntries(WorldBlock(at.world, at.x, at.y, at.z), packed - PACK_LAG_MILLIS, packed, limit = 10)
            .lastOrNull { it.cause == Cause.BLOCK_DROP && it.qty < 0 } ?: return emptyList()
        return ledger.transactionEntries(shell).filter { it.holder is ItemEntityRef && it.qty > 0 }
            .flatMap { Tracer(tracer.histories).trace(it.holder, Load(it.itemFormId, it.qty)) }
            .flatMap { inside.bearers.nowOf(box, it, since) }
    }

    // A bundle leaves their hands as an item of its own, whose form bears its name; what is in it moves nowhere by the rows.
    private fun followBundles() {
        if (since <= 0) return
        val into = tracer.histories.handRows(player, formId, since).filter { it.counterparty is Nested }
        for ((bundle, all) in into.groupBy { (it.counterparty as Nested).ownerId }) {
            val packed = inside.inBundle(bundle, -all.sumOf { it.qty }) ?: continue
            // No more of it is there than there is of the item at all: the rest is in the hands it was taken out into.
            val there = minOf(packed.n, tracer.histories.booked(listOf(Nested(bundle, 0)), formId))
            for (now in inside.bearers.nowOf(bundle, Owed(Carrier(player), formId, 1), since)) nowAt(now, packed, there)
            for (took in inside.takersOf(bundle, all.minOf { it.timestamp })) {
                val way = Way(minOf(took.n, packed.n - there), listOf(Gate(took.ref, took.n), packed.gate), tracer.whole)
                carriedBy(took.who, way, since = took.since)
            }
        }
    }

    // It is there now as an item.
    private fun nowAt(item: Owed, packed: Packed, there: Int = packed.n) {
        val name = packed.name
        when (val now = item.taker) {
            is Lying -> piles += Boxed(now, packed.room)
            is Stored -> stashes += Stash(now.at, packed.room, name)
            is Vanished -> Unit
            // In their own hands it is emptied there.
            is Carrier -> if (now.player != player) carriedBy(now.player, Way(there, listOf(packed.gate), tracer.whole), name)
        }
    }

    private fun carriedBy(who: UUID, way: Way, inside: UUID? = null, since: Long = 0) {
        if (way.qty > 0) others += Owed(Carrier(who), formId, way.qty, Trail(ways = listOf(way), inside = inside), since)
    }
}
