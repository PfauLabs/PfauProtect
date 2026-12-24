package io.pfaumc.pfauprotect.storage.rocks

import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.RocksDBException
import org.rocksdb.Status
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions

// A base that cannot write, a full disk above all, rather than a row that cannot be: the whole batch is
// worth another try. Anything else, corruption included, would fail the same way every time.
internal fun Throwable.isIoError() = this is RocksDBException && status?.code == Status.Code.IOError

// One row's writes within a batch: a row that throws is taken back out and handed to [onDrop], so it cannot take the
// rest with it. A base that cannot write throws on through.
// Any exception: whatever a row's encoding throws, the row is all that is lost to it.
@Suppress("TooGenericExceptionCaught")
internal inline fun WriteBatch.attempt(onDrop: (Exception) -> Unit, write: () -> Unit) {
    setSavePoint()
    try {
        write()
    } catch (failure: Exception) {
        if (failure.isIoError()) throw failure
        rollbackToSavePoint()
        onDrop(failure)
    }
}

internal const val ESTIMATED_KEYS = "rocksdb.estimate-num-keys"

/** Bytes compaction still has to rewrite across the families, with each compaction running counted as one. */
internal fun RocksDB.compactionDebt(handles: List<ColumnFamilyHandle>): Long =
    handles.sumOf { getLongProperty(it, "rocksdb.estimate-pending-compaction-bytes") } + getLongProperty("rocksdb.num-running-compactions")

// How many rows a walk over a whole family writes per batch: a purge, a base being indexed.
private const val WALK_BATCH_ROWS = 10_000

// A batch written and started afresh every so many rows, so a walk over a whole family never holds
// all of its writes in memory at once. `flush` writes what is left.
internal class ChunkedBatch(private val db: RocksDB, private val options: WriteOptions) : AutoCloseable {
    private var batch = WriteBatch()

    fun put(cf: ColumnFamilyHandle, key: ByteArray, value: ByteArray) {
        batch.put(cf, key, value)
        if (batch.count() >= WALK_BATCH_ROWS) flush()
    }

    // All of them in one write: a row and its index entries cut apart by a full batch would, after a crash between the
    // two, leave a row no index finds or an entry with no row.
    fun deleteWhole(keys: List<Pair<ColumnFamilyHandle, ByteArray>>) {
        for ((cf, key) in keys) batch.delete(cf, key)
        if (batch.count() >= WALK_BATCH_ROWS) flush()
    }

    fun flush() {
        if (batch.count() == 0) return
        db.write(options, batch)
        batch.close()
        batch = WriteBatch()
    }

    override fun close() = batch.close()
}
