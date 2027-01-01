package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.model.wornOf
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.SettledOnce
import java.util.UUID
import kotlin.math.abs

/**
 * One crossing of a player's hands to undo. `back`: what left them goes back to them, taken from wherever
 * it is now, and what went into nothing (eaten, burnt, thrown, despawned) out of nothing, as CoreProtect
 * gives it. Otherwise what came into them is taken away. `marks` are what a second rollback finds already
 * given back. `unread`: more happened to it than one rollback reads, and it is left as it is.
 */
internal class HandMove(
    val player: UUID,
    val back: Boolean,
    val owed: List<Owed>,
    val marks: List<PostingRef>,
    val origin: Origin = Origin(),
    val unread: Boolean = false,
)

/**
 * How each form a player lost was with them, and when: it goes back there, as it was then. [spot] is where it happened. [undoes]
 * is set where an earlier rollback's move is undone: only what is really got back goes on, to the player or, taken off the
 * ground or out of a chest then, to where it lay.
 */
internal class Origin(
    val kept: Map<Long, Kept> = emptyMap(),
    val at: Long = 0,
    val spot: WorldBlock? = null,
    val undoes: Boolean = false,
    val lay: WorldBlock? = null,
    // The posting that had taken it off the ground.
    val out: PostingRef? = null,
)

// What nobody did with their hands: an admin's command (a /clear given back out of nothing would hand out
// every inventory an admin ever cleared), creative mode, a join's load, a rollback's own rows and what the
// ledger cannot name.
private val NOT_DONE = Cause.entries.filter { it.name.startsWith("CMD_") || it.name.startsWith("CREATIVE_") }.toSet() +
    setOf(Cause.INVENTORY_LOAD, Cause.ROLLBACK, Cause.PURGE_OPENING, Cause.UNKNOWN)

/**
 * What crossed the hands of the players [named] in [window] that [keeps] keeps, for a rollback of
 * `action:inventory` or `action:item`. Left alone: their own ender chest, the benches, a rollback's own rows,
 * what still sits in a block or an entity (a jukebox, a frame, a stuck arrow), and whatever went out and came
 * back in from one place, either way round. What one named player handed another goes back through the
 * giver's half only. One reader serves a whole rollback, whose players' piles may have merged into one.
 */
internal class HandReader(
    private val ledger: RocksItemLog,
    private val window: LongRange,
    private val named: Set<UUID>,
    // Which way across the player's own hands: the filter's crossing says it for anyone's, so a gift to
    // another player is a way in for them and would be undone by a `+inventory` of the giver.
    private val inward: Boolean,
    private val outward: Boolean,
    private val keeps: (LedgerEntry) -> Boolean,
) {
    // One read for all the players.
    private val settled = ledger.settledOnce()
    private val spent = Spent(ledger.asked(settled))

    /** Null when the window holds more than one rollback reads. Off the region thread. */
    fun movesOf(player: UUID): List<HandMove>? {
        val histories = Histories(ledger, window.first, settled)
        val undoable = (handRows(player) ?: return null).filter { undoable(it, player) }
        // A mark covers the whole posting while a rollback gave back only what was left of it after pairing, so the
        // pairing keeps the postings already given back: dropped from it, their paired half would be undone again.
        val marks = undoable.associateWith { markOf(it, histories) }
        val given = ledger.compensated(marks.values).keys
        val unpaired = unpaired(undoable)
        val losses = Losses(ledger, player, histories, spent)
        val gains = Gains(ledger, histories, spent) { giver, source -> giver == player || undoneFor(giver, source) }
        val moves = ArrayList<HandMove>()
        val taken = HashMap<Long, MutableList<Pair<LedgerEntry, Int>>>()
        for (entry in undoable.filter { (if (it.qty < 0) outward else inward) && keeps(it) }) {
            val n = if (marks.getValue(entry) in given) 0 else unpaired[entry] ?: abs(entry.qty)
            if (n == 0) continue
            if (entry.qty < 0) {
                moves += listOfNotNull(giveBack(player, entry, losses.whereNow(entry, n), marks.getValue(entry)))
            } else {
                val take = gains.toTake(entry, n)
                if (take > 0) taken.getOrPut(entry.itemFormId) { ArrayList() } += entry to take
            }
        }
        val trails = Trails(ledger, Tracer(histories, spent))
        for ((form, entries) in taken) {
            val owed = trails.follow(player, form, entries.sumOf { it.second }, window.first)
            val spot = entries.firstNotNullOfOrNull { (entry, _) -> spotOf(entry) }
            moves += HandMove(player, back = false, listOf(owed), entries.map { marks.getValue(it.first) }, Origin(spot = spot))
        }
        return moves.map { move ->
            if (move.owed.none { it.formId in histories.cut }) move else HandMove(player, move.back, move.owed, emptyList(), unread = true)
        }
    }

    private fun undoneFor(giver: UUID?, source: LedgerEntry) = giver in named && source.timestamp in window && keeps(source)

    private fun handRows(player: UUID): List<LedgerEntry>? {
        val rows = ArrayList<LedgerEntry>()
        // The crafting grid is a bench of its own and stays out with the others.
        for (hand in listOf(PlayerInv(player, 0), PlayerEquip(player, 0), PlayerCursor(player))) {
            val page = ledger.holderPage(hand, window.first, window.last, limit = MAX_ROLLBACK_ROWS)
            if (!page.complete || page.unreadable > 0) return null
            rows += page.entries
        }
        rows.sortWith(compareBy<LedgerEntry> { it.txId }.thenBy { it.ordinal })
        return rows
    }

    // A plant in a flower pot, a candle on a cake and glowstone in an anchor sit in the block, which the void stands for.
    private fun undoable(entry: LedgerEntry, player: UUID): Boolean {
        val inBlock = entry.counterparty is WorldBlock || entry.cause == Cause.ITEM_INTO_SINGLE_BLOCK && entry.counterparty == Void
        return entry.cause !in NOT_DONE && entry.cause !in STATIONS && !inBlock &&
            entry.counterparty !is MenuSlot && !entry.counterparty.isOf(player)
    }

    // A pile's birth is the mark, the one a rollback of whoever killed them leaves too: one death is never
    // given back twice, whichever rollback comes first.
    private fun markOf(entry: LedgerEntry, histories: Histories): PostingRef {
        val pile = (entry.counterparty as? ItemEntityRef)?.takeIf { entry.qty < 0 } ?: return entry.ref
        return histories.rowsOf(pile, entry.itemFormId).firstOrNull { it.txId == entry.txId && it.qty > 0 }?.ref ?: entry.ref
    }

    private fun giveBack(player: UUID, entry: LedgerEntry, owed: List<Owed>, mark: PostingRef): HandMove? {
        if (owed.isEmpty()) return null
        val slot = (entry.holder as? PlayerInv ?: entry.holder as? PlayerEquip)?.slot
        val kept = Kept(listOfNotNull(slot), wornOf(listOf(entry.damage)))
        val origin = Origin(mapOf(entry.itemFormId to kept), entry.timestamp, spotOf(entry))
        return HandMove(player, back = true, owed, listOf(mark), origin)
    }
}

private fun spotOf(entry: LedgerEntry): WorldBlock? = entry.spot ?: entry.counterparty.block

private fun placeOf(holder: Holder): Any? = when (holder) {
    is Container -> holder.copy(slot = 0)
    is PlayerHolder -> holder.uuid
    is EntitySlot -> holder.uuid
    else -> null
}

// Out to a place and back in from it, or in and back out: neither half is undone, as far as they cover. How
// much of each posting is left uncovered; one that went to no place of its own is not there.
private fun unpaired(rows: List<LedgerEntry>): Map<LedgerEntry, Int> {
    val left = HashMap<LedgerEntry, Int>()
    val open = HashMap<Triple<Any, Long, Boolean>, ArrayDeque<LedgerEntry>>()
    for (entry in rows) {
        val place = placeOf(entry.counterparty) ?: continue
        val out = entry.qty < 0
        var rest = abs(entry.qty)
        val earlier = open[Triple(place, entry.itemFormId, !out)]
        while (rest > 0 && !earlier.isNullOrEmpty()) {
            val other = earlier.last()
            val n = minOf(left.getValue(other), rest)
            rest -= n
            left[other] = left.getValue(other) - n
            if (left.getValue(other) == 0) earlier.removeLast()
        }
        left[entry] = rest
        if (rest > 0) open.getOrPut(Triple(place, entry.itemFormId, out)) { ArrayDeque() }.addLast(entry)
    }
    return left
}

/**
 * Of what came into a player's hands, how much is to be taken away. [theirs] says whether what a giver handed
 * out is given back by this rollback, or was the player's: then the giver's half gives it back from where it
 * went, and taking it as well would take it twice.
 */
private class Gains(
    private val ledger: RocksItemLog,
    private val histories: Histories,
    private val spent: Spent,
    private val theirs: (giver: UUID?, source: LedgerEntry) -> Boolean,
) {
    fun toTake(entry: LedgerEntry, n: Int): Int = when (val from = entry.counterparty) {
        is ItemEntityRef -> {
            val handed = minOf(n, handedShare(from, entry.itemFormId, entry.txId))
            spent.add(handedOf(from), handed)
            n - handed
        }
        is PlayerHolder -> {
            val mirror = ledger.transactionEntries(entry).firstOrNull { it.ordinal != entry.ordinal && it.holder == from }
            if (mirror != null && theirs(from.uuid, mirror)) 0 else n
        }
        else -> n
    }

    // How much of a pile was dropped by such a giver, by its births: a pile another merged into is part theirs.
    // Less what pickups of this rollback already counted as theirs, in this pile or one merged on from it. Only
    // what was in it by `before`: what merged in later was not there to be picked up.
    private fun handedShare(pile: ItemEntityRef, form: Long, before: Long, hops: Int = 0): Int {
        val share = histories.rowsOf(pile, form).filter { it.qty > 0 && it.itemFormId == form && it.txId < before }.sumOf { birth ->
            val from = birth.counterparty
            when {
                birth.cause != Cause.ITEM_MERGE -> if (theirs((from as? PlayerHolder)?.uuid, birth)) birth.qty else 0
                // Through every merge before it, as far as a trace follows one.
                hops < MAX_HOPS && from is ItemEntityRef -> minOf(birth.qty, handedShare(from, form, birth.txId, hops + 1))
                else -> 0
            }
        }
        return maxOf(0, share - spent.of(handedOf(pile)))
    }

    private fun handedOf(pile: ItemEntityRef) = pile to "handed"
}

/** Finds who has what left a player's hands. */
private class Losses(
    private val ledger: RocksItemLog,
    private val player: UUID,
    private val histories: Histories,
    private val spent: Spent,
) {
    private val tracer = Tracer(histories, spent)
    private val trails = Trails(ledger, tracer)

    fun whereNow(entry: LedgerEntry, n: Int): List<Owed> {
        val load = Load(entry.itemFormId, n)
        val owed = when (val to = entry.counterparty) {
            is ItemEntityRef -> tracer.trace(to, load)
            // What still sits in an entity stays there.
            is EntitySlot -> outOf(to, load, entry).filter { it.taker != Stored(wholeOf(to)) }
            is Container -> outOf(to, load, entry)
            is PlayerHolder -> listOf(Owed(Carrier(to.uuid), load.formId, n))
            Void -> listOf(Owed(Vanished(player), load.formId, n))
            else -> emptyList()
        }
        return onward(owed, entry.timestamp, entry.spot)
    }

    /** Who has what fell in one pile when the player died at [since], at [spot]. */
    fun pileNow(pile: UUID, since: Long, spot: WorldBlock?): List<Owed> = onward(tracer.wholePile(pile), since, spot)

    // Put into a container or an entity: what it lost since is followed, newest deposits first out. What they took back
    // themselves the pairing already settled.
    private fun outOf(to: Holder, load: Load, entry: LedgerEntry): List<Owed> {
        val at = wholeOf(to)
        return tracer.outOfStore(at, load, Leaving(txId = entry.txId)) { it.counterparty.isOf(player) }
    }

    // What the player has again is not lost, nor what was taken in place of what they were to give up and did not have.
    // A pile whose rows name no place fell where the loss was.
    private fun onward(owed: List<Owed>, since: Long, spot: WorldBlock?): List<Owed> {
        val lost = { item: Owed -> item.taker != Carrier(player) && (item.taker as? Vanished)?.paidFor != player }
        return owed.filter(lost).flatMap { item ->
            val lying = item.taker as? Lying
            when {
                item.taker is Carrier -> passedOn(item.taker, item, maxOf(since, item.since))
                lying != null && lying.spot == null -> listOf(Owed(Lying(lying.entity, spot), item.formId, item.qty))
                else -> listOf(item)
            }
        }.filter(lost)
    }

    // A carrier is followed into what they put it in since, offline too, as a thief is, and first into
    // the piles they dropped of it: who picked those up has it, not nobody.
    private fun passedOn(carrier: Carrier, item: Owed, since: Long): List<Owed> {
        // What they picked up again they still owe.
        val passed = droppedBy(carrier.player, item, since).filter { it.taker != carrier }
        val rest = item.qty - passed.sumOf { it.qty }
        var left = rest
        val ways = item.trail.ways.map { way -> way.of(minOf(way.qty, left)).also { left -= it.qty } }.filter { it.qty > 0 }
        val still = if (rest > 0) trails.pursue(carrier.player, item.formId, rest, since, ways) else null
        return passed.map(::kept) + listOfNotNull(still)
    }

    // Whoever picked it up may have put it away, like whoever dropped it.
    private fun kept(item: Owed): Owed {
        val next = (item.taker as? Carrier)?.takeIf { it.player != player && item.trail.inside == null } ?: return item
        return trails.pursue(next.player, item.formId, item.qty, item.since, item.trail.ways)
    }

    // Up to as much of a form as the carrier owes that they dropped since, traced from each pile; each drop is spent once.
    private fun droppedBy(carrier: UUID, item: Owed, since: Long): List<Owed> {
        val drops = histories.handRows(carrier, item.formId, since).filter { it.qty < 0 && it.counterparty is ItemEntityRef }
        return buildList {
            spent.share(drops, item.qty) { drop, n ->
                val left = Leaving(txId = drop.txId, at = drop.timestamp)
                addAll(tracer.trace(drop.counterparty, Load(item.formId, n), left))
            }
        }
    }
}

// How far apart a totem's row and its spent posting may be written: the posting waits for the player's pass.
private const val TOTEM_SLACK_MILLIS = 5_000L

// The posting is written after the event, but its time may be read a moment before the row's, by the
// other listener of the same event. Shorter than the half second a second pop needs.
private const val CLOCK_SLACK_MILLIS = 250L

/**
 * The piles that fell out of a killed player, each read from the ledger once, or the totem that took the
 * death in their place. `spent` is the whole rollback's: two victims' piles may have merged into one. Off the
 * region thread.
 */
internal class Fallen(
    private val ledger: RocksItemLog,
    private val death: EntityRow,
    // Where it happened; the row does not say which world.
    private val world: UUID? = null,
    spent: Spent = Spent(),
    settled: SettledOnce = ledger.settledOnce(),
) {
    private val histories = Histories(ledger, death.timestamp, settled)
    private val losses = Losses(ledger, death.uuid, histories, spent)
    private val read = death.drops.distinct().associateWith { histories.rowsOf(ItemEntityRef(it)) }

    private val fell = world?.let { WorldBlock(it, death.x, death.y, death.z) }

    val player: UUID get() = death.uuid

    /** What more happened to than one rollback reads, by form: nothing of it can be given back. */
    val cut: Set<Long> get() = histories.cut

    // The pass writes the spent totem a tick or so after the event that wrote the row, from a slot of either
    // hand. The first one written from the row on is this pop's: a second pop needs a second lethal blow,
    // which the hurt cooldown keeps half a second away, so each pop pairs with its own posting the same way
    // on every read, and a second rollback finds the posting the first one already gave back.
    private val totem: LedgerEntry? = if (death.kind != EntityKind.TOTEM_POPPED) {
        null
    } else {
        listOf(PlayerInv(death.uuid, 0), PlayerEquip(death.uuid, 0))
            // Read from just before the row, not seconds before it: a fight fills the inventory with postings,
            // and the read is cut off at its limit.
            .flatMap { hand ->
                val from = death.timestamp - CLOCK_SLACK_MILLIS
                ledger.holderEntries(hand, from, death.timestamp + TOTEM_SLACK_MILLIS, limit = ENTITY_ROWS)
            }
            .filter { it.cause == Cause.TOTEM_CONSUME && it.qty < 0 }
            .minWithOrNull(compareBy<LedgerEntry> { it.timestamp }.thenBy { it.txId }.thenBy { it.ordinal })
    }

    /**
     * Where everything that fell out of the victim is now: who picked it up, what still lies there, what is
     * gone for good. What the killer put away or threw on is followed there. The victim's own hands are left out:
     * what they picked up again they have. A totem is gone for good the moment it is spent, and comes back out of
     * nothing.
     */
    fun restitution(): List<Owed> {
        if (death.kind == EntityKind.TOTEM_POPPED) {
            val spent = totem ?: return emptyList()
            if (ledger.compensated(listOf(spent.ref)).isNotEmpty()) return emptyList()
            return listOf(Owed(Vanished(death.uuid), spent.itemFormId, -spent.qty))
        }
        val gone = restituted()
        val back = merged(read.keys.filter { it !in gone }.flatMap { losses.pileNow(it, death.timestamp, fell) })
        return back.filter { it.formId !in cut }
    }

    /** The whole of `back` returned to the victim, every birth of a pile marked by it but what is [cut]. */
    fun move(back: List<Owed>): HandMove {
        val left = read.values.flatten().filter { it.itemFormId in cut }.mapTo(HashSet()) { it.ref }
        return HandMove(death.uuid, back = true, back, births().values.flatten() - left, Origin(kept(), death.timestamp, fell))
    }

    /**
     * The births of the piles, by pile: what a rollback that gave the victim back their loss marks as given
     * back, so a second rollback gives nothing twice.
     */
    fun births(): Map<UUID, List<PostingRef>> = totem?.let { mapOf(death.uuid to listOf(it.ref)) }
        ?: death.drops.associateWith { pile -> birthsOf(read.getValue(pile)).map { it.ref } }

    /**
     * How each item was on the victim, by form: where it fell out of, the slots its piles were born from, and how worn.
     * Armour goes back onto the body and a shield into the off hand, not into the first free pocket.
     */
    fun kept(): Map<Long, Kept> =
        totem?.let { mapOf(it.itemFormId to Kept(listOf(it.holder.slot))) } ?: death.drops.flatMap { read.getValue(it) }
            .filter { it.qty > 0 && it.cause == Cause.DEATH_DROP && (it.counterparty as? PlayerHolder)?.uuid == death.uuid }
            .groupBy { it.itemFormId }
            .mapValues { (_, all) -> Kept(all.map { it.counterparty.slot }, wornOf(all.map { it.damage })) }

    // Piles an earlier rollback already gave the victim back.
    private fun restituted(): Set<UUID> {
        val births = births()
        val given = ledger.compensated(births.values.flatten()).keys
        return births.filterValues { refs -> refs.any { it in given } }.keys
    }
}
