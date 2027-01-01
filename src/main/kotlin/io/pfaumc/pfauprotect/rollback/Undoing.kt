package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.model.wornOf
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.Exchange
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.RunNote
import io.pfaumc.pfauprotect.storage.SettledOnce
import java.util.UUID
import kotlin.math.abs

// How long an undoing waits for a join that is settling a debt of the rollback it undoes, and how often it looks.
private const val JOIN_MILLIS = 10_000L
private const val JOIN_POLL_MILLIS = 50L

// Enough of what one rollback took out of one container of one form.
private const val TAKEN_ROWS = 1000

/**
 * So many of a form to be put down in the world, where they lay when they were taken by [out]. [undoes] are the postings that
 * come to just that many: standing again, they have the next rollback put down as much.
 */
internal class Laid(val at: WorldBlock, val gift: Gift, val out: PostingRef? = null, val undoes: List<PostingRef> = emptyList()) {
    /** The one row of a [pile] put down there. It says where, for its chunk to be held once the pile is looked for. */
    fun row(pile: ItemEntityRef, item: ItemKey, n: Int, order: Order, notes: List<Settlement>): Transfer {
        val now = System.currentTimeMillis()
        return Transfer(Cause.ROLLBACK, Void, pile, item.form, item.damage, n, now, actor = order.actor, spot = at, notes = notes)
    }
}

/** What commands did to piles, each form of a pile by itself: what one took off it and another put back comes to nothing. */
internal class Commanded(rows: List<LedgerEntry>) {
    private val piles = rows.groupBy { it.holder to it.itemFormId }.values

    /** What is there through them, as so much from the first of them on. */
    val made: List<Pair<LedgerEntry, Int>> = piles.mapNotNull { all ->
        val sum = all.sumOf { it.qty }
        if (sum > 0) all.filter { it.qty > 0 }.minBy { it.txId } to sum else null
    }

    /** What was put back as it was taken out is nobody's to look for: spent, ahead of whatever else went through the pile. */
    fun even(spent: Spent) = piles.forEach { all -> spent.share(all.filter { it.qty < 0 }, all.sumOf { maxOf(0, it.qty) }) { _, _ -> } }

    /** What is not there any more, to be put down where it lay: but for what [spent] says goes back with a block it fell out of. */
    fun laid(spent: Spent, run: Long): List<Laid> = piles.flatMap { all ->
        var left = maxOf(0, -all.sumOf { it.qty })
        val put = all.filter { it.qty < 0 }.associateWith { out -> spent.take(out.ref, -out.qty, left).also { left -= it } }
            .filterValues { it > 0 }
        put.map { (out, n) ->
            val answer = Answer(run, out.itemFormId, listOf(Share(out.holder, -n))).takeIf { run != 0L }
            val whole = if (n == -out.qty) listOf(out) else all.filter { it !in put } + out
            val undoes = if (whole.sumOf { it.qty } == -n) whole.map { it.ref } else emptyList()
            val kept = Kept(worn = wornOf(listOf(out.damage)))
            Laid(checkNotNull(out.spot), Gift(out.itemFormId, n, kept, out.timestamp, answer), out.ref, undoes)
        }
    }
}

/** Of what items each of the [notes] of earlier rollbacks tells, by what was settled for it and what is still owed. */
internal fun formsMoved(ledger: RocksItemLog, notes: List<HandNote>): Map<HandNote, Set<Long>> {
    val owed = HashMap<Pair<Long, Holder>, HashSet<Long>>()
    for (answer in ledger.allOwed().mapNotNull { it.debt.answer }) {
        for (share in answer.shares) owed.getOrPut(answer.run to share.place) { HashSet() } += answer.formId
    }
    return notes.associateWith { note ->
        ledger.settled(note.run, note.hands).mapTo(HashSet()) { it.formId } + owed[note.run to note.hands].orEmpty()
    }
}

/** Where an earlier rollback put something back, and which rollbacks may have. */
private class Site(val place: Holder, val spot: WorldBlock?, val runs: List<Long>)

/** A debt on record and how much of it still stands. */
private class Pending(val item: OwedItem) {
    val answer: Answer = checkNotNull(item.debt.answer)
    var shares: List<Share> = answer.shares
        private set
    var qty = abs(item.qty)
        private set
    val touched: Boolean get() = shares !== answer.shares

    fun at(site: Site) = if (answer.run in site.runs) shares.filter { it.place == site.place }.sumOf { it.qty } else 0

    /** Whether something made of the item is given back for it. */
    private val swapped = answer.swap != null

    /**
     * [n] of what it answers for at a place is not owed any more. Something made of it is given back only whole: of the rest
     * the item itself is owed.
     */
    fun drop(place: Holder, n: Int) {
        var left = n
        shares = shares.mapNotNull { share ->
            val part = if (share.place == place) minOf(left, abs(share.qty)) else 0
            left -= part
            share.of(if (share.qty > 0) share.qty - part else share.qty + part).takeIf { it.qty != 0 }
        }
        qty = if (swapped) shares.sumOf { abs(it.qty) } else qty - n
    }

    fun rest(): Debt? {
        val left = Answer(answer.run, answer.formId, shares)
        val signed = if (item.qty > 0) qty else -qty
        val kept = if (swapped) Kept() else item.debt.kept.after(abs(item.qty) - qty)
        return if (qty > 0) Debt(answer.formId.takeIf { swapped } ?: item.formId, signed, item.actor, item.since, kept, left) else null
    }
}

/** What the rollbacks undone here left on record. */
private class Earlier(
    private val ledger: RocksItemLog,
    private val undid: List<Undid>,
    private val order: Order,
    private val settled: SettledOnce,
) {
    private val runs: Map<Long, List<RunNote>> = undid.map { it.at }.distinct().associateWith(ledger::runsAt)
    private val records = HashMap<Pair<Long, Holder>, List<Settlement>>()
    private val pool = Spent()

    // What was taken out of the places this undoing puts something back into.
    private val outOf: List<Settlement> by lazy {
        val places = undid.filter { it.qty > 0 }.mapTo(HashSet()) { it.place }
        settled.outOf(places)
    }

    private val all: List<RunNote> by lazy(ledger::runs)

    /** Every rollback among them. */
    val ran: List<Long> get() = runs.keys.flatMap(::at).distinct()

    /** Which of them ran at that time. */
    fun at(time: Long): List<Long> = standing(runs.getValue(time).map { it.start })

    /**
     * [some], and those that did again what others had undone of them: what stands of the first is kept under the last, which a
     * window that ends before it does not see.
     */
    fun standing(some: List<Long>): List<Long> {
        val found = LinkedHashSet(some)
        var latest = some
        while (latest.isNotEmpty()) {
            val undone = all.filter { run -> run.undid.any { it in latest } }.map { it.start }
            latest = all.filter { run -> run.undid.any { it in undone } }.map { it.start }.filter(found::add)
        }
        return found.toList()
    }

    /**
     * What there is to undo of the givings back and takings away [seen]. One loss may have been given back, that undone, and
     * given back again: all of it is the last of them, in however many hand-overs, and nothing where the loss stands now as
     * it did before the first one seen.
     */
    fun lastOf(seen: List<HandNote>): List<HandNote> {
        if (seen.isEmpty()) return emptyList()
        val notes = all.flatMap { ledger.handsOf(it.start) }
        val filed = notes.associateBy { it.txId }
        // Itself and what it undid, down to the first giving back.
        val chain = { note: HandNote -> generateSequence(note) { filed[it.mark.txId] }.toList() }
        val last = notes.groupBy { chain(it).last().mark }
            .mapValues { (_, all) -> all.maxOf { it.run }.let { run -> all.filter { it.run == run } } }
        val losses = seen.groupBy { chain(it).last().mark }
        val given = ledger.compensated(losses.keys)
        return losses.flatMap { (loss, some) ->
            val before = chain(some.minBy { it.run }).size % 2 == 0
            last[loss].orEmpty().takeIf { before != loss in given }.orEmpty()
        }
    }

    // An apply takes the debts it may strike off away from any join, which would settle them meanwhile; one being settled
    // this moment is waited for, to the last chest it is looked for in, and is then on record as settled.
    fun debts(ran: List<Long>, late: MutableSet<UUID>): List<Pending> {
        fun read() = ledger.allOwed().filter { item -> item.debt.answer?.let { it.run in ran } == true }
        val found = read()
        if (order.run == 0L || found.isEmpty() && !ledger.chases.any(ran)) return found.map(::Pending)
        val until = System.currentTimeMillis() + JOIN_MILLIS
        val claimed = found.filter { item ->
            while (!ledger.claim(item)) {
                if (System.currentTimeMillis() > until || !ledger.stands(item)) return@filter false
                Thread.sleep(JOIN_POLL_MILLIS)
            }
            order.holding.add(item)
        }.mapTo(HashSet()) { it.number }
        while (ledger.chases.any(ran) && System.currentTimeMillis() <= until) Thread.sleep(JOIN_POLL_MILLIS)
        // Also what one of those joins left to somebody else meanwhile.
        val (ours, theirs) = read().partition { it.number in claimed || ledger.claim(it) && order.holding.add(it) }
        // After the read: what a debt gone from it was settled with is in the queue by then.
        ledger.drain()
        val away = if (ledger.chases.any(ran)) found.filter { it.number !in claimed } else emptyList()
        (theirs + away).mapTo(late) { it.player }
        return ours.map(::Pending)
    }

    fun recordsAt(site: Site): List<Settlement> =
        site.runs.flatMap { run -> records.getOrPut(run to site.place) { ledger.settled(run, site.place) } }

    /** How many of the form an entity's slots lost since to somebody: that is not taken away with it. */
    fun goneFrom(site: Site, formId: Long): Int {
        val until = if (order.run == 0L) Long.MAX_VALUE else order.run - 1
        // All of them: a cart over a hopper has a row for each item, and one left out would be given or taken twice.
        var left = 0
        ledger.holderPage(site.place, site.runs.min(), until, keep = {
            if (it.itemFormId == formId && it.cause != Cause.ROLLBACK) left += it.qty
            false
        })
        return maxOf(0, -left)
    }

    /** How much of [want] of an earlier settlement this undoing itself puts into, or takes out of, a chest on its way. */
    fun undidAt(place: Holder, one: Settlement, want: Int, put: Boolean): Int = want - undid
        .filter { it.place == place && it.qty > 0 == put && settles(it, one) }
        .fold(want) { left, here -> left - pool.take(here, abs(here.qty), left) }

    // By the posting that took it out where that is known: what a late join gave up is of no moment of that rollback.
    private fun settles(it: Undid, one: Settlement) = it.formId == one.formId &&
        if (one.party.ref == null) one.run in at(it.at) else one.party.ref == it.posting

    /** What was settled with what this undoing puts back into a place. */
    fun takenBy(back: Undid): List<Settlement> = outOf.filter { it.party.source == back.place && it.share.qty > 0 && settles(back, it) }

    /** How much of it nobody has called for, up to what is [standing] of the settlements it was taken for, each once. */
    fun unclaimed(back: Undid, standing: (Settlement) -> Int): Int {
        val whole = back.qty - pool.of(back)
        return whole - takenBy(back).fold(whole) { left, one -> left - pool.take(one, standing(one), left) }
    }

    /** The postings the earlier rollback took it out by. */
    fun refsOf(one: Settlement, from: Holder): List<PostingRef> = one.party.ref?.let(::listOf) ?: run {
        val end = ledger.runsAt(one.run).firstOrNull { it.start == one.run }?.last?.takeIf { it > 0 } ?: Long.MAX_VALUE
        ledger.holderPage(from, one.run, end, limit = TAKEN_ROWS, keep = {
            it.cause == Cause.ROLLBACK && it.qty < 0 && it.itemFormId == one.formId
        }).entries.map { it.ref }
    }
}

/**
 * What undoing earlier rollbacks comes to beyond the blocks and the slots: whoever one of them took from for what it put
 * back gets that again, as far as the undoing took it out there, whoever it gave something to pays again, and a debt nobody
 * has paid yet is struck off. Read whole before anything of it is done, so a preview tells what an apply does. What went
 * through [hands] is undone after the places, on its own, each of the two knowing of the other. Off the region threads: it
 * reads the ledger.
 */
internal class Undoing(
    private val ledger: RocksItemLog,
    private val undid: List<Undid>,
    noted: List<HandNote>,
    private val order: Order,
    private val spent: Spent,
    private val hands: Boolean = false,
) {
    // One read for everybody followed here, and of its own: what a join settles until its debts are claimed is to be in it.
    private val settled = ledger.settledOnce()
    private val earlier = Earlier(ledger, undid, order, settled)
    private val notes = earlier.lastOf(noted)

    // What a command made is a place of its own, and is undone with the places.
    private val mine = notes.filter { (it.hands is ItemEntityRef) != hands }
    private val undone = LinkedHashMap<Settlement, Int>()
    private val filed = ArrayList<Settlement>()

    /** Whose debt was being settled all that time, and is not struck off. */
    val late = HashSet<UUID>()
    private val pending: List<Pending> = earlier.debts((if (hands) emptyList() else earlier.ran) + mine.map { it.run }, late)

    /** What is owed to players from now on, for them to get at once or on their next join. */
    val owing = ArrayList<Pair<UUID, Debt>>()

    /** What is to be taken again, from whoever has it now. */
    val owed = ArrayList<Owed>()

    /** What goes back to no player, but to where it lay. */
    val laid = ArrayList<Laid>()

    /** Who does not owe any more, or is not owed. */
    val released = ArrayList<Owed>()

    /** What goes back through players' hands. */
    val moves = ArrayList<HandMove>()

    /** The postings that count as given back with this, though no row of this rollback says so. */
    val marks = ArrayList<PostingRef>()

    /** What was put back into a place and is taken out of it [again] at once: those postings still stand as they were. */
    val again = ArrayList<PostingRef>()

    /** That what commands had made or taken is as they left it again, or once more is not, for undoing this in its turn. */
    val unmade = ArrayList<HandNote>()

    /** What is marked in one go: each of [unmade] in a transaction of its own, by which the next undoing tells it from the others. */
    val markings: List<Pair<List<PostingRef>, List<HandNote>>>
        get() = unmade.map { listOf(it.mark) to listOf(it) } +
            listOf(marks - unmade.mapTo(HashSet()) { it.mark } to emptyList<HandNote>()).filter { it.first.isNotEmpty() }

    /** Whether a rollback from before these records were kept is among those undone: what it took does not go back. */
    var unrecorded = false
        private set

    init {
        val places = if (hands) emptyList() else undid
        for ((key, all) in places.groupBy { Triple(it.place, it.formId, earlier.at(it.at)) }) {
            val (place, formId, ran) = key
            val site = Site(place, all.first().spot, ran)
            when {
                ran.isEmpty() -> if (all.any { it.qty <= 0 || earlier.takenBy(it).isEmpty() }) unrecorded = true
                // Put in by the earlier rollback and taken out now, it was paid for; taken out by it, somebody got it.
                formId != null -> undo(site, formId, -all.sumOf { it.qty })
                else -> undoAll(site)
            }
        }
        places.filter { it.qty > 0 }.forEach(::takeAgain)
        for (note in mine) {
            val mark = ledger.compensated(listOf(note.mark))[note.mark]?.let { PostingRef(it, 0) } ?: continue
            if (hands) {
                undoHands(note, mark)
            } else {
                undoAll(Site(note.hands, note.spot, listOf(note.run)))
                marks += mark
                unmade += HandNote(order.run, note.hands, !note.back, note.spot, mark)
            }
        }
    }

    /** The rollbacks something of is undone, for the record of this one. */
    val undoes: List<Long> get() = (earlier.ran + notes.map { it.run }).distinct()

    val empty: Boolean get() = mine.isEmpty() && (hands || undid.isEmpty())

    // What went back into a place though what it was taken for stays where it is, its owner having it already: out again.
    // ponytail: a posting stands or not as a whole, so of one that went back in part, what is taken again goes to nobody later.
    private fun takeAgain(back: Undid) {
        val n = earlier.unclaimed(back) { one ->
            // What was for a player's hands is undone with them, and goes by what is in the place then.
            if (notes.any { it.run == one.run && it.hands == one.share.place }) 0 else one.share.qty - (undone[one] ?: 0)
        }
        if (n <= 0) return
        owed += Owed(Stored(back.place), checkNotNull(back.formId), n)
        if (n == back.qty) again += listOfNotNull(back.posting)
    }

    /** Whose debts it looked at, and took away from their joins meanwhile. */
    val asked: List<UUID> get() = pending.map { it.item.player }

    /** What this does to the records, to be written before anything is handed out. */
    fun exchange(): Exchange {
        val touched = pending.filter { it.touched }
        if (order.run != 0L) ledger.release((pending - touched.toSet()).map { it.item })
        val left = touched.mapNotNull { debt -> debt.rest()?.let { debt.item.player to it } }
        return Exchange(touched.map { it.item }, owing + left, undone, filed)
    }

    // A block or an entity goes as a whole, and everything that was settled for it with it.
    private fun undoAll(site: Site) {
        val settled = earlier.recordsAt(site).map { it.formId to it.share.qty } +
            pending.filter { it.at(site) != 0 }.map { it.answer.formId to it.at(site) }
        for ((key, all) in settled.groupBy { (formId, qty) -> formId to (qty > 0) }) {
            val (formId, paid) = key
            val sum = all.sumOf { it.second }
            undo(site, formId, if (paid && site.place is EntitySlot) maxOf(0, sum - earlier.goneFrom(site, formId)) else sum)
        }
    }

    // [want] of what was settled at a place: above zero what was paid for it, below what somebody got.
    private fun undo(site: Site, formId: Long, want: Int) {
        val paid = want > 0
        var left = abs(want)
        for (debt in pending) if (debt.answer.formId == formId && debt.at(site) > 0 == paid) left -= strike(debt, site, left)
        for (one in earlier.recordsAt(site).filter { it.formId == formId && it.share.qty > 0 == paid }) {
            val n = minOf(left, abs(one.share.qty) - (undone[one] ?: 0))
            if (n <= 0) continue
            left -= n
            undone.merge(one, n, Int::plus)
            if (paid) giveBack(one, n, site) else takeBack(one, n, site)
        }
    }

    // Struck off, it is as good as given back, and undoing this in its turn asks for it again.
    private fun strike(debt: Pending, site: Site, want: Int): Int {
        val here = debt.at(site)
        val n = minOf(abs(here), want)
        if (n <= 0) return 0
        val swap = debt.answer.swap
        val whole = swap == null || n == debt.shares.sumOf { abs(it.qty) }
        debt.drop(site.place, n)
        released += Owed(Carrier(debt.item.player), debt.answer.formId, n)
        // What was to be given back was kept with the moment it was taken at, what was to be paid with when to look from.
        val kept = if (whole) debt.item.debt.kept else Kept()
        val worn = kept.after(abs(debt.item.qty) - debt.qty - n).worn.take(n)
        val party = Party(PlayerInv(debt.item.player, 0), debt.item.since, if (here < 0) debt.item.since else 0, worn = worn)
        file(debt.answer.formId, Share(site.place, if (here > 0) -n else n), party, swap.takeIf { whole })
        return n
    }

    private fun file(formId: Long, share: Share, party: Party, swap: Swap? = null) {
        filed += Settlement(order.run, formId, share, party, swap)
    }

    private fun giveBack(one: Settlement, n: Int, site: Site) {
        val from = storeOf(one.party.source ?: one.party.who)
        val there = if (from == null) 0 else earlier.undidAt(from, one, n, put = true)
        val rest = n - there
        // Where some of it goes back there now, its postings are given back with that.
        val refs = if (from == null || there > 0) emptyList() else earlier.refsOf(one, from)
        val before = refs.isNotEmpty() && ledger.compensated(refs).size == refs.size
        val back = if (before) n else there
        if (from != null && back > 0) file(one.formId, Share(site.place, -back), Party(from, order.run, source = from))
        if (before || rest == 0) return
        marks += refs
        val lay = one.party.source as? WorldBlock ?: from?.block ?: site.spot
        returning(one, rest, Answer(order.run, one.formId, listOf(Share(site.place, -rest))), lay)
    }

    // To who paid for it, on their next join if need be; what no player did, to where it lay.
    private fun returning(one: Settlement, rest: Int, answer: Answer, lay: WorldBlock?) {
        val who = one.party.who
        // The last of what is undone of it: the rest of that went back with its own rows.
        val kept = Kept(worn = one.party.worn.drop(undone.getValue(one) - rest).take(rest))
        if (who is PlayerHolder) {
            // What was made of it goes back as it was, and what was given for that is taken again; a part of it cannot.
            val swap = one.swap?.takeIf { rest == one.share.qty }
            owing += who.uuid to if (swap == null) {
                Debt(one.formId, -rest, order.actor, one.party.at, kept, answer)
            } else {
                Debt(swap.tookForm, -swap.tookQty, order.actor, one.party.at, kept, Answer(order.run, one.formId, answer.shares, swap))
            }
        } else if (who != Void && lay != null) {
            laid += Laid(lay, Gift(one.formId, rest, kept, one.party.at, answer), one.party.ref)
        }
    }

    private fun takeBack(one: Settlement, n: Int, site: Site) {
        val from = storeOf(one.party.who)
        val there = if (from == null) 0 else earlier.undidAt(from, one, n, put = false)
        if (from != null && there > 0) file(one.formId, Share(site.place, there), Party(from, source = from))
        if (n > there) owed += whoHas(one.party.who, one.formId, n - there, one.party.since).map { it.at(site.place) }
    }

    private fun whoHas(who: Holder, formId: Long, n: Int, since: Long): List<Owed> {
        val tracer = Tracer(Histories(ledger, since, settled), spent)
        // Out of nothing, as a rollback gives: its own rows at a chest are nobody's later deposit there, nor a loss.
        return tracer.trace(who, Load(formId, n), Leaving(Void, at = since)).filter { it.taker !is Vanished }.map { found ->
            val carrier = found.taker as? Carrier ?: return@map found
            Trails(ledger, tracer).pursue(carrier.player, formId, found.qty, found.since, found.trail.ways)
        }
    }

    /**
     * A giving back to a player, or a taking away, undone: it stands for as long as what it marked counts as given back.
     * What a player got is taken from them and goes to whoever paid; what was taken away goes back to whoever it was taken from.
     */
    private fun undoHands(note: HandNote, mark: PostingRef) {
        val hands = Hands(note, listOf(mark))
        val site = Site(note.hands, note.spot, listOf(note.run))
        val before = moves.size
        hands.unpaid(site)
        val settled = earlier.recordsAt(site)
        settled.associateWithTo(undone) { abs(it.share.qty) }
        // What was put down comes first: out of that the others get theirs.
        for (one in settled.sortedBy { it.share.qty }) {
            val from = one.party.source?.let(::storeOf)
            val n = abs(one.share.qty)
            val there = if (from == null) 0 else earlier.undidAt(from, one, n, put = true)
            val refs = if (from == null || there > 0) emptyList() else earlier.refsOf(one, from)
            val before = refs.isNotEmpty() && ledger.compensated(refs).size == refs.size
            if (!before) marks += refs
            val back = if (before) n else there
            when {
                note.back -> {
                    hands.handOver(one.formId, back, Party(Void))
                    hands.handOver(one.formId, n - back, one.party)
                }
                back < n -> hands.giveUp(one, n - back)
            }
        }
        hands.giveRest()
        if (moves.size == before) marks += mark
    }

    /** What the hands an earlier rollback gave to or took from give up, and get. */
    private inner class Hands(private val note: HandNote, private val marks: List<PostingRef>) {
        private val player = note.player

        // What the player was to get and has not got yet, by form.
        private val waiting = HashMap<Long, Int>()

        // What they were let off, by form: what was put down for it already is to go again, and to nobody.
        private val excused = HashMap<Long, Int>()

        // What was put down in place of what they did pay, by form.
        private val laid = HashMap<Long, Int>()

        // The piles of that, still to go to whoever paid.
        private val lying = HashMap<Long, Pair<Party, List<Owed>>>()

        // First what the player was to get and never got: that goes on without them.
        fun unpaid(site: Site) {
            for (debt in pending.sortedBy { it.item.qty }) {
                val n = abs(debt.at(site))
                when {
                    n == 0 -> Unit
                    // Somebody still to pay for it is given it all the same, and pays before they get it.
                    debt.item.qty > 0 && note.back -> handOver(debt.answer.formId, n, Party(PlayerInv(debt.item.player, 0)))
                    else -> {
                        debt.drop(site.place, n)
                        released += Owed(Carrier(debt.item.player), debt.item.formId, n)
                        if (note.back) unhanded(debt.item.formId, n) else letOff(debt.item, n)
                    }
                }
            }
            for (one in earlier.recordsAt(site)) laid.merge(one.formId, maxOf(0, -one.share.qty), Int::plus)
            for ((formId, n) in excused) drawn(laid, formId, n)
        }

        private fun unhanded(formId: Long, n: Int) {
            waiting.merge(formId, n, Int::plus)
        }

        /** They were to pay and never did: nothing moves, and it is on record that they were let off. */
        private fun letOff(debt: OwedItem, n: Int) {
            excused.merge(debt.formId, n, Int::plus)
            move(player, back = true, listOf(Owed(Carrier(player), debt.formId, n, since = debt.since)), Party(Void))
        }

        /** [n] of what was taken away: out of the pile it was put down as, if it was, or else out of nothing. */
        fun giveUp(one: Settlement, n: Int) {
            if (one.share.qty < 0) {
                val free = drawn(excused, one.formId, n)
                val there = { part: Int -> if (part == 0) emptyList() else whoHas(one.party.who, one.formId, part, one.party.since) }
                move(player, back = false, there(free), Party(Void))
                lying[one.formId] = one.party to lying[one.formId]?.second.orEmpty() + there(n - free)
                return
            }
            val put = drawn(laid, one.formId, n)
            val (party, piles) = lying[one.formId] ?: (one.party to emptyList())
            var left = put
            val (mine, others) = piles.flatMap { pile ->
                val part = minOf(left, pile.qty).also { left -= it }
                listOf(true to pile.of(part), false to pile.of(pile.qty - part)).filter { it.second.qty > 0 }
            }.partition { it.first }
            lying[one.formId] = party to others.map { it.second }
            // Off the ground it was taken, and there it goes; what came out of nothing, to nobody. What another paid was gone
            // for good, and undone again it is to be.
            val whose = (one.party.who as? PlayerHolder)?.uuid ?: player
            val nobodys = one.party.who == Void
            val ground = one.party.who is ItemEntityRef && one.party.source is WorldBlock
            val rest = Owed(Vanished(if (ground || whose != player) NOBODY else player), one.formId, if (nobodys) 0 else n - put)
            val all = mine.map { it.second } + listOf(rest).filter { it.qty > 0 }
            move(whose, back = !ground && !nobodys, all, one.party)
        }

        /** What was put down and nobody on record paid for. */
        fun giveRest() = lying.values.forEach { (party, piles) -> move(player, back = true, piles, party) }

        // How much of [n] there still is of it there, which is then used up.
        private fun drawn(from: MutableMap<Long, Int>, formId: Long, n: Int): Int {
            val taken = minOf(n, from[formId] ?: 0)
            from.merge(formId, -taken, Int::plus)
            return taken
        }

        /** [n] of what the player got, to whoever paid for it. */
        fun handOver(formId: Long, n: Int, party: Party) {
            // Out of their own hands and back into them: it is where it was.
            val own = (party.who as? PlayerHolder)?.uuid == player
            if (n == 0 || own && party.at > 0) return
            val direct = drawn(waiting, formId, n)
            // Let off a debt they got nothing then: what they are to pay with came to them before that.
            val since = if (own) party.since else note.run
            val held = if (n > direct) whoHas(note.hands, formId, n - direct, since) else emptyList()
            val all = held + listOf(Owed(Vanished(player), formId, direct)).filter { it.qty > 0 }
            val payer = (party.who as? PlayerHolder)?.uuid?.takeIf { it != player }
            // What the payer still owes was never looked at: it is as worn as what they had of it last.
            val seen = if (direct > 0 && payer != null && party.at == 0L) party.wearing(lastWorn(payer, formId, direct)) else party
            move(payer ?: player, back = payer != null, all, seen)
        }

        private fun lastWorn(who: UUID, formId: Long, n: Int): List<Int> = ledger
            .holderPage(PlayerInv(who, 0), 0, Long.MAX_VALUE, reverse = true, limit = n, keep = { it.itemFormId == formId })
            .entries.map { it.damage }.let(::wornOf)

        private fun move(to: UUID, back: Boolean, owed: List<Owed>, party: Party) {
            if (owed.isEmpty()) return
            val nowhere = back || party.who is PlayerHolder || party.who == Void
            val lay = if (nowhere) null else party.source as? WorldBlock ?: party.who.block ?: note.spot
            val kept = mapOf(owed.first().formId to Kept(worn = party.worn))
            moves += HandMove(to, back, owed, marks, Origin(kept, party.at, note.spot, undoes = true, lay, party.ref))
        }
    }
}

private fun storeOf(holder: Holder): Holder? = if (holder is Container || holder is EntitySlot) wholeOf(holder) else null
