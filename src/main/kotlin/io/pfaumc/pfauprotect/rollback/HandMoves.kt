package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID
import kotlin.math.abs

/**
 * One crossing of a player's hands to undo. `back`: what left them goes back to them, taken from wherever
 * it is now, and what went into nothing (eaten, burnt, thrown, despawned) out of nothing, as CoreProtect
 * gives it. Otherwise what came into them is taken away. `marks` are what a second rollback finds already
 * given back; `piles`, where the piles it takes from fell, whose chunks are held while they are taken.
 */
internal class HandMove(
    val player: UUID,
    val back: Boolean,
    val owed: List<Owed>,
    val marks: List<PostingRef>,
    val origin: Origin = Origin(),
    val piles: List<WorldBlock> = emptyList(),
)

/** The slots a player lost each form from, and when: it goes back there, as it was then. */
internal class Origin(val slots: Map<Long, List<Int>> = emptyMap(), val at: Long = 0)

// A bench's inputs and what it made of them. The result is still in the hands, and its inputs given back as
// well would be the item twice; the result taken away would lose the inputs. Read neither way.
private val STATIONS = MAKING + setOf(
    Cause.CRAFT_CONSUME, Cause.CRAFT_REMAINDER, Cause.BREW, Cause.GRINDSTONE, Cause.SMITHING_TRIM,
    Cause.ENCHANT_APPLY, Cause.ENCHANT_LAPIS_CONSUME, Cause.LOOM, Cause.CARTOGRAPHY,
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
    private val spent = Spent()

    /** Null when the window holds more than one rollback reads. Off the region thread. */
    fun movesOf(player: UUID): List<HandMove>? {
        val histories = Histories(ledger)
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
        val trails = Trails(ledger, histories.pileRows)
        for ((form, entries) in taken) {
            val owed = trails.follow(player, form, entries.sumOf { it.second }, window.first)
            moves += HandMove(player, back = false, listOf(owed), entries.map { marks.getValue(it.first) })
        }
        return moves.takeUnless { histories.cut }
    }

    private fun undoneFor(giver: UUID?, source: LedgerEntry) =
        giver in named && source.timestamp in window && keeps(source)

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

    private fun undoable(entry: LedgerEntry, player: UUID) = entry.cause !in NOT_DONE && entry.cause !in STATIONS &&
        entry.counterparty !is MenuSlot && entry.counterparty !is WorldBlock && !entry.counterparty.isOf(player)

    // A pile's birth is the mark, the one a rollback of whoever killed them leaves too: one death is never
    // given back twice, whichever rollback comes first.
    private fun markOf(entry: LedgerEntry, histories: Histories): PostingRef {
        val pile = (entry.counterparty as? ItemEntityRef)?.takeIf { entry.qty < 0 } ?: return entry.ref
        return histories.rowsOf(pile).firstOrNull { it.txId == entry.txId && it.qty > 0 }?.ref ?: entry.ref
    }

    private fun giveBack(player: UUID, entry: LedgerEntry, owed: List<Owed>, mark: PostingRef): HandMove? {
        if (owed.isEmpty()) return null
        val slot = (entry.holder as? PlayerInv ?: entry.holder as? PlayerEquip)?.slot
        // Where the player stood: a pile they dropped, and one that fell out of an entity they put it in, lie
        // within the chunk around it that the hold keeps loaded, merges included.
        val pile = if (owed.any { it.taker is Lying }) entry.spot else null
        val origin = Origin(slot?.let { mapOf(entry.itemFormId to listOf(it)) }.orEmpty(), entry.timestamp)
        return HandMove(player, back = true, owed, listOf(mark), origin, listOfNotNull(pile))
    }
}

private fun Holder.isOf(player: UUID) = this is PlayerHolder && uuid == player || this is EntitySlot && uuid == player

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

// What the piles, entities and containers one player's items went through did, each read once. A history cut
// short refuses the whole read: a plan over part of it gives back what is still somewhere, out of nothing.
private class Histories(private val ledger: RocksItemLog) {
    private val read = HashMap<Holder, List<LedgerEntry>>()
    var cut = false
        private set

    val pileRows: PileRows = ::rowsOf

    fun rowsOf(holder: Holder): List<LedgerEntry> = read.getOrPut(holder) {
        val page = ledger.holderPage(holder, 0, Long.MAX_VALUE, limit = ENTITY_ROWS)
        if (!page.complete || page.unreadable > 0) cut = true
        page.entries
    }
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
        val share = histories.rowsOf(pile).filter { it.qty > 0 && it.itemFormId == form && it.txId < before }.sumOf { birth ->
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
    private val trails = Trails(ledger, histories.pileRows)

    fun whereNow(entry: LedgerEntry, n: Int): List<Owed> {
        val form = entry.itemFormId
        val owed = when (val to = entry.counterparty) {
            // A pile taken by a hopper or a mob, or past the hops followed, still exists somewhere: beyond
            // reach, as a death's is, rather than given again out of nothing.
            is ItemEntityRef -> outOfPile(to, form, n)
            // What still sits in an entity stays there.
            is EntitySlot -> buildList { outOf(to, form, n, entry.timestamp, this) }
            is Container -> outOfContainer(to, n, entry)
            is PlayerHolder -> listOf(Owed(Carrier(to.uuid), form, n))
            Void -> listOf(Owed(Vanished(player), form, n))
            else -> emptyList()
        }
        return owed.flatMap { onward(it, entry.timestamp) }
    }

    private fun outOfPile(pile: ItemEntityRef, form: Long, qty: Int) =
        trace(pile, form, qty, histories.pileRows, spent).filter { it.taker != Carrier(player) }

    // What left into an entity's or a container's slots, followed out of them as a pile is. Each posting out
    // of it is spent once, however many of the player's go in before it. Into a hopper or a mob is beyond reach.
    // How many of them left, found or not.
    private fun outOf(at: Holder, form: Long, qty: Int, since: Long, into: MutableList<Owed>): Int {
        // What they took back themselves the pairing already settled.
        val outs = histories.rowsOf(at)
            .filter { it.itemFormId == form && it.qty < 0 && it.timestamp >= since && !it.counterparty.isOf(player) }
            .sortedBy { it.txId }
        return spent.share(outs, qty) { out, n ->
            when (val to = out.counterparty) {
                Void -> into += Owed(Vanished((at as? EntitySlot)?.uuid ?: player), form, n)
                is PlayerHolder -> into += Owed(Carrier(to.uuid), form, n)
                is ItemEntityRef -> into += outOfPile(to, form, n)
                else -> Unit
            }
        }
    }

    // Put into a container: what the container lost of it since is followed to whoever took it, newest
    // deposits first out (what others put in after counts against it), and the rest is taken out of it.
    private fun outOfContainer(at: Container, qty: Int, entry: LedgerEntry): List<Owed> {
        val box = at.copy(slot = 0)
        val form = entry.itemFormId
        val after = histories.rowsOf(box).filter { it.itemFormId == form && it.txId > entry.txId && !it.counterparty.isOf(player) }
        settleReturns(box, form)
        val taken = minOf(qty, maxOf(0, -after.sumOf { it.qty }))
        return buildList {
            // What another deposit's share of the losses already took is still in there for this one.
            val left = qty - outOf(box, form, taken, entry.timestamp, this)
            if (left > 0) add(Owed(Stored(box), form, left))
        }
    }

    // A player who took some out and put it back later took nothing: their withdrawal is settled by the
    // return, once per container, so a later taker is the one followed.
    private fun settleReturns(box: Container, form: Long) {
        if (!spent.first(box to form)) return
        val outs = HashMap<UUID, ArrayDeque<LedgerEntry>>()
        for (row in histories.rowsOf(box).filter { it.itemFormId == form }.sortedBy { it.txId }) {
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

    // A carrier is followed into what they put it in since, offline too, as a thief is, and first into
    // the piles they dropped of it: who picked those up has it, not nobody.
    private fun onward(item: Owed, since: Long): List<Owed> {
        val carrier = item.taker as? Carrier ?: return listOf(item)
        val drops = droppedBy(carrier.player, item.formId, item.qty, since)
        // What they picked up again they still owe; what the player picked up they have.
        val passed = drops.filter { it.taker != carrier }
        val rest = item.qty - passed.sumOf { it.qty }
        val still = trails.follow(carrier.player, item.formId, rest, since).takeIf { rest > 0 }
        return passed.filter { it.taker != Carrier(player) } + listOfNotNull(still)
    }

    // Up to `qty` of a form a carrier dropped since, traced from each pile; each drop is spent once.
    private fun droppedBy(carrier: UUID, form: Long, qty: Int, since: Long): List<Owed> {
        if (carrier == player) return emptyList()
        val drops = ownRows(ledger, since, PlayerInv(carrier, 0), PlayerEquip(carrier, 0), PlayerCursor(carrier))
            .filter { it.itemFormId == form && it.qty < 0 && it.counterparty is ItemEntityRef }
            .sortedBy { it.txId }
        return buildList {
            spent.share(drops, qty) { drop, n -> addAll(trace(drop.counterparty, form, n, histories.pileRows, spent)) }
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
 * death in their place. Off the region thread.
 */
internal class Fallen(private val ledger: RocksItemLog, private val death: EntityRow) {
    private val fromLedger = pileRows(ledger)
    private val read = death.drops.distinct().associateWith { fromLedger(ItemEntityRef(it)) }
    private val rowsOf = { pile: ItemEntityRef -> read[pile.uuid] ?: fromLedger(pile) }

    // The pass writes the spent totem a tick or so after the event that wrote the row, from a slot of either
    // hand. The first one written from the row on is this pop's: a second pop needs a second lethal blow,
    // which the hurt cooldown keeps half a second away, so each pop pairs with its own posting the same way
    // on every read, and a second rollback finds the posting the first one already gave back.
    private val totem: LedgerEntry? = if (death.kind != EntityKind.TOTEM_POPPED) null else
        listOf(PlayerInv(death.uuid, 0), PlayerEquip(death.uuid, 0))
            // Read from just before the row, not seconds before it: a fight fills the inventory with postings,
            // and the read is cut off at its limit.
            .flatMap { hand ->
                val from = death.timestamp - CLOCK_SLACK_MILLIS
                ledger.holderEntries(hand, from, death.timestamp + TOTEM_SLACK_MILLIS, limit = ENTITY_ROWS)
            }
            .filter { it.cause == Cause.TOTEM_CONSUME && it.qty < 0 }
            .minWithOrNull(compareBy<LedgerEntry> { it.timestamp }.thenBy { it.txId }.thenBy { it.ordinal })

    /**
     * Where everything that fell out of the victim is now: who picked it up, what still lies there, what is
     * gone for good. The victim's own hands are left out: what they picked up again they have. A totem is
     * gone for good the moment it is spent, and comes back out of nothing.
     */
    fun restitution(): List<Owed> {
        if (death.kind == EntityKind.TOTEM_POPPED) {
            val spent = totem ?: return emptyList()
            if (ledger.compensated(listOf(spent.ref)).isNotEmpty()) return emptyList()
            return listOf(Owed(Vanished(death.uuid), spent.itemFormId, -spent.qty))
        }
        val gone = restituted()
        return merged(death.drops.filter { it !in gone }.flatMap { wholePile(it, rowsOf) })
            .filter { it.qty > 0 && it.taker != Carrier(death.uuid) }
    }

    /** The whole of `back` returned to the victim, every birth of a pile marked by it. */
    fun move(back: List<Owed>) =
        HandMove(death.uuid, back = true, back, births().values.flatten(), Origin(slots(), death.timestamp))

    /**
     * The births of the piles, by pile: what a rollback that gave the victim back their loss marks as given
     * back, so a second rollback gives nothing twice.
     */
    fun births(): Map<UUID, List<PostingRef>> =
        totem?.let { mapOf(death.uuid to listOf(it.ref)) }
            ?: death.drops.associateWith { pile -> birthsOf(read.getValue(pile)).map { it.ref } }

    /**
     * Where on the victim each item fell out of, by form: the slots its piles were born from. Armour goes
     * back onto the body and a shield into the off hand, not into the first free pocket.
     */
    fun slots(): Map<Long, List<Int>> =
        totem?.let { mapOf(it.itemFormId to listOf(it.holder.slot)) } ?: death.drops.flatMap { read.getValue(it) }
            .filter { it.qty > 0 && it.cause == Cause.DEATH_DROP }
            .mapNotNull { row -> (row.counterparty as? PlayerHolder)?.takeIf { it.uuid == death.uuid }?.let { row.itemFormId to it.slot } }
            .groupBy({ it.first }, { it.second })

    // Piles an earlier rollback already gave the victim back.
    private fun restituted(): Set<UUID> {
        val births = births()
        val given = ledger.compensated(births.values.flatten()).keys
        return births.filterValues { refs -> refs.any { it in given } }.keys
    }
}
