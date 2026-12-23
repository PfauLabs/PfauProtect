package io.pfaumc.pfauprotect.storage

import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch

// How many payloads are remembered by value. A repeat seen past them is interned again under a number of its own,
// which costs its bytes once more and nothing else: no row compares payload numbers, only reads them.
private const val RECENT_PAYLOADS = 4096

/**
 * Block entity and mob NBT, kept in the ledger and cited by number from the world bases. A mob's NBT holds its UUID
 * and position, so nearly every kill brings a value never seen: fsynced one at a time, as `RocksItemLog.InternTable`
 * does, each stalled its world's writer for a disk flush. Minted here in memory instead, and [sync] writes all of
 * them at once before the batch that cites them; the values themselves stay on disk, where only a lookup or a
 * rollback reads them.
 */
internal class PayloadTable(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    private val metaCf: ColumnFamilyHandle,
    private val counterKey: ByteArray,
    private val writeSynced: ((WriteBatch) -> Unit) -> Unit,
) {
    private var nextId = 0L
    private val staged = LinkedHashMap<FormKey, Long>()
    private val recent = object : LinkedHashMap<FormKey, Long>(RECENT_PAYLOADS, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<FormKey, Long>) = size > RECENT_PAYLOADS
    }

    // The highest number handed to this thread since it last synced: what the batch it is filling cites.
    private val cited = ThreadLocal<Long?>()

    // Held for a write and its fsync, apart from the lock on the maps: numbers are handed out while another world's
    // payloads are on their way to the disk.
    private val writing = Any()

    fun load() {
        nextId = db.readCounter(metaCf, counterKey)
    }

    // A number seen in `recent` may be another writer's, minted and not yet synced; it counts as cited here too, so
    // this caller's own sync covers it.
    // `staged` is asked too: a batch a failing disk refuses is minted again at every retry, and one of more payloads
    // than `recent` holds would stage another copy of each.
    @Synchronized
    fun idOf(value: ByteArray): Long {
        val key = FormKey(value)
        val id = recent[key] ?: staged[key] ?: nextId++.also {
            staged[key] = it
            recent[key] = it
        }
        cited.set(maxOf(id, cited.get() ?: id))
        return id
    }

    /**
     * Writes and fsyncs whatever was minted and not yet written, before a batch citing any of it goes to its own
     * base: the world bases flush their logs on timers of their own, and a row reaching the disk ahead of its
     * payload would, after a crash rewound the counter, name a value it never had. A write that fails keeps them
     * staged for the next call. A batch that cites none of them writes nothing here: a ledger that takes no writes
     * must not hold up a world whose rows need nothing from it, nor a slow one make it wait.
     */
    fun sync() {
        val last = cited.get() ?: return
        // Asked again under the lock: the write waited for may have been the one this batch needed.
        if (!onDisk(last)) synchronized(writing) { if (!onDisk(last)) writeStaged() }
        cited.remove()
    }

    // Staged in the order of their numbers and written all at once: every number below the first is on disk.
    @Synchronized
    private fun onDisk(id: Long): Boolean = staged.values.firstOrNull()?.let { id < it } ?: true

    // They stay staged until the write is through, so nobody takes them for written before.
    private fun writeStaged() {
        val (pending, next) = synchronized(this) { staged.toList() to nextId }
        writeSynced { batch ->
            for ((value, id) in pending) batch.put(cf, longBytes(id), value.form)
            batch.put(metaCf, counterKey, longBytes(next))
        }
        synchronized(this) { for ((value, _) in pending) staged.remove(value) }
    }

    fun valueOf(id: Long): ByteArray? = db.get(cf, longBytes(id))
}
