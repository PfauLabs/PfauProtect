package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.UndoNote
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.forEachUnder
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.RocksDBException
import org.rocksdb.WriteBatch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.math.abs

/**
 * What a debt answers for: what the rollback begun at [run] put back of [formId], and where. With [swap], the debt gives back
 * what was taken in its place, and what was given for that is taken again.
 */
class Answer(val run: Long, val formId: Long, val shares: List<Share>, val swap: Swap? = null)

/**
 * How many of a form a player owes a rollback, or below zero is owed by it, and who ran it. `since`, when the rollback's
 * window opened, lets the join follow what the player no longer holds into where they put it. `kept` is how something owed
 * to the player was with them, and goes back (a totem into the hand it was spent from).
 */
class Debt(
    val formId: Long,
    val qty: Int,
    val actor: UUID?,
    val since: Long = 0,
    val kept: Kept = Kept(),
    val answer: Answer? = null,
)

/** A [Debt] on record. `key` is where it is kept, to be forgiven once settled. */
class OwedItem(val player: UUID, val key: ByteArray, val debt: Debt) {
    val formId: Long get() = debt.formId
    val qty: Int get() = debt.qty
    val actor: UUID? get() = debt.actor
    val since: Long get() = debt.since

    // The number the key ends in is never used again.
    internal val number: Long get() = ByteReader(key.copyOfRange(UUID_SIZE, key.size)).longBE()
}

/** What undoing a rollback does to the records, in one write: after a crash either all of it stands or nothing does. */
class Exchange(
    val forgiven: List<OwedItem> = emptyList(),
    val owed: List<Pair<UUID, Debt>> = emptyList(),
    // How much of each settlement on record is undone.
    val undone: Map<Settlement, Int> = emptyMap(),
    val filed: List<Settlement> = emptyList(),
)

// What to make room for in a debt's value: its own numbers, then each slot's.
private const val DEBT_SIZE = 34
internal const val VAR_INT_SIZE = 5

// The answer of a debt that has none, where something is written behind it.
private const val NO_RUN = 0L

// How long a debt struck off is kept in mind: far longer than any join or undoing takes that may have read it before.
private const val STRUCK_NANOS = 3_600_000_000_000L
private const val NOTE_SIZE = 48

/** Writes that go down at once, each on its own; one the disk refuses is kept for [retry], and [write] says so. */
internal class KeptWrites(private val writeSynced: ((WriteBatch) -> Unit) -> Unit) {
    // In order.
    private val refused = ConcurrentLinkedQueue<(WriteBatch) -> Unit>()

    // The world has changed by then and nothing else tells of it: one that failed would be settled twice, or never.
    fun write(what: String, fill: (WriteBatch) -> Unit): Boolean = try {
        // Behind those refused before it: it may strike off what one of them has yet to put on record.
        val first = refused.isEmpty()
        if (first) {
            writeSynced(fill)
        } else {
            LOGGER.severe("$what waits with those the disk refused before it")
            refused += fill
        }
        first
    } catch (failure: RocksDBException) {
        LOGGER.log(Level.SEVERE, "$what could not be written; it is kept and tried again with the ledger's rows", failure)
        refused += fill
        false
    }

    /** Writes what the disk refused before; throws while it still refuses. On the ledger's writer. */
    // Any exception: what cannot be made a write of never will be, and would keep the ledger's rows waiting behind it.
    @Suppress("TooGenericExceptionCaught")
    fun retry() {
        while (true) {
            val fill = refused.peek() ?: return
            try {
                writeSynced(fill)
            } catch (failure: RocksDBException) {
                throw failure
            } catch (failure: Exception) {
                LOGGER.log(Level.SEVERE, "a debt or an undone rollback could not be written and was dropped", failure)
            }
            refused.remove()
        }
    }

    val none: Boolean get() = refused.isEmpty()

    /** The writer has stopped: what the disk still refuses is gone with this run of the server, and the log has to say so. */
    fun lose() {
        if (refused.isEmpty()) return
        LOGGER.severe("${refused.size} writes of debts and undone rollbacks are lost: each was logged when the disk refused it")
    }
}

/** The value a [Debt] is kept as. */
private class DebtCodec(private val registries: Registries) {
    // `since`, the slots, the answer and the wear each trail what was kept before them, so an older debt reads as one without,
    // and an older build reads the value up to what it knows and stops there. One that comes later is written with those before it.
    fun write(debt: Debt): ByteArray {
        val (slots, worn) = debt.kept.slots to debt.kept.worn
        val value = ByteWriter(DEBT_SIZE + VAR_INT_SIZE * (slots.size + worn.size))
            .varLong(debt.formId).varInt(debt.qty).byte(if (debt.actor == null) 0 else 1)
        debt.actor?.let { value.uuid(it) }
        val answer = debt.answer ?: if (worn.isEmpty()) null else Answer(NO_RUN, debt.formId, emptyList())
        val listed = slots.isNotEmpty() || answer != null
        if (debt.since > 0 || listed) value.varLong(debt.since)
        if (listed) value.ints(slots)
        if (answer != null) {
            value.varLong(answer.run).varLong(answer.formId).varInt(answer.shares.size)
            for (share in answer.shares) value.holder(share.place, registries).zigZagInt(share.qty).ref(share.got)
            value.swap(answer.swap)
        }
        if (worn.isNotEmpty()) value.ints(worn)
        return value.toByteArray()
    }

    fun read(bytes: ByteArray): Debt {
        val value = ByteReader(bytes)
        val formId = registries.form(value.varLong())
        val qty = value.varInt()
        val actor = if (value.byte() == 1) value.uuid() else null
        val since = if (value.remaining > 0) value.varLong() else 0
        val slots = value.intsIfAny()
        val answer = if (value.remaining > 0) answerIn(value).takeIf { it.run != NO_RUN } else null
        val kept = Kept(slots, value.intsIfAny())
        return Debt(formId, qty, actor, since, kept, answer)
    }

    private fun answerIn(value: ByteReader): Answer {
        val run = value.varLong()
        val formId = registries.form(value.varLong())
        val shares = List(value.varInt()) { Share(value.holder(registries), value.zigZagInt(), value.ref()) }
        return Answer(run, formId, shares, value.swap(registries))
    }
}

/**
 * The debts settled lately, on disk or still among the kept: whoever read one before that has it on their list still, and it is
 * not to be settled twice.
 */
internal class StruckOff(private val now: () -> Long = System::nanoTime) {
    private class Struck(val key: ByteArray, val at: Long)

    private val byNumber = ConcurrentHashMap<Long, Struck>()

    operator fun contains(item: OwedItem): Boolean = byNumber.containsKey(item.number)

    fun add(owed: List<OwedItem>) {
        for (item in owed) byNumber[item.number] = Struck(item.key, now())
    }

    /** Puts out of mind those settled so long ago that no such list is left, as far as they are [gone] from the disk. */
    fun forget(gone: (key: ByteArray) -> Boolean): List<Long> {
        val now = now()
        val old = byNumber.filterValues { now - it.at > STRUCK_NANOS && gone(it.key) }.keys.toList()
        old.forEach(byNumber::remove)
        return old
    }
}

// What rollbacks owe players who were not there to give it back, kept until they join: the player and an
// ever-growing number as the key, the form, the quantity and who ran the rollback as the value.
internal class Debts(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    private val gate: BaseGate,
    registries: Registries,
    private val book: UndoBook,
    writeSynced: ((WriteBatch) -> Unit) -> Unit,
) {
    val kept = KeptWrites(writeSynced)
    private val codec = DebtCodec(registries)

    private val struck = StruckOff()

    // Those the disk refused so far: whoever they are of may join before it takes them.
    private val unwritten = ConcurrentHashMap<Long, OwedItem>()

    private val nextOwed = AtomicLong(System.currentTimeMillis() * 1000)

    // Those being settled, and those an undoing took off the record while a join may have them read already.
    private val claimed = ConcurrentHashMap.newKeySet<Long>()

    /**
     * Owes a player's items to a rollback that could not reach them: they were offline. Written at once
     * and fsynced, because the rollback has already put the items back where they came from and the
     * only other record of the debt is in memory.
     */
    fun owe(player: UUID, debt: Debt) = putting(listOf(player to debt)) { (item) ->
        kept.write("a debt of $player, ${debt.qty} of the form ${debt.formId}") { put(it, item) }
    }

    // Read as soon as it is owed, it may have been settled by the time its turn comes to be written.
    private fun put(batch: WriteBatch, item: OwedItem) {
        if (item !in struck) batch.put(cf, item.key, codec.write(item.debt))
    }

    private fun putting(owed: List<Pair<UUID, Debt>>, write: (List<OwedItem>) -> Boolean) {
        val items = owed.map { (player, debt) ->
            val key = ByteWriter(UUID_SIZE + Long.SIZE_BYTES).uuid(player).longBE(nextOwed.getAndIncrement())
            OwedItem(player, key.toByteArray(), debt)
        }
        items.associateByTo(unwritten) { it.number }
        var refused = false
        try {
            refused = !write(items)
        } finally {
            if (!refused) items.forEach { unwritten.remove(it.number) }
        }
        // Settled while it was on its way to the disk: its end may have gone down before it did.
        forgive(items.filter(struck::contains))
    }

    /** [unclaimed]: without what is being settled right now. */
    fun owedBy(player: UUID, unclaimed: Boolean): List<OwedItem> =
        under(ByteWriter(UUID_SIZE).uuid(player).toByteArray()) { it.player == player }.filterNot { unclaimed && it.number in claimed }

    /** What everybody owes and is owed: as few as are offline between a rollback and their next join. */
    fun all(): List<OwedItem> = under(ByteArray(0)) { true }

    private fun under(prefix: ByteArray, theirs: (OwedItem) -> Boolean): List<OwedItem> = gate.reading({ emptyList() }) {
        // Before the disk is read: one it takes meanwhile is found there or here.
        val waiting = unwritten.values.filter(theirs)
        val found = ArrayList<OwedItem>()
        db.forEachUnder(cf, prefix, reverse = false) { key, bytes ->
            found += OwedItem(ByteReader(key).uuid(), key, codec.read(bytes))
            true
        }
        if (waiting.isNotEmpty()) {
            val written = found.mapTo(HashSet()) { it.number }
            val (done, still) = waiting.partition { it.number in written || it in struck }
            done.forEach { unwritten.remove(it.number) }
            found += still.sortedBy { it.number }
        }
        found.filterNot(struck::contains)
    }

    /** Whether the caller is the one to settle this debt: a join, or an undoing that takes it off the record. */
    fun claim(item: OwedItem): Boolean = claimed.add(item.number)

    /** Those left for the next join. One settled is never let go: who read it before that has it on their list still. */
    fun release(items: List<OwedItem>) = items.filter(::stands).forEach { claimed.remove(it.number) }

    /** Whether it is on record still. */
    fun stands(item: OwedItem): Boolean = gate.reading({ false }) {
        item !in struck && (unwritten.containsKey(item.number) || db.get(cf, item.key) != null)
    }

    fun forgive(owed: List<OwedItem>) {
        if (owed.isEmpty()) return
        // Also where the disk refuses it: they stand no more.
        struck.add(owed)
        gate.reading({}) {
            kept.write("the end of ${owed.size} debts") { batch -> for (item in owed) batch.delete(cf, item.key) }
            // Not while anything waits for the disk: a debt struck off on its way there would come back with what is written then.
            if (kept.none && unwritten.isEmpty()) claimed -= struck.forget { db.get(cf, it) == null }.toSet()
        }
    }

    fun exchange(all: Exchange) {
        putting(all.owed) { items ->
            kept.write("the undoing of a rollback") { batch ->
                for (item in all.forgiven) batch.delete(cf, item.key)
                for (item in items) put(batch, item)
                for ((settlement, qty) in all.undone) book.spend(batch, settlement, qty)
                for (settlement in all.filed) book.file(batch, settlement, nextOwed.getAndIncrement())
            }
        }
        // Not before: one that failed leaves them owed. Until then nobody else settles them, claimed as they are.
        // Once more by themselves: the write of one may have been on its way to the disk behind that.
        forgive(all.forgiven)
    }
}

/**
 * The rollbacks something is still being taken for, by themselves or by a join that pays a debt to them: it may be on its way
 * out of chest after chest, with what was taken there not on record yet.
 */
internal class Chases {
    private val runs = ConcurrentHashMap<Long, Int>()

    fun begin(run: Long) {
        runs.merge(run, 1, Int::plus)
    }

    fun end(run: Long) {
        runs.computeIfPresent(run) { _, n -> (n - 1).takeIf { it > 0 } }
    }

    fun any(of: List<Long>): Boolean = of.any(runs::containsKey)
}

/**
 * One rollback on record. `end` is when it was done with; where the server stopped under it, when the next one began,
 * 0 with none since. `undid`, the rollbacks it undid something of. A row of it may come until `last`.
 */
class RunNote(
    val start: Long,
    val end: Long,
    val actor: UUID?,
    val undid: List<Long> = emptyList(),
    val last: Long = if (end == 0L) 0 else end + ROW_LAG_MILLIS,
) {
    // Over before the next began, it is not at work under that.
    internal fun endedBy(next: RunNote?): RunNote = when {
        next == null || end > next.start -> this
        end == 0L -> RunNote(start, next.start, actor, undid, next.start)
        else -> RunNote(start, end, actor, undid, maxOf(end, minOf(last, next.start - 1)))
    }
}

// Runs, settlements and hands, each keyed by when the run began.
private const val UNDO = "undo:"
private val RUNS = "${UNDO}r".toByteArray()
private val SETTLED = "${UNDO}s".toByteArray()
private val HANDS = "${UNDO}h".toByteArray()

// How long after its last chunk a rollback may still write a row: a mob it leads home files its own on arrival.
private const val ROW_LAG_MILLIS = 1_000L

// How many rollbacks back one that still ran at some moment is looked for: a run taken for lost overlaps the next one or two.
private const val OVERLAPS = 4

private fun runKey(kind: ByteArray, run: Long) = ByteWriter(kind.size + Long.SIZE_BYTES).bytes(kind).longBE(run)

private fun settlement(key: ByteArray, value: ByteReader, registries: Registries): Settlement {
    val at = ByteReader(key.copyOfRange(SETTLED.size, key.size))
    val run = at.longBE()
    val place = at.holder(registries)
    val formId = registries.form(value.varLong())
    val qty = value.zigZagInt()
    val who = value.holder(registries)
    val since = value.varLong()
    val asItWas = value.varLong()
    val swap = value.swap(registries)
    val got = value.ref()
    // The void and the transaction 0 stand for none, where something is written behind them.
    val source = if (value.remaining > 0) value.holder(registries).takeIf { it != Void } else null
    val ref = if (value.remaining > 0) PostingRef(value.longBE(), value.byte()).takeIf { it.txId != 0L } else null
    return Settlement(run, formId, Share(place, qty, got), Party(who, since, asItWas, source, ref, value.intsIfAny()), swap, key)
}

/**
 * All that was ever settled, read the first time it is asked for: everybody one rollback follows goes by the same reading.
 */
// ponytail: still the whole history for each rollback and for each join of who owes one; an index of what stands by the posting
// and by the place it came out of if that gets slow, which is a new kind of record in the base.
internal class SettledOnce(read: () -> List<Settlement>) {
    private val ever by lazy(read)

    /** By the place it came out of, also what is undone since. */
    val bySource: Map<Holder?, List<Settlement>> by lazy { ever.groupBy { it.party.source } }

    val standing: List<Settlement> by lazy { ever.filter(::stands) }

    /** What was settled with what came out of these places, whichever rollback took it. */
    fun outOf(places: Set<Holder>): List<Settlement> = places.flatMap { bySource[it].orEmpty() }.filter(::stands)
}

private fun stands(one: Settlement) = one.share.qty != 0 || one.party.who is ItemEntityRef

/** Reads the settlements [UndoBook] files. */
internal class Settlements(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    private val gate: BaseGate,
    private val registries: Registries,
) {
    // A place no row names has nothing settled, and asking must not number it.
    private val known = IdResolver { ns, uuid -> registries.lookupUuid(ns, uuid) ?: -1 }

    /** What the rollback begun at [run] settled for what it put back at [place]. */
    fun of(run: Long, place: Holder): List<Settlement> =
        read(runKey(SETTLED, run).holder(place, known).toByteArray(), from = null).filter(::stands)

    /** What the rollbacks begun at [since] or later settled. */
    fun since(since: Long): List<Settlement> = read(SETTLED, runKey(SETTLED, since).toByteArray()).filter(::stands)

    /** Whatever was settled, also what is undone since where it says who had paid. */
    fun ever(): List<Settlement> = read(SETTLED, runKey(SETTLED, 0).toByteArray())

    /** The postings by which what the rollbacks of [runs] settled left where it was; a late join's come long after the run. */
    fun carriedBy(runs: (Long) -> Boolean): Set<Long> = ever().filter { runs(it.run) }.mapNotNullTo(HashSet()) { it.party.ref?.txId }

    private fun read(prefix: ByteArray, from: ByteArray?): List<Settlement> = gate.reading({ emptyList() }) {
        val found = ArrayList<Settlement>()
        db.forEachUnder(cf, prefix, reverse = false, from = from) { key, bytes ->
            found += settlement(key, ByteReader(bytes), registries)
            true
        }
        found
    }
}

/**
 * What each rollback took for what it put back, and gave to whom, so that undoing the rollback gives it back. Kept in the
 * `meta` family beside the counters, which an older build reads by key and never walks.
 */
internal class UndoBook(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    private val gate: BaseGate,
    private val registries: Registries,
) {
    fun fileRun(batch: WriteBatch, run: RunNote) {
        val value = ByteWriter(NOTE_SIZE).longBE(run.end).byte(if (run.actor == null) 0 else 1)
        run.actor?.let { value.uuid(it) }
        value.varInt(run.undid.size)
        for (earlier in run.undid) value.longBE(earlier)
        batch.put(cf, runKey(RUNS, run.start).toByteArray(), value.toByteArray())
    }

    /** Files a note, the [index]th under this [number]; [ref] is the posting that carried it out of the place it was in. */
    fun file(batch: WriteBatch, note: UndoNote, number: Long, index: Int = 0, ref: PostingRef? = null) {
        when (note) {
            is Settlement -> {
                val key = runKey(SETTLED, note.run).holder(note.share.place, registries).longBE(number).intBE(index)
                batch.put(cf, key.toByteArray(), valueOf(note, note.share.qty, note.party.ref ?: ref))
            }
            is HandNote -> {
                val value = ByteWriter(NOTE_SIZE).byte(if (note.back) 1 else 0).longBE(note.mark.txId).byte(note.mark.ordinal)
                value.holder(note.spot ?: Void, registries).longBE(number)
                // By its mark as well: two commands may have added to one pile.
                val key = runKey(HANDS, note.run).holder(note.hands, registries).longBE(note.mark.txId).byte(note.mark.ordinal)
                batch.put(cf, key.toByteArray(), value.toByteArray())
            }
        }
    }

    /**
     * So many of a settlement undone: what is left of it stays on record. One of a pile put down again stays with nothing left
     * too: that pile is on the way from the one before it to the one that an undoing of this puts down. So does what somebody
     * paid, for [ever] alone: undone, it went into their hands, and is not where it was taken from.
     */
    fun spend(batch: WriteBatch, settlement: Settlement, qty: Int) {
        if (qty == 0) return
        val key = checkNotNull(settlement.key) { "a settlement that is not on record was undone" }
        val whole = settlement.share.qty
        val pile = whole < 0 && settlement.party.who is ItemEntityRef
        val paid = whole > 0 && settlement.party.who !is ItemEntityRef
        if (qty >= abs(whole) && !pile && !paid) return batch.delete(cf, key)
        // What was made of it went back in part, as the item itself: so does the rest.
        val party = settlement.party.wearing(settlement.party.worn.drop(qty))
        val rest = Settlement(settlement.run, settlement.formId, settlement.share, party)
        batch.put(cf, key, valueOf(rest, if (whole > 0) whole - qty else whole + qty, settlement.party.ref))
    }

    private fun valueOf(note: Settlement, qty: Int, ref: PostingRef?): ByteArray {
        val value = ByteWriter(NOTE_SIZE).varLong(note.formId).zigZagInt(qty).holder(note.party.who, registries)
        value.varLong(note.party.since).varLong(note.party.at)
        value.swap(note.swap).ref(note.share.got)
        val (source, worn) = note.party.source to note.party.worn
        val from = ref.takeIf { source != null }
        if (source != null || worn.isNotEmpty()) value.holder(source ?: Void, registries)
        if (from != null || worn.isNotEmpty()) value.longBE(from?.txId ?: 0).byte(from?.ordinal ?: 0)
        if (worn.isNotEmpty()) value.ints(worn)
        return value.toByteArray()
    }

    /** Whose hands the rollback begun at [run] gave back to or took from. */
    fun hands(run: Long): List<HandNote> = gate.reading({ emptyList() }) {
        val prefix = runKey(HANDS, run).toByteArray()
        val found = ArrayList<HandNote>()
        db.forEachUnder(cf, prefix, reverse = false) { key, bytes ->
            val hands = ByteReader(key.copyOfRange(prefix.size, key.size)).holder(registries)
            val value = ByteReader(bytes)
            val back = value.byte() == 1
            val mark = PostingRef(value.longBE(), value.byte())
            found += HandNote(run, hands, back, value.holder(registries) as? WorldBlock, mark, value.longBE())
            true
        }
        found
    }

    /** Every rollback on record, oldest first. */
    fun runs(): List<RunNote> = gate.reading({ emptyList() }) {
        val found = ArrayList<RunNote>()
        db.forEachUnder(cf, RUNS, reverse = false) { key, bytes ->
            found += runNote(key, bytes)
            true
        }
        found.mapIndexed { i, run -> run.endedBy(found.getOrNull(i + 1)) }
    }

    /** The rollbacks that ran at [time]; more than one where one taken for lost was still at work under the next. */
    fun runsAt(time: Long): List<RunNote> = gate.reading({ emptyList() }) {
        val found = ArrayList<RunNote>()
        var seen = 0
        var after: RunNote? = null
        db.forEachUnder(cf, RUNS, reverse = false, from = runKey(RUNS, time + 1).toByteArray()) { key, bytes ->
            after = runNote(key, bytes)
            false
        }
        db.forEachUnder(cf, RUNS, reverse = true, from = runKey(RUNS, time).toByteArray()) { key, bytes ->
            val run = runNote(key, bytes)
            val ended = run.endedBy(after)
            if (if (run.end == 0L) seen == 0 else ended.last >= time) found += ended
            after = run
            ++seen < OVERLAPS
        }
        found
    }

    private fun runNote(key: ByteArray, bytes: ByteArray): RunNote {
        val value = ByteReader(bytes)
        val end = value.longBE()
        val actor = if (value.byte() == 1) value.uuid() else null
        return RunNote(ByteReader(key.copyOfRange(RUNS.size, key.size)).longBE(), end, actor, List(value.varInt()) { value.longBE() })
    }

    /** Which rollbacks a purge up to [cutoff] lets go of: those that ended before it. */
    fun endedBefore(cutoff: Long): (Long) -> Boolean {
        val kept = runs().filter { it.end == 0L || it.last >= cutoff }.mapTo(HashSet()) { it.start }
        return { run -> run < cutoff && run !in kept }
    }

    /**
     * Lets go of the rollbacks of [gone] with every row of theirs: not before, the rows would find nothing to undo by. What a
     * late join settled for one stays while the posting it left by does, one of [standing].
     */
    fun purge(batch: WriteBatch, gone: (Long) -> Boolean, standing: Set<Long>) {
        for (kind in listOf(RUNS, SETTLED, HANDS)) {
            db.forEachUnder(cf, kind, reverse = false) { key, bytes ->
                val run = ByteReader(key.copyOfRange(kind.size, kind.size + Long.SIZE_BYTES)).longBE()
                val stays = kind === SETTLED && standing.isNotEmpty() &&
                    settlement(key, ByteReader(bytes), registries).party.ref?.txId in standing
                if (gone(run) && !stays) batch.delete(cf, key)
                true
            }
        }
    }
}

// With a leading byte that says whether there is one, as more may follow it.
private fun ByteWriter.ints(all: List<Int>) {
    varInt(all.size)
    for (one in all) varInt(one)
}

private fun ByteReader.intsIfAny(): List<Int> = if (remaining > 0) List(varInt()) { varInt() } else emptyList()

private fun ByteWriter.swap(swap: Swap?): ByteWriter {
    if (swap == null) return byte(0)
    return byte(1).varLong(swap.tookForm).varInt(swap.tookQty).varLong(swap.gaveForm).varInt(swap.gaveQty).varLong(swap.since)
}

private fun ByteWriter.ref(ref: PostingRef?): ByteWriter = if (ref == null) byte(0) else byte(1).longBE(ref.txId).byte(ref.ordinal)

private fun ByteReader.ref(): PostingRef? = if (byte() == 0) null else PostingRef(longBE(), byte())

private fun ByteReader.swap(names: IdLookup): Swap? =
    if (byte() == 0) null else Swap(names.form(varLong()), varInt(), names.form(varLong()), varInt(), varLong())
