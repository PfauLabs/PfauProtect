package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.forEachRow
import io.pfaumc.pfauprotect.storage.rocks.isIoError
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level

// A block can't say which item it was built from (a named box reads as a plain one), so the placed form
// is kept here while it stands. The batch calls exist because an explosion reaches these from the region
// thread, where one JNI trip per position costs a tick.
interface PlacedForms {
    fun formAt(at: WorldBlock): ByteArray?
    fun setFormAt(at: WorldBlock, form: ByteArray)
    fun clearFormAt(at: WorldBlock)
    fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray>

    /**
     * Forgets the forms of [positions] and files a [row] for each there was. Read off the region thread, and still only what
     * stood before the call: a block put down right after it keeps its own. With [some] a form that gets no row stays, and
     * all of them read as they are until that is known.
     */
    fun writeOff(positions: List<WorldBlock>, some: Boolean = false, row: (WorldBlock, ByteArray) -> Transfer?)

    fun takeFormAt(at: WorldBlock): ByteArray? = formAt(at).also { clearFormAt(at) }

    /** [form], kept outside the ledger since an older game, as its item is written now. */
    fun current(form: ByteArray): ByteArray = form
}

private const val FORMS = 0
private const val OWNERS = 1

// Notes are set from region threads, which must not wait on the writer, so a note goes into this
// overlay at once (reads look here first) and the writer removes it once written. A null value is a
// cleared note.
private data class NoteKey(val family: Int, val at: WorldBlock)

private sealed interface Queued

// Compared by identity: the writer takes a note off the overlay only if it is still this very write.
// [takenAt], when what was there was last taken, by the order of asking, where the writer has not come to that either.
private class NoteWrite(val key: NoteKey, val value: ByteArray?, val takenAt: Long) : Queued

// Notes to be cleared, and the rows for what they turn out to hold: with [some] not of all, which read as they are till then.
private class NoteWriteOff(
    val cleared: List<NoteWrite>,
    val some: Boolean,
    val at: Long,
    val row: (WorldBlock, ByteArray) -> Transfer?,
) : Queued

/** The notes against block positions, on their way to the base through the ledger's writer. */
internal class NoteOverlay(
    private val db: RocksDB,
    // By [FORMS] and [OWNERS].
    private val families: List<ColumnFamilyHandle>,
    private val gate: BaseGate,
    private val writeOptions: WriteOptions,
    private val progress: WriterProgress<*>,
    // Writes one transaction, and what else belongs into the same batch.
    private val file: (List<Transfer>, (WriteBatch) -> Unit) -> Unit,
) {
    private val pendingNotes = ConcurrentHashMap<NoteKey, NoteWrite>()
    private val noteQueue = LinkedBlockingQueue<Queued>()
    private val asked = AtomicLong()

    // What the writer took off `noteQueue` and could not write yet; the writer's alone.
    private val held = ArrayDeque<Queued>()

    val isEmpty: Boolean get() = noteQueue.isEmpty()

    fun note(family: Int, at: WorldBlock): ByteArray? {
        pendingNotes[NoteKey(family, at)]?.let { return it.value }
        return gate.reading({ null }) { db.get(families[family], blockKey(at)) }
    }

    fun notes(family: Int, positions: List<WorldBlock>): Map<WorldBlock, ByteArray> = gate.reading({ emptyMap() }) {
        if (positions.isEmpty()) return emptyMap()
        val found = HashMap<WorldBlock, ByteArray>(positions.size)
        val unsettled = positions.filter { at ->
            val pending = pendingNotes[NoteKey(family, at)] ?: return@filter true
            pending.value?.let { found[at] = it }
            false
        }
        if (unsettled.isEmpty()) return found
        val keys = unsettled.map(::blockKey)
        val values = db.multiGetAsList(List(keys.size) { families[family] }, keys)
        unsettled.forEachIndexed { i, at -> values[i]?.let { found[at] = it } }
        found
    }

    fun putNote(family: Int, at: WorldBlock, value: ByteArray?) {
        if (gate.closed) return
        val key = NoteKey(family, at)
        val write = NoteWrite(key, value, if (value == null) asked.incrementAndGet() else pendingNotes[key]?.takenAt ?: 0)
        pendingNotes[key] = write
        // Never dropped: a note is one per placed container or form, far fewer than the rows, and one left
        // only on the overlay would be gone after a restart.
        progress.offer(noteQueue, write, 1, bounded = false)
    }

    fun writeOff(family: Int, positions: List<WorldBlock>, some: Boolean, row: (WorldBlock, ByteArray) -> Transfer?) {
        if (gate.closed || positions.isEmpty()) return
        val at = asked.incrementAndGet()
        val cleared = positions.map { NoteWrite(NoteKey(family, it), null, at) }
        if (!some) for (note in cleared) pendingNotes[note.key] = note
        progress.offer(noteQueue, NoteWriteOff(cleared, some, at, row), 1, bounded = false)
    }

    /**
     * The writer's step ahead of each batch: every note taken off the queue, kept until the base takes it. In their order,
     * so a write-off finds in the base what was noted before it and nothing that was after.
     */
    fun writePending() {
        if (held.isEmpty()) noteQueue.drainTo(held)
        while (held.isNotEmpty()) {
            val notes = held.takeWhile { it is NoteWrite }.filterIsInstance<NoteWrite>()
            if (notes.isEmpty()) writeOff(held.first() as NoteWriteOff) else writeNotes(notes)
            val done = maxOf(notes.size, 1)
            repeat(done) { held.removeFirst() }
            progress.written.addAndGet(done.toLong())
        }
    }

    private fun writeOff(off: NoteWriteOff) = gate.reading({}) {
        val keys = off.cleared.map { blockKey(it.key.at) }
        val cfs = off.cleared.map { families[it.key.family] }
        val lost = HashSet<Int>()
        fun <T> alone(i: Int, read: () -> T?): T? = orNull({ lost += i }) { read() }
        val stood = orNull({}) { db.multiGetAsList(cfs, keys) } ?: keys.indices.map { alone(it) { db.get(cfs[it], keys[it]) } }
        // Read as it was, one may have been taken since by who broke the block, and is accounted for by that, whatever
        // stands there now.
        val taken = { note: NoteWrite -> off.some && (pendingNotes[note.key]?.takenAt ?: 0) > off.at }
        val rows = off.cleared.mapIndexed { i, note -> stood[i]?.takeUnless { taken(note) }?.let { alone(i) { off.row(note.key.at, it) } } }
        // One that is lost goes too, but where what it is of may stand there still.
        val gone = off.cleared.indices.filter { rows[it] != null || !off.some && it in lost }
        if (gone.isNotEmpty()) {
            file(rows.filterNotNull()) { batch -> for (i in gone) batch.delete(cfs[i], keys[i]) }
        }
        for (note in off.cleared) pendingNotes.remove(note.key, note)
    }

    // One that cannot be read, or no row be made of, is lost by itself: thrown on, it would stay ahead of every batch, and
    // nothing would be written any more. A base that cannot write is another matter, and is tried again.
    @Suppress("TooGenericExceptionCaught") // Whatever it is, it is that one's.
    private fun <T> orNull(onLost: () -> Unit, read: () -> T?): T? = try {
        read()
    } catch (failure: Exception) {
        if (failure.isIoError()) throw failure
        LOGGER.log(Level.SEVERE, "the note of a block could not be read and was dropped", failure)
        onLost()
        null
    }

    // On the writer thread. A note set again while this one waited stays on the overlay: only the
    // write that is still the latest for its position comes off it.
    private fun writeNotes(notes: List<NoteWrite>) {
        gate.reading({}) {
            WriteBatch().use { batch ->
                for (note in notes) {
                    val key = blockKey(note.key.at)
                    val value = note.value
                    val family = families[note.key.family]
                    if (value == null) batch.delete(family, key) else batch.put(family, key, value)
                }
                db.write(writeOptions, batch)
            }
            for (note in notes) pendingNotes.remove(note.key, note)
        }
    }

    private fun blockKey(at: WorldBlock): ByteArray =
        ByteWriter(UUID_SIZE + Zcode.SIZE).uuid(at.world).bytes(Zcode.encode(at.x, at.y, at.z)).toByteArray()
}

/** The two kinds of note: the form a placed block was built from, and the owner of a placed shulker box. */
internal class PlacedNotes(
    private val overlay: NoteOverlay,
    private val db: RocksDB,
    private val nestedOwnersCf: ColumnFamilyHandle,
) : PlacedForms {
    // Every box owner note, read whole at open: a box is broken on its region thread, which must not read
    // the base. ponytail: one entry per shulker box standing, plus any a plugin removed without a break;
    // load per chunk if that ever grows past memory.
    private val boxOwners = ConcurrentHashMap<WorldBlock, UUID>()

    // A damaged note costs one box its name, and must not keep the whole ledger from opening.
    fun loadBoxOwners() {
        var damaged = 0
        db.forEachRow(nestedOwnersCf) { key, value ->
            if (key.size == UUID_SIZE + Zcode.SIZE && value.size == UUID_SIZE) {
                val (x, y, z) = Zcode.decode(key, UUID_SIZE)
                boxOwners[WorldBlock(ByteReader(key).uuid(), x, y, z)] = ByteReader(value).uuid()
            } else {
                damaged++
            }
        }
        if (damaged > 0) LOGGER.warning("$damaged shulker box owner notes are damaged and were skipped")
    }

    // A shulker's loot table copies a handful of components onto the dropped item and the owner mark is
    // not among them, so a box loses its name every time it is broken. This remembers the name for as
    // long as the box stands, and hands it back at the break so the chain of custody survives the cycle.
    fun ownerAt(world: UUID, x: Int, y: Int, z: Int): UUID? = boxOwners[WorldBlock(world, x, y, z)]

    fun setOwnerAt(world: UUID, x: Int, y: Int, z: Int, owner: UUID) {
        val at = WorldBlock(world, x, y, z)
        boxOwners[at] = owner
        overlay.putNote(OWNERS, at, ByteWriter(UUID_SIZE).uuid(owner).toByteArray())
    }

    fun clearOwnerAt(world: UUID, x: Int, y: Int, z: Int) {
        val at = WorldBlock(world, x, y, z)
        boxOwners.remove(at)
        overlay.putNote(OWNERS, at, null)
    }

    override fun formAt(at: WorldBlock): ByteArray? = overlay.note(FORMS, at)

    override fun setFormAt(at: WorldBlock, form: ByteArray) = overlay.putNote(FORMS, at, form)

    override fun clearFormAt(at: WorldBlock) = overlay.putNote(FORMS, at, null)

    // Cleared only where there was one: most blocks an explosion or a rollback reaches were never placed, and a
    // clear for each would cost the region thread as much again as the read.
    override fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> =
        overlay.notes(FORMS, positions).also { found -> found.keys.forEach(::clearFormAt) }

    override fun writeOff(positions: List<WorldBlock>, some: Boolean, row: (WorldBlock, ByteArray) -> Transfer?) =
        overlay.writeOff(FORMS, positions, some, row)
}
