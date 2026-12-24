package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID
import kotlin.math.abs

// How many hops of a dropped item are followed: merges into another pile, and the pickup. Past this the
// item has gone further than a rollback should reach for it.
internal const val MAX_HOPS = 4

// Enough of an item entity's life to follow it: a pile is born, merges and is picked up a handful of
// times, not thousands.
internal const val ENTITY_ROWS = 1000

/** Who holds what a rollback put back: a player, or a pile still lying in the world. */
sealed interface Taker

data class Carrier(val player: UUID) : Taker

data class Lying(val entity: UUID) : Taker

// Nobody: the pile burned, despawned or fell out of the world. Nothing can be taken back from it, and what a
// player is owed of it can only be given out of nothing, as it exists nowhere any more.
data class Vanished(val entity: UUID) : Taker

// The container a player put it into: taken out of there, and what is no longer there is beyond reach.
data class Stored(val at: Container) : Taker

class Owed(
    val taker: Taker,
    val formId: Long,
    val qty: Int,
    val trail: Trail = Trail(),
    val since: Long = 0,
)

/**
 * Where a carrier's loot went since the window opened. `stashes` are the containers they put it into, newest
 * first: what is not in their hands any more is looked for there, so a thief who put the loot in a chest of
 * their own does not keep it while the owner gets it back. `boxes` are the piles of the shulker boxes among
 * them that were broken and left lying, the loot still inside.
 */
class Trail(
    val stashes: List<Container> = emptyList(),
    val conversions: List<Conversion> = emptyList(),
    val boxes: List<UUID> = emptyList(),
) {
    val leads: Boolean get() = stashes.isNotEmpty() || boxes.isNotEmpty() || conversions.isNotEmpty()
}

/** What a carrier made of the item: so many of it went into each one `made`. */
class Conversion(val made: Long, val inputsEach: Int)

/** The same taker and form owed more than once, as one amount. */
internal fun merged(owed: List<Owed>): List<Owed> =
    owed.groupBy { it.taker to it.formId }.map { (key, all) ->
        val trails = all.map { it.trail }
        val trail = Trail(
            trails.flatMap { it.stashes }.distinct(),
            trails.flatMap { it.conversions }.distinctBy { it.made },
            trails.flatMap { it.boxes }.distinct(),
        )
        Owed(key.first, key.second, all.sumOf { it.qty }, trail)
    }

/**
 * What the traces of one plan already put on a pile or on a posting out of it, by uuid or ref: two losses
 * that merged into one pile share what lies there and what left it, not each get all of it.
 */
internal class Spent {
    private val amounts = HashMap<Any, Int>()

    fun of(key: Any): Int = amounts.getOrDefault(key, 0)

    fun add(key: Any, qty: Int) {
        amounts.merge(key, qty, Int::plus)
    }

    /** Whether `key` was never heard of; it is from now on. */
    fun first(key: Any): Boolean = amounts.putIfAbsent(key, 0) == null

    /** As much of `need` as is left of `whole`, spent from now on. */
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

internal typealias PileRows = (ItemEntityRef) -> List<LedgerEntry>

internal fun pileRows(ledger: RocksItemLog): PileRows =
    { pile -> ledger.holderEntries(pile, 0, Long.MAX_VALUE, limit = ENTITY_ROWS) }

/**
 * Where `qty` of what left through `lead` is now. A player holding it is the end; a dropped pile is
 * followed through what it did, what still lies there first, then merges and the pickup in the order
 * they happened. Anything else (a hopper, a mob, the void) is out of reach and owed by nobody.
 */
internal fun trace(lead: Holder, formId: Long, qty: Int, rowsOf: PileRows, spent: Spent = Spent()): List<Owed> =
    PileTrace(formId, rowsOf, spent).from(lead, qty, hops = 0)

private class PileTrace(private val formId: Long, private val rowsOf: PileRows, private val spent: Spent) {
    fun from(lead: Holder, qty: Int, hops: Int): List<Owed> = when {
        qty <= 0 -> emptyList()
        lead is PlayerHolder -> listOf(Owed(Carrier(lead.uuid), formId, qty))
        lead is ItemEntityRef && hops < MAX_HOPS -> fromPile(lead, qty, hops)
        else -> emptyList()
    }

    private fun fromPile(pile: ItemEntityRef, qty: Int, hops: Int): List<Owed> {
        val rows = rowsOf(pile).filter { it.itemFormId == formId }
        val owed = ArrayList<Owed>()
        val lying = spent.take(pile.uuid, rows.sumOf { it.qty }, qty)
        if (lying > 0) owed += Owed(Lying(pile.uuid), formId, lying)
        spent.share(rows.filter { it.qty < 0 }.sortedBy { it.txId }, qty - lying) { out, n ->
            if (out.counterparty == Void) {
                owed += Owed(Vanished(pile.uuid), formId, n)
            } else {
                owed += from(out.counterparty, n, hops + 1)
            }
        }
        return owed
    }
}

internal fun wholePile(pile: UUID, rowsOf: PileRows): List<Owed> {
    val births = birthsOf(rowsOf(ItemEntityRef(pile)))
    val formId = births.firstOrNull()?.itemFormId ?: return emptyList()
    return trace(ItemEntityRef(pile), formId, births.sumOf { it.qty }, rowsOf)
}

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
 * anyone to all of it. Off the region thread: it reads the ledger.
 */
internal fun owedFor(ledger: RocksItemLog, tally: Tally): List<Owed> {
    val rowsOf = pileRows(ledger)
    val owed = ArrayList<Owed>()
    for (given in tally.traces) owed += owedOf(given, rowsOf)
    // What fell out of what came back, as a whole pile each: what it was born with is what it owes. A pile
    // a slot posting already leads to is followed there and not twice.
    val led = tally.traces.mapNotNullTo(HashSet()) { (it.lead as? ItemEntityRef)?.uuid }
    for (pile in tally.piles.toSet() - led) owed += wholePile(pile, rowsOf)
    val restored = tally.restored.toHashSet()
    for (loss in tally.breaks.distinctBy { it.txId }) {
        val whole = ledger.transactionEntries(loss)
        val gave = whole.filter { it.qty < 0 }.mapNotNull { it.holder as? WorldBlock }
        if (!restored.containsAll(gave)) continue
        for (drop in whole.filter { it.holder is ItemEntityRef && it.qty > 0 }) {
            owed += trace(drop.holder, drop.itemFormId, drop.qty, rowsOf)
        }
    }
    // What nobody has any more cannot be taken back from anybody. What a carrier set as blocks this same
    // rollback takes away is back already.
    val undone = tally.undone.toHashSet()
    val trails = Trails(ledger, rowsOf)
    return merged(owed).filter { it.qty > 0 && it.taker !is Vanished }.mapNotNull { item ->
        val carrier = item.taker as? Carrier ?: return@mapNotNull item
        val qty = item.qty - trails.placedInto(carrier.player, item.formId, tally.since, undone)
        if (qty <= 0) null else trails.follow(carrier.player, item.formId, qty, tally.since)
    }
}

private fun owedOf(given: Trace, rowsOf: PileRows): List<Owed> {
    if (given.qty > 0) return trace(given.lead, given.formId, given.qty, rowsOf)
    // Taken back out of a container a player had put it into: that much of what the player owes is
    // already back, and taking it from their hands as well would take their own.
    val lead = given.lead as? PlayerHolder ?: return emptyList()
    return listOf(Owed(Carrier(lead.uuid), given.formId, given.qty))
}

/**
 * What a player who was offline owes, followed as a rollback run while they were online would follow it,
 * from when its window opened; only what is nowhere to be found is forgiven.
 */
internal fun trailsOf(ledger: RocksItemLog, player: UUID, owed: List<OwedItem>): Map<OwedItem, Owed> {
    val trails = Trails(ledger)
    return owed.filter { it.qty > 0 }.associateWith { trails.follow(player, it.formId, it.qty, it.since) }
}

internal fun ownRows(ledger: RocksItemLog, since: Long, vararg holders: Holder, reverse: Boolean = false): List<LedgerEntry> =
    holders.flatMap { ledger.holderPage(it, since, Long.MAX_VALUE, reverse = reverse, limit = STASH_ROWS).entries }

/** Finds where an item a player took went from their hands. Off the region thread: it reads the ledger. */
internal class Trails(private val ledger: RocksItemLog, private val rowsOf: PileRows = pileRows(ledger)) {

    /** What a player owes, with where they put it and what they made of it since the window opened. */
    fun follow(player: UUID, formId: Long, qty: Int, since: Long): Owed {
        val stashes = stashesOf(player, formId, since)
        val (setDown, boxes) = boxesOf(stashes, formId, since)
        return Owed(Carrier(player), formId, qty, Trail(stashes + setDown, conversionsOf(player, formId, since), boxes), since)
    }

    /** How many of the item a player set as blocks since then, at positions among `undone`. */
    fun placedInto(player: UUID, formId: Long, since: Long, undone: Set<WorldBlock>): Int {
        if (since <= 0 || undone.isEmpty()) return 0
        return ownRows(ledger, since, PlayerInv(player, 0), PlayerEquip(player, 0))
            .filter { it.itemFormId == formId && it.qty < 0 && it.counterparty in undone }
            .sumOf { -it.qty }
    }

    // What a player made of this item since then: each result that reached their hands, with how many of the
    // item went into one of it, by the result's own transaction. Nine diamonds into a block is a block that
    // stands for nine of them.
    private fun conversionsOf(player: UUID, formId: Long, since: Long): List<Conversion> {
        if (since <= 0) return emptyList()
        val gains = ownRows(ledger, since, PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player)).filter { it.qty > 0 }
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

    // The containers a player put this item into since then, newest first, by their own slots' rows: what
    // left their hands into a container. Their own chest, a barrel, a shulker box standing as a block.
    private fun stashesOf(player: UUID, formId: Long, since: Long): List<Container> {
        if (since <= 0) return emptyList()
        return ownRows(ledger, since, PlayerInv(player, 0), PlayerEnder(player, 0), reverse = true)
            .filter { it.itemFormId == formId && it.qty < 0 }
            .sortedByDescending { it.timestamp }
            .mapNotNull { (it.counterparty as? Container)?.copy(slot = 0) }
            .distinct()
    }

    // Where the loot went from the shulker boxes among `stashes` that were broken since: a box set down
    // again is a container like any other, and a box left lying is a pile to take the loot out of. A box back
    // in the carrier's own hands is emptied there.
    private fun boxesOf(stashes: List<Container>, formId: Long, since: Long): Pair<List<Container>, List<UUID>> {
        val setDown = ArrayList<Container>()
        val piles = ArrayList<UUID>()
        val queue = ArrayDeque(stashes)
        val seen = HashSet(stashes)
        while (queue.isNotEmpty() && seen.size <= stashes.size + MAX_HOPS) {
            val stash = queue.removeFirst()
            val packs = ledger.holderEntries(stash, since, Long.MAX_VALUE, limit = STASH_ROWS)
                .filter { it.cause == Cause.CONTAINER_BREAK_PACK && it.qty < 0 && it.itemFormId == formId && it.counterparty is Nested }
            for (pack in packs.distinctBy { (it.counterparty as Nested).ownerId }) {
                val owner = (pack.counterparty as Nested).ownerId
                val again = ledger.holderEntries(Nested(owner, 0), pack.timestamp, Long.MAX_VALUE, limit = STASH_ROWS)
                    .filter { it.cause == Cause.CONTAINER_PLACE_UNPACK && it.qty < 0 && it.itemFormId == formId }
                    .mapNotNull { (it.counterparty as? Container)?.copy(slot = 0) }
                if (again.isEmpty()) piles += lyingBox(stash, pack.timestamp)
                val fresh = again.filter(seen::add)
                setDown += fresh
                queue += fresh
            }
        }
        return setDown to piles.distinct()
    }

    // The box a break dropped is born in the transaction its position gave it up in, and followed from there
    // to where it lies.
    private fun lyingBox(at: Container, packed: Long): List<UUID> {
        val shell = ledger.holderEntries(WorldBlock(at.world, at.x, at.y, at.z), packed - PACK_LAG_MILLIS, packed, limit = 10)
            .lastOrNull { it.cause == Cause.BLOCK_DROP && it.qty < 0 } ?: return emptyList()
        return ledger.transactionEntries(shell).filter { it.holder is ItemEntityRef && it.qty > 0 }
            .flatMap { trace(it.holder, it.itemFormId, it.qty, rowsOf) }
            .mapNotNull { (it.taker as? Lying)?.entity }
    }
}
