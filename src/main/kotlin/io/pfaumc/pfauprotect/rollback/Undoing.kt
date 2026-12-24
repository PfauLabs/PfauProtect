package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.Exchange
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.RunNote
import java.util.UUID
import kotlin.math.abs

// How long an undoing waits for a join that is settling a debt of the rollback it undoes, and how often it looks.
private const val JOIN_MILLIS = 10_000L
private const val JOIN_POLL_MILLIS = 50L

// Enough of what one rollback took out of one container of one form.
private const val TAKEN_ROWS = 1000

/** So many of a form to be put down in the world, where they lay when they were taken. */
internal class Laid(val at: WorldBlock, val gift: Gift)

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

    /** [n] of what it answers for at a place is not owed any more; one that gives back something made of it goes whole. */
    fun drop(place: Holder, n: Int) {
        var left = n
        shares = shares.mapNotNull { share ->
            val part = if (share.place == place) minOf(left, abs(share.qty)) else 0
            left -= part
            Share(share.place, if (share.qty > 0) share.qty - part else share.qty + part).takeIf { it.qty != 0 }
        }
        qty = if (answer.swap != null) 0 else qty - n
    }

    fun rest(): Debt? {
        val left = Answer(answer.run, answer.formId, shares)
        val signed = if (item.qty > 0) qty else -qty
        return if (qty > 0) Debt(item.formId, signed, item.actor, item.since, item.slots, left) else null
    }
}

/** What the rollbacks undone here left on record. */
private class Earlier(private val ledger: RocksItemLog, private val undid: List<Undid>, private val order: Order) {
    private val runs: Map<Long, List<RunNote>> = undid.map { it.at }.distinct().associateWith(ledger::runsAt)
    private val records = HashMap<Pair<Long, Holder>, List<Settlement>>()
    private val pool = Spent()

    /** Which of them ran at that time. */
    fun at(time: Long): List<Long> = runs.getValue(time).map { it.start }

    // An apply takes the debts it may strike off away from any join, which would settle them meanwhile; one being settled
    // this moment is waited for, and is then on record as settled.
    fun debts(others: List<Long>): List<Pending> {
        val ran = runs.values.flatten().map { it.start } + others
        fun read() = ledger.allOwed().filter { item -> item.debt.answer?.let { it.run in ran } == true }
        val found = read()
        if (order.run == 0L || found.isEmpty()) return found.map(::Pending)
        val until = System.currentTimeMillis() + JOIN_MILLIS
        val claimed = found.filter { item ->
            while (!ledger.claim(item)) {
                if (System.currentTimeMillis() > until) return@filter false
                Thread.sleep(JOIN_POLL_MILLIS)
            }
            true
        }.mapTo(HashSet()) { it.number }
        ledger.drain()
        return read().filter { it.number in claimed }.map(::Pending)
    }

    fun recordsAt(site: Site): List<Settlement> =
        site.runs.flatMap { run -> records.getOrPut(run to site.place) { ledger.settled(run, site.place) } }

    /** How many of the form an entity's slots lost since to somebody: that is not taken away with it. */
    fun goneFrom(site: Site, formId: Long): Int {
        val until = if (order.run == 0L) Long.MAX_VALUE else order.run - 1
        val rows = ledger.holderPage(site.place, site.runs.min(), until, limit = ENTITY_ROWS, keep = {
            it.itemFormId == formId && it.cause != Cause.ROLLBACK
        }).entries
        return maxOf(0, -rows.sumOf { it.qty })
    }

    /** How much of [want] of an earlier settlement this undoing itself puts into, or takes out of, a chest on its way. */
    fun undidAt(place: Holder, one: Settlement, want: Int, put: Boolean): Int {
        val whole = undid.filter { it.place == place && it.formId == one.formId && it.qty > 0 == put && one.run in at(it.at) }
        return pool.take(listOf(place, one.formId, one.run, put), whole.sumOf { abs(it.qty) }, want)
    }

    /** The postings the earlier rollback took it out by. */
    fun refsOf(one: Settlement, from: Holder): List<PostingRef> = one.party.ref?.let(::listOf) ?: run {
        val end = ledger.runsAt(one.run).firstOrNull { it.start == one.run }?.end?.takeIf { it > 0 } ?: Long.MAX_VALUE
        ledger.holderPage(from, one.run, end, limit = TAKEN_ROWS, keep = {
            it.cause == Cause.ROLLBACK && it.qty < 0 && it.itemFormId == one.formId
        }).entries.map { it.ref }
    }
}

/**
 * What undoing earlier rollbacks comes to beyond the blocks and the slots: whoever one of them took from for what it put
 * back gets that again, as far as the undoing took it out there, whoever it gave something to pays again, and a debt nobody
 * has paid yet is struck off. Read whole before anything of it is done, so a preview tells what an apply does. Off the region
 * threads: it reads the ledger.
 */
internal class Undoing(
    private val ledger: RocksItemLog,
    private val undid: List<Undid>,
    private val notes: List<HandNote>,
    private val order: Order,
    private val spent: Spent,
) {
    private val earlier = Earlier(ledger, undid, order)
    private val undone = LinkedHashMap<Settlement, Int>()
    private val filed = ArrayList<Settlement>()
    private val pending: List<Pending> = earlier.debts(notes.map { it.run })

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

    /** Whether a rollback from before these records were kept is among those undone: what it took does not go back. */
    var unrecorded = false
        private set

    init {
        for ((key, all) in undid.groupBy { Triple(it.place, it.formId, earlier.at(it.at)) }) {
            val (place, formId, ran) = key
            val site = Site(place, all.first().spot, ran)
            when {
                ran.isEmpty() -> unrecorded = true
                // Put in by the earlier rollback and taken out now, it was paid for; taken out by it, somebody got it.
                formId != null -> undo(site, formId, -all.sumOf { it.qty })
                else -> undoAll(site)
            }
        }
        notes.forEach(::undoHands)
    }

    val empty: Boolean get() = undid.isEmpty() && notes.isEmpty()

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
        if (n <= 0 || debt.answer.swap != null && n < debt.shares.sumOf { abs(it.qty) }) return 0
        debt.drop(site.place, n)
        released += Owed(Carrier(debt.item.player), debt.answer.formId, n)
        val party = Party(PlayerInv(debt.item.player, 0), debt.item.since)
        file(debt.answer.formId, Share(site.place, if (here > 0) -n else n), party)
        return n
    }

    private fun file(formId: Long, share: Share, party: Party) {
        filed += Settlement(order.run, formId, share, party)
    }

    private fun giveBack(one: Settlement, n: Int, site: Site) {
        val from = storeOf(one.party.source ?: one.party.who)
        val there = if (from == null) 0 else returnedTo(from, one, n)
        val rest = n - there
        val refs = if (from == null || rest == 0) emptyList() else earlier.refsOf(one, from)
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
        if (who is PlayerHolder) {
            // What was made of it goes back as it was, and what was given for that is taken again; a part of it cannot.
            val swap = one.swap?.takeIf { rest == one.share.qty }
            owing += who.uuid to if (swap == null) {
                Debt(one.formId, -rest, order.actor, one.party.at, answer = answer)
            } else {
                Debt(swap.tookForm, -swap.tookQty, order.actor, answer = Answer(order.run, one.formId, answer.shares, swap))
            }
        } else if (who != Void && lay != null) {
            laid += Laid(lay, Gift(one.formId, rest, asOf = one.party.at, answer = answer))
        }
    }

    // How much of it this same undoing puts back into the chest it was taken out of: that is not handed out as well. What
    // it puts back there past what the place gave up is taken out again.
    private fun returnedTo(from: Holder, one: Settlement, n: Int): Int {
        val there = earlier.undidAt(from, one, abs(one.share.qty), put = true)
        if (there > n) owed += Owed(Stored(from), one.formId, there - n)
        return minOf(there, n)
    }

    private fun takeBack(one: Settlement, n: Int, site: Site) {
        val from = storeOf(one.party.who)
        val there = if (from == null) 0 else earlier.undidAt(from, one, n, put = false)
        if (from != null && there > 0) file(one.formId, Share(site.place, there), Party(from, source = from))
        if (n > there) owed += whoHas(one.party.who, one.formId, n - there, one.party.since).map { it.at(site.place) }
    }

    private fun whoHas(who: Holder, formId: Long, n: Int, since: Long): List<Owed> {
        val tracer = Tracer(Histories(ledger, since), spent)
        return tracer.trace(who, Load(formId, n), Leaving(at = since)).filter { it.taker !is Vanished }.map { found ->
            val carrier = found.taker as? Carrier ?: return@map found
            Trails(ledger, tracer).pursue(carrier.player, formId, found.qty, found.since)
        }
    }

    /**
     * A giving back to a player, or a taking away, undone: it stands for as long as what it marked counts as given back.
     * What a player got is taken from them and goes to whoever paid; what was taken away goes back to them.
     */
    private fun undoHands(note: HandNote) {
        val mark = ledger.compensated(listOf(note.mark))[note.mark]?.let { PostingRef(it, 0) } ?: return
        val hands = Hands(note, listOf(mark))
        val site = Site(note.hands, note.spot, listOf(note.run))
        val before = moves.size
        hands.unpaid(site)
        val settled = earlier.recordsAt(site)
        settled.associateWithTo(undone) { abs(it.share.qty) }
        for (one in settled) {
            val from = one.party.source?.let(::storeOf)
            val refs = if (from == null) emptyList() else earlier.refsOf(one, from)
            val back = refs.isNotEmpty() && ledger.compensated(refs).size == refs.size
            if (!back) marks += refs
            when {
                note.back -> hands.handOver(one.formId, abs(one.share.qty), if (back) Party(Void) else one.party)
                !back -> hands.giveUp(one)
            }
        }
        if (moves.size == before) marks += mark
    }

    /** What the hands an earlier rollback gave to or took from give up, and get. */
    private inner class Hands(private val note: HandNote, private val marks: List<PostingRef>) {
        private val player = note.player

        // What the player was to get and has not got yet, by form.
        private val waiting = HashMap<Long, Int>()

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
                        if (note.back) unhanded(debt.item.formId, n) else letOff(debt.item.formId, n)
                    }
                }
            }
        }

        private fun unhanded(formId: Long, n: Int) {
            waiting.merge(formId, n, Int::plus)
        }

        /** They were to pay and never did: nothing moves, and it is on record that they were let off. */
        private fun letOff(formId: Long, n: Int) = move(player, back = true, listOf(Owed(Carrier(player), formId, n)), Party(Void))

        /** What was taken away: out of the pile it was put down as, if it was, or else out of nothing. */
        fun giveUp(one: Settlement) {
            val n = abs(one.share.qty)
            if (one.share.qty < 0) {
                move(player, back = true, whoHas(one.party.who, one.formId, n, one.party.since), one.party)
                return
            }
            val laid = earlier.recordsAt(Site(note.hands, note.spot, listOf(note.run)))
                .filter { it.formId == one.formId && it.share.qty < 0 }
                .sumOf { -it.share.qty }
            val rest = n - laid
            if (rest > 0) move(player, back = true, listOf(Owed(Vanished(player), one.formId, rest)), one.party)
        }

        /** [n] of what the player got, to whoever paid for it. */
        fun handOver(formId: Long, n: Int, party: Party) {
            val direct = minOf(n, waiting[formId] ?: 0)
            waiting[formId] = (waiting[formId] ?: 0) - direct
            val held = if (n > direct) whoHas(note.hands, formId, n - direct, note.run) else emptyList()
            val all = held + listOf(Owed(Vanished(player), formId, direct)).filter { it.qty > 0 }
            val payer = (party.who as? PlayerHolder)?.uuid?.takeIf { it != player }
            move(payer ?: player, back = payer != null, all, party)
        }

        private fun move(to: UUID, back: Boolean, owed: List<Owed>, party: Party) {
            if (owed.isEmpty()) return
            val nowhere = back || party.who is PlayerHolder || party.who == Void
            val lay = if (nowhere) null else party.source as? WorldBlock ?: party.who.block ?: note.spot
            moves += HandMove(to, back, owed, marks, Origin(at = party.at, spot = note.spot, undoes = true, lay = lay))
        }
    }
}

private fun storeOf(holder: Holder): Holder? = if (holder is Container || holder is EntitySlot) wholeOf(holder) else null
