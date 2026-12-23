package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.forEachRow
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

// A block can't say which item it was built from (a named box reads as a plain one), so the placed form
// is kept here while it stands. The batch calls exist because an explosion reaches these from the region
// thread, where one JNI trip per position costs a tick.
interface PlacedForms {
    fun formAt(at: WorldBlock): ByteArray?
    fun setFormAt(at: WorldBlock, form: ByteArray)
    fun clearFormAt(at: WorldBlock)
    fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray>

    fun takeFormAt(at: WorldBlock): ByteArray? = formAt(at).also { clearFormAt(at) }
}

private const val FORMS = 0
private const val OWNERS = 1
private const val UUID_SIZE = 16

// Notes are set from region threads, which must not wait on the writer, so a note goes into this
// overlay at once (reads look here first) and the writer removes it once written. A null value is a
// cleared note.
private data class NoteKey(val family: Int, val at: WorldBlock)

// Compared by identity: the writer takes a note off the overlay only if it is still this very write.
private class NoteWrite(val key: NoteKey, val value: ByteArray?)

/** The notes against block positions, on their way to the base through the ledger's writer. */
internal class NoteOverlay(
    private val db: RocksDB,
    private val placedFormsCf: ColumnFamilyHandle,
    private val nestedOwnersCf: ColumnFamilyHandle,
    private val gate: BaseGate,
    private val writeOptions: WriteOptions,
    private val progress: WriterProgress<*>,
) {
    private val pendingNotes = ConcurrentHashMap<NoteKey, NoteWrite>()
    private val noteQueue = LinkedBlockingQueue<NoteWrite>()

    // What the writer took off `noteQueue` and could not write yet; the writer's alone.
    private var heldNotes: List<NoteWrite>? = null

    val isEmpty: Boolean get() = noteQueue.isEmpty()

    fun note(family: Int, at: WorldBlock): ByteArray? {
        pendingNotes[NoteKey(family, at)]?.let { return it.value }
        return gate.reading({ null }) { db.get(familyOf(family), blockKey(at)) }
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
        val values = db.multiGetAsList(List(keys.size) { familyOf(family) }, keys)
        unsettled.forEachIndexed { i, at -> values[i]?.let { found[at] = it } }
        found
    }

    fun putNote(family: Int, at: WorldBlock, value: ByteArray?) {
        if (gate.closed) return
        val write = NoteWrite(NoteKey(family, at), value)
        pendingNotes[write.key] = write
        // Never dropped: a note is one per placed container or form, far fewer than the rows, and one left
        // only on the overlay would be gone after a restart.
        progress.offer(noteQueue, write, 1, bounded = false)
    }

    /** The writer's step ahead of each batch: every note taken off the queue, kept until the base takes it. */
    fun writePending() {
        val notes = heldNotes ?: ArrayList<NoteWrite>().also { noteQueue.drainTo(it) }
        if (notes.isNotEmpty()) {
            heldNotes = notes
            writeNotes(notes)
            heldNotes = null
            progress.written.addAndGet(notes.size.toLong())
        }
    }

    private fun familyOf(family: Int) = if (family == FORMS) placedFormsCf else nestedOwnersCf

    // On the writer thread. A note set again while this one waited stays on the overlay: only the
    // write that is still the latest for its position comes off it.
    private fun writeNotes(notes: List<NoteWrite>) {
        gate.reading({}) {
            WriteBatch().use { batch ->
                for (note in notes) {
                    val key = blockKey(note.key.at)
                    val value = note.value
                    if (value == null) batch.delete(familyOf(note.key.family), key) else batch.put(familyOf(note.key.family), key, value)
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

    override fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> = formsAt(positions).also { clearFormsAt(positions) }

    fun formsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> = overlay.notes(FORMS, positions)

    fun clearFormsAt(positions: List<WorldBlock>) {
        for (at in positions) overlay.putNote(FORMS, at, null)
    }
}
