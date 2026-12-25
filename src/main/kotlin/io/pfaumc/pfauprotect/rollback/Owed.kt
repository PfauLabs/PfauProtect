package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.EntryPage
import io.pfaumc.pfauprotect.storage.FormKey
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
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
// player is owed of it can only be given out of nothing, as it exists nowhere any more.
data class Vanished(val entity: UUID) : Taker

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
 * Where a carrier's loot went since the window opened. `stashes` are the containers and the entities they put it into,
 * newest first: what is not in their hands any more is looked for there, so a thief who put the loot in a chest of
 * their own does not keep it while the owner gets it back. `boxes` are the piles of the shulker boxes among
 * them that were broken and left lying, the loot still inside. `passed` is who has what they let go of, asked last:
 * what they still hold is likelier the loot than what they gave away. `ways` is how it got to the taker.
 */
class Trail(
    val stashes: List<Holder> = emptyList(),
    val conversions: List<Conversion> = emptyList(),
    val boxes: List<Lying> = emptyList(),
    val passed: List<Owed> = emptyList(),
    internal val ways: List<Way> = emptyList(),
) {
    val leads: Boolean get() = stashes.isNotEmpty() || boxes.isNotEmpty() || conversions.isNotEmpty() || passed.isNotEmpty()
}

/** A posting or a pile a load went through, and how much of it went there in all. */
internal class Gate(val key: Any, val whole: Int)

/**
 * One way `qty` of a loss came to who has it. `spent` is the whole rollback's: what two losses may each be looked for in is
 * asked for once between them, by the one that comes to need it first.
 */
class Way internal constructor(internal val qty: Int, private val gates: List<Gate>, private val spent: Spent) {
    /** The posting by which whoever has it got it, where it came out of a pile or a chest. */
    internal val got: PostingRef? get() = gates.lastOrNull()?.key as? PostingRef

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

/** What a carrier made of the item: so many of it went into each one `made`. */
class Conversion(val made: Long, val inputsEach: Int)

/** The same taker and form owed more than once, as one amount. */
internal fun merged(owed: List<Owed>): List<Owed> = owed.groupBy { it.taker to it.formId }.map { (key, all) ->
    val trails = all.map { it.trail }
    val trail = Trail(
        trails.flatMap { it.stashes }.distinct(),
        trails.flatMap { it.conversions }.distinctBy { it.made },
        trails.flatMap { it.boxes }.distinct(),
        trails.flatMap { it.passed },
        trails.flatMap { it.ways },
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

private fun keptIn(holder: Holder, player: UUID) = holder is Container || holder is EntitySlot && holder.uuid != player

/**
 * What the piles, entities and containers one rollback's items went through did, each read once. [since] is when its
 * window opened: what a container did before that says nothing of where the items are.
 */
internal class Histories(private val ledger: RocksItemLog, private val since: Long) {
    private val piles = HashMap<Holder, List<LedgerEntry>>()
    private val stores = HashMap<Pair<Holder, Long>, EntryPage>()

    /**
     * The forms a giving back is refused for, a history it rests on being cut short: a plan over part of it gives back
     * what is still somewhere, out of nothing.
     */
    val cut = HashSet<Long>()

    private val laid by lazy { ledger.laidSince(since) }

    /**
     * As much as [need] of what an earlier rollback, or a command, had taken off the ground by [out], as the piles the undoing
     * of that put down for it.
     */
    fun laidAgain(out: LedgerEntry, need: Int): List<Pair<Holder, Int>> {
        if (out.cause != Cause.ROLLBACK && !out.commandTaken || out.holder !is ItemEntityRef) return emptyList()
        var left = need
        return laid[out.ref].orEmpty().map { again -> again.party.who to minOf(left, -again.share.qty).also { left -= it } }
            .filter { (_, n) -> n > 0 }
    }

    fun rowsOf(pile: ItemEntityRef): List<LedgerEntry> = piles.getOrPut(pile) {
        val page = ledger.holderPage(pile, 0, Long.MAX_VALUE, limit = ENTITY_ROWS)
        if (!page.complete || page.unreadable > 0) page.entries.mapTo(cut) { it.itemFormId }.ifEmpty { cut += UNNAMED }
        page.entries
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

    /** How many of a form the ledger has in a player's hands and in the [places] they put it into. */
    fun booked(player: UUID, formId: Long, places: List<Holder>): Int {
        val form = FormKey(ledger.form(formId) ?: return 0)
        val hands = listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player), PlayerEnder(player, 0))
        return ledger.slotBalances(hands + places, Long.MAX_VALUE).values.sumOf { maxOf(0, it[form] ?: 0) }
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
    private val back: Map<Hop, Int> = emptyMap(),
    // What the ways found are claimed from.
    private val whole: Spent = spent,
) {

    /**
     * One for everything looked for beside: each finds what the others before it have not, so that together they can cover
     * what they are all short of.
     */
    val beside by lazy { aside() }

    /** One that finds nothing this one has found already, and takes nothing from what this one is still to find. */
    fun aside() = Tracer(histories, spent.copy(), whole = whole)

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
        for (out in histories.handRows(player, load.formId, since)) {
            if (out.qty > 0 || out.counterparty !is ItemEntityRef && !keptIn(out.counterparty, player)) continue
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
        return spent.take(hop, back[hop] ?: 0, load.qty)
    }

    private fun outOfPile(pile: ItemEntityRef, load: Load, leaving: Leaving, hops: Int): List<Owed> {
        val all = histories.rowsOf(pile)
        val rows = all.filter { it.itemFormId == load.formId }
        val whole = rows.sumOf { it.qty }
        val lying = spent.take(pile.uuid, whole, load.qty)
        return buildList {
            val spot = all.firstNotNullOfOrNull { it.spot ?: it.counterparty.block }
            if (lying > 0) add(found(Lying(pile.uuid, spot), load.of(lying).through(pile.uuid, whole)))
            // Not what was picked up before it merged in here.
            val (before, since) = rows.partition { it.txId < leaving.txId }
            var left = load.qty - lying
            addAll(outsOf(pile, load.of(left), since, hops) { left -= it })
            // It lies here all the same, where what lies was counted for a load that came earlier: that one went earlier too.
            addAll(outsOf(pile, load.of(minOf(left, whole)), before, hops))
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
        val later = rows.filter(counts)
        val lost = minOf(load.qty, maxOf(0, -later.sumOf { it.qty }))
        return buildList {
            // What another deposit's share of the losses already took is still in there for this one.
            var left = load.qty
            addAll(outsOf(at, load.of(lost), later, hops) { left -= it })
            if (left > 0) add(found(Stored(at), load.of(left)))
        }
    }

    // Each posting out of a place is spent once, however many loads went in before it. [gone] hears how much of the load left.
    private fun outsOf(from: Holder, load: Load, rows: List<LedgerEntry>, hops: Int, gone: (Int) -> Unit = {}): List<Owed> = buildList {
        spent.share(rows.filter { it.qty < 0 }.sortedBy { it.txId }, load.qty) { out, n ->
            gone(n)
            if (out.counterparty == Void) {
                val again = histories.laidAgain(out, n)
                for ((pile, some) in again) addAll(trace(pile, load.of(some), Leaving(at = out.timestamp), hops + 1))
                val rest = n - again.sumOf { it.second }
                val last = (from as? ItemEntityRef)?.uuid ?: (from as? EntitySlot)?.uuid ?: NOBODY
                // What a command took can come back: whoever answers for it says so along the way it went.
                val lost = if (out.commandTaken) load.of(rest).through(out.ref, -out.qty) else null
                if (rest > 0) add(if (lost != null) found(Vanished(last), lost) else Owed(Vanished(last), load.formId, rest))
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

// Whose loss it was when a container's own use of it made an end of it: fuel burnt, a potion brewed.
private val NOBODY = UUID(0, 0)

internal fun birthsOf(rows: List<LedgerEntry>) = rows.filter { it.qty > 0 && it.cause != Cause.ITEM_MERGE }

// The packing of a broken box's contents is written at the end of the tick, the break itself at once.
private const val PACK_LAG_MILLIS = 1_000L

// Enough of a player's slot history to find where they put things in one rollback's window.
private const val STASH_ROWS = 4096

// The ways a player makes one item out of others at a bench, whose result lands in their hands.
internal val MAKING = setOf(Cause.CRAFT_RESULT, Cause.SMELT, Cause.STONECUTTER, Cause.SMITHING_TRANSFORM, Cause.ANVIL_COMBINE)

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
 * for past what they passed on as well; what was only taken away from them, or no record says which, is not.
 */
internal fun trailsOf(ledger: RocksItemLog, player: UUID, owed: List<OwedItem>): Map<OwedItem, Owed> {
    val debts = owed.filter { it.qty > 0 }
    val since = debts.minOfOrNull { it.since } ?: 0
    val trails = Trails(ledger, Tracer(Histories(ledger, since), Spent(ledger.askedSince(since))))
    return debts.associateWith { item ->
        val shares = item.debt.answer?.shares.orEmpty()
        val returned = shares.any { (it.place as? PlayerHolder)?.uuid != player }
        val followed = if (returned) trails::pursue else trails::follow
        followed(player, item.formId, item.qty, item.since).answering(Shares(shares))
    }
}

/** Finds where an item a player took went from their hands. Off the region thread: it reads the ledger. */
internal class Trails(private val ledger: RocksItemLog, private val tracer: Tracer) {

    /** What a player owes, with where they put it and what they made of it since the window opened. */
    fun follow(player: UUID, formId: Long, qty: Int, since: Long): Owed = followed(player, Load(formId, qty), since) { emptyList() }

    /** [follow], and past what they let go of since to whoever has it: a pile picked up, a chest somebody else emptied. */
    fun pursue(player: UUID, formId: Long, qty: Int, since: Long): Owed =
        followed(player, Load(formId, qty), since) { places -> passedBy(player, Load(formId, qty), since, places) }

    private fun followed(
        player: UUID,
        load: Load,
        since: Long,
        ways: List<Way> = emptyList(),
        passedOn: (places: List<Holder>) -> List<Owed>,
    ): Owed {
        val stashes = stashesOf(player, load.formId, since)
        val (setDown, boxes) = boxesOf(stashes, load.formId, since)
        val places = (stashes + setDown).distinct()
        val trail = Trail(places, conversionsOf(player, load.formId, since), boxes, passedOn(places), ways)
        return Owed(Carrier(player), load.formId, load.qty, trail, since)
    }

    // As much as is owed, though their hands and the `places` they put it into are asked first: so nothing of it is
    // spent, or another's loss would find it taken where nobody took it: whoever comes to need it claims it then.
    private fun passedBy(player: UUID, load: Load, since: Long, places: List<Holder>): List<Owed> {
        if (since <= 0) return emptyList()
        // First what is left of it by those looked for before, as if none of them had any in hand; then whatever there is, for
        // where one of them did. The ways of both are the same, and nothing is claimed along them twice.
        val found = listOf(tracer.beside, tracer.aside()).map { merged(it.letGo(player, load, since)) }
        val passed = found.flatten()
            .filter { it.taker != Carrier(player) && it.taker !is Vanished && (it.taker as? Stored)?.at !in places }
            .groupBy { it.taker }.values.map { both -> merged(both).single().of(both.maxOf { one -> one.qty }) }
        // What a command took off the pile they let go of is theirs to answer for, as far as nothing else is there to: undone,
        // it does not come back a second time.
        val gone = found.first().filter { it.taker is Vanished }
        var short = if (gone.isEmpty()) 0 else load.qty - passed.sumOf { it.qty } - tracer.histories.booked(player, load.formId, places)
        for (one in gone) if (short > 0) short -= one.claim(minOf(short, one.qty)).sumOf { (_, n) -> n }
        return passed.map {
            val next = it.taker as? Carrier ?: return@map it
            followed(next.player, load.of(it.qty), it.since, it.trail.ways) { emptyList() }
        }
    }

    /** How many of the item a player set as blocks since then, at positions among `undone`. */
    fun placedInto(player: UUID, formId: Long, since: Long, undone: Set<WorldBlock>): Int {
        if (since <= 0 || undone.isEmpty()) return 0
        return tracer.histories.handRows(player, formId, since).filter { it.qty < 0 && it.counterparty in undone }.sumOf { -it.qty }
    }

    // What a player made of this item since then: each result that reached their hands, with how many of the
    // item went into one of it, by the result's own transaction. Nine diamonds into a block is a block that
    // stands for nine of them.
    private fun conversionsOf(player: UUID, formId: Long, since: Long): List<Conversion> {
        if (since <= 0) return emptyList()
        val gains = listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player))
            .flatMap { ledger.holderEntries(it, since, Long.MAX_VALUE, limit = STASH_ROWS) }.filter { it.qty > 0 }
        val made = gains.flatMap { gain ->
            when {
                gain.cause in MAKING -> listOf(gain)
                // Taken out of the result slot afterwards: the making is that slot's row. A menu nobody owns
                // (a plugin's window) and the void keep no rows of their own to look in.
                gain.counterparty !is PlayerHolder && gain.counterparty.addressable ->
                    ledger.holderEntries(gain.counterparty, since, gain.timestamp, limit = 100)
                        .filter { it.cause in MAKING && it.qty > 0 && it.itemFormId == gain.itemFormId }
                else -> emptyList()
            }
        }.distinctBy { it.ref }
        return made.mapNotNull { result ->
            val used = ledger.transactionEntries(result).filter { it.qty < 0 && it.itemFormId == formId }.sumOf { -it.qty }
            if (used == 0 || used % result.qty != 0) null else Conversion(result.itemFormId, used / result.qty)
        }.distinctBy { it.made }
    }

    // The containers and the entities a player put this item into since then, newest first, by their own slots' rows: what
    // left their hands, the cursor among them, into one. Their own chest, a barrel, a shulker box standing as a block, a
    // donkey's pack.
    private fun stashesOf(player: UUID, formId: Long, since: Long): List<Holder> {
        if (since <= 0) return emptyList()
        return tracer.histories.handRows(player, formId, since).asReversed()
            .filter { it.qty < 0 && keptIn(it.counterparty, player) }
            .map { wholeOf(it.counterparty) }
            .distinct()
    }

    // Where the loot went from the shulker boxes among `stashes` that were broken since: a box set down
    // again is a container like any other, one put away as an item is looked into where it was put, and a box left
    // lying is a pile to take the loot out of. A box back in the carrier's own hands is emptied there.
    private fun boxesOf(stashes: List<Holder>, formId: Long, since: Long): Pair<List<Holder>, List<Lying>> {
        val places = ArrayList<Holder>()
        val piles = ArrayList<Lying>()
        val queue = ArrayDeque(stashes.filterIsInstance<Container>())
        val seen = HashSet(queue)
        val most = seen.size + MAX_HOPS
        while (queue.isNotEmpty() && seen.size <= most) {
            val stash = queue.removeFirst()
            val packs = ledger.holderEntries(stash, since, Long.MAX_VALUE, limit = STASH_ROWS)
                .filter { it.cause == Cause.CONTAINER_BREAK_PACK && it.qty < 0 && it.itemFormId == formId && it.counterparty is Nested }
            for (pack in packs.distinctBy { (it.counterparty as Nested).ownerId }) {
                val again = setDownAgain(pack)
                val boxes = if (again.isEmpty()) boxNow(stash, pack.timestamp) else emptyList()
                boxes.mapNotNullTo(piles) { it.taker as? Lying }
                boxes.flatMapTo(places) { putAway(it, pack.timestamp) }
                val fresh = again.filter(seen::add)
                places += fresh
                queue += fresh
            }
        }
        return places to piles.distinct()
    }

    private fun setDownAgain(pack: LedgerEntry): List<Container> =
        ledger.holderEntries(Nested((pack.counterparty as Nested).ownerId, 0), pack.timestamp, Long.MAX_VALUE, limit = STASH_ROWS)
            .filter { it.cause == Cause.CONTAINER_PLACE_UNPACK && it.qty < 0 && it.itemFormId == pack.itemFormId }
            .mapNotNull { (it.counterparty as? Container)?.copy(slot = 0) }

    private fun putAway(box: Owed, since: Long): List<Holder> = when (val now = box.taker) {
        is Carrier -> stashesOf(now.player, box.formId, since)
        is Stored -> listOf(now.at)
        else -> emptyList()
    }

    // The box a break dropped is born in the transaction its position gave it up in, and followed from there
    // to where it is.
    private fun boxNow(at: Container, packed: Long): List<Owed> {
        val shell = ledger.holderEntries(WorldBlock(at.world, at.x, at.y, at.z), packed - PACK_LAG_MILLIS, packed, limit = 10)
            .lastOrNull { it.cause == Cause.BLOCK_DROP && it.qty < 0 } ?: return emptyList()
        return ledger.transactionEntries(shell).filter { it.holder is ItemEntityRef && it.qty > 0 }
            .flatMap { Tracer(tracer.histories).trace(it.holder, Load(it.itemFormId, it.qty)) }
    }
}
