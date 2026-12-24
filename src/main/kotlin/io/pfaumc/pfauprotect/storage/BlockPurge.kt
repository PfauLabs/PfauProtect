package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.storage.rocks.ChunkedBatch
import io.pfaumc.pfauprotect.storage.rocks.forEachRow
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteOptions

/** The families of one world's base a purge takes rows and index entries from. */
internal class PurgedFamilies(
    val rows: ColumnFamilyHandle,
    val entities: ColumnFamilyHandle,
    val byChunk: ColumnFamilyHandle,
    val byActor: ColumnFamilyHandle,
    val byBroken: ColumnFamilyHandle,
)

/**
 * One purge of a world's base, what [BlockLog.purgeBefore] runs. A row and its index entries go in one write, the
 * entries worked out from the row as the writer filed them rather than found by a read per entry.
 */
internal class BlockPurge(
    private val db: RocksDB,
    private val families: PurgedFamilies,
    private val registries: Registries,
    private val options: WriteOptions,
    private val cutoff: Long,
) {
    // The entries of `by_actor` and `by_broken` the old rows left standing should have, summed by hash.
    private var expected = 0L

    fun run(dryRun: Boolean): Pair<Int, Int> = ChunkedBatch(db, options).use { batch ->
        val purged = purgeRows(batch.takeUnless { dryRun }) to purgeEntities(batch.takeUnless { dryRun })
        batch.flush()
        // An entry no row accounts for: its row could not be read, or went without it in a purge an older build was
        // stopped in. `BrokenBlocks.each` counts entries and never asks for the row, so none may stay.
        val indexes = listOf(families.byActor, families.byBroken)
        if (!dryRun && indexes.sumOf(::standing) != expected) indexes.forEach { sweep(it, batch) }
        batch.flush()
        purged
    }

    // `batch` is null for a purge that only counts.
    private fun purgeRows(batch: ChunkedBatch?): Int {
        var purged = 0
        var position: ByteArray? = null
        var held: Pair<ByteArray, List<Pair<ColumnFamilyHandle, ByteArray>>>? = null
        db.forEachRow(families.rows) { key, value ->
            val here = key.copyOfRange(0, Zcode.SIZE)
            if (!here.contentEquals(position)) {
                position = here
                held = null
            }
            // Any later row of the position, old or not, means the one held is no longer its newest old row.
            held?.let { (old, entries) ->
                expected -= entries.sumOf { (_, entry) -> hashOf(entry) }
                batch?.deleteWhole(entries + (families.byChunk to chunkKey(old, BLOCK_PLANE)) + (families.rows to old))
                purged++
            }
            held = if (timeAt(key, Zcode.SIZE) < cutoff) key to entriesOf(key, value) else null
            expected += held?.second.orEmpty().sumOf { (_, entry) -> hashOf(entry) }
        }
        return purged
    }

    private fun purgeEntities(batch: ChunkedBatch?): Int {
        var purged = 0
        db.forEachRow(families.entities) { key, value ->
            if (timeAt(key, Zcode.SIZE) >= cutoff) return@forEachRow
            val named = EntityCodec.decodeOrNull(key, value, registries)?.indexedUnder().orEmpty()
            val entries = named.mapNotNull { registries.lookupUuid(RegistryNamespace.PLAYER, it) }
                .map { families.byActor to actorKey(it, key) }
            batch?.deleteWhole(entries + (families.byChunk to chunkKey(key, ENTITY_PLANE)) + (families.entities to key))
            purged++
        }
        return purged
    }

    private fun entriesOf(key: ByteArray, value: ByteArray): List<Pair<ColumnFamilyHandle, ByteArray>> {
        val actor = BlockCodec.actorNumberOf(value) ?: return emptyList()
        val broken = BlockCodec.decodeOrNull(key, value, registries)?.takeIf { it.cause in BROKEN_CAUSES }
        return listOfNotNull(
            families.byActor to actorKey(actor, key),
            broken?.let { families.byBroken to actorKey(it.stateBefore, key) },
        )
    }

    private fun standing(index: ColumnFamilyHandle): Long {
        var sum = 0L
        db.forEachRow(index) { key, _ -> if (old(key)) sum += hashOf(key) }
        return sum
    }

    private fun sweep(index: ColumnFamilyHandle, batch: ChunkedBatch) = db.forEachRow(index) { key, _ ->
        if (!old(key)) return@forEachRow
        val row = rowKeyOf(key)
        if (db.get(families.rows, row) == null && db.get(families.entities, row) == null) batch.deleteWhole(listOf(index to key))
    }

    private fun old(entry: ByteArray) = entry.size == ACTOR_KEY_SIZE && timeAt(entry, ACTOR_NO_SIZE) < cutoff

    // Always above zero: every row left has its entries, so an entry no row accounts for can only add to the sum, and
    // two of them never cancel out as signed hashes could.
    private fun hashOf(entry: ByteArray): Long = Integer.toUnsignedLong(entry.contentHashCode()) + 1
}
