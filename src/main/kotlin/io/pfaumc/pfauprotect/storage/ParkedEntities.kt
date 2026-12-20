package io.pfaumc.pfauprotect.storage

import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

// The mob's UUID; its chunk's two coordinates and the time.
private const val KEY_SIZE = 16
private const val VALUE_SIZE = 16

/** A mob unloaded with its chunk: which chunk, and when. */
data class Parked(val uuid: UUID, val chunkX: Int, val chunkZ: Int, val at: Long)

/**
 * `parked` of one world's base: the chunk of it a mob a player had a hand in was last unloaded with, under the
 * mob's UUID. An unloaded mob is in no lookup by UUID, so a rollback would take one led off and left in a chunk
 * nobody is near for gone; this is where it goes to load it. Written over at every unload and let go when the mob
 * loads again, so a mob in the world has none and no rollback loads a chunk for it; never a row: it says where the
 * mob is, not what became of it. Unloads and loads arrive from a pool in any order, so each is weighed by its time,
 * the newer one standing.
 */
class ParkedEntities internal constructor(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    // The base's own, not synced: a mob a crash leaves unfiled is found where it was unloaded before, or not at all.
    private val writeOptions: WriteOptions,
    private val lock: ReentrantReadWriteLock,
    private val open: () -> Boolean,
) {
    // ponytail: an entry stays after its mob dies unloaded, 40 bytes each, of mobs a player touched only.
    @Synchronized
    fun park(parked: List<Parked>) = lock.read {
        if (!open()) return
        WriteBatch().use { batch ->
            for (one in parked) {
                if ((at(one.uuid)?.at ?: Long.MIN_VALUE) > one.at) continue
                val value = ByteWriter(VALUE_SIZE).intBE(one.chunkX).intBE(one.chunkZ).longBE(one.at).toByteArray()
                batch.put(cf, keyOf(one.uuid), value)
            }
            db.write(writeOptions, batch)
        }
    }

    /** The mobs loaded again at [time], in any world: an unload of this one filed later still stands. */
    @Synchronized
    fun loaded(uuids: List<UUID>, time: Long) = lock.read {
        if (!open()) return
        WriteBatch().use { batch ->
            for (uuid in uuids) if ((at(uuid)?.at ?: Long.MAX_VALUE) <= time) batch.delete(cf, keyOf(uuid))
            db.write(writeOptions, batch)
        }
    }

    fun at(uuid: UUID): Parked? = lock.read {
        if (!open()) return null
        val value = db.get(cf, keyOf(uuid)) ?: return null
        ByteReader(value).let { Parked(uuid, it.intBE(), it.intBE(), it.longBE()) }
    }

    private fun keyOf(uuid: UUID) = ByteWriter(KEY_SIZE).uuid(uuid).toByteArray()
}
