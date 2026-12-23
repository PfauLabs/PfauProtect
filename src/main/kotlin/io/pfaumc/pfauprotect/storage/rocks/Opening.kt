package io.pfaumc.pfauprotect.storage.rocks

import org.rocksdb.BlockBasedTableConfig
import org.rocksdb.Cache
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ColumnFamilyOptions
import org.rocksdb.CompressionOptions
import org.rocksdb.CompressionType
import org.rocksdb.DBOptions
import org.rocksdb.Filter
import org.rocksdb.IndexType
import org.rocksdb.Options
import org.rocksdb.RocksDB
import org.rocksdb.WriteBufferManager
import java.nio.file.Files
import java.nio.file.Path

// One cache for every column family of the ledger and of every world's base, with their memtables and
// their index and filter blocks counted inside it: the whole native footprint of the plugin has this one
// bound. An unconfigured family quietly gets a 32 MiB cache of its own, and a base memtables of 64 MiB
// a family, which across the ledger and every world adds up to hundreds of MiB nobody sized.
internal const val BLOCK_CACHE_BYTES = 256L * 1024 * 1024

// Set only by tools/Bench.kt, which writes a server's years of history in hours. Sized for a server's
// trickle, the bases flush small files and compact them on two threads, and at that rate writes spent
// half their time stalled behind compaction: here memtables are bigger and compaction has every core.
private val BULK = java.lang.Boolean.getBoolean("pfauprotect.bulk")

// Of that, what memtables of all the bases together may hold before the fullest is flushed. A memtable
// prefix bloom is allocated whole when its memtable is created, a tenth of the write buffer, and counts
// against this budget even while the memtable is empty. With the ledger and a few worlds open those
// blooms alone filled it, so every write flushed a file of a few rows, and the files never merged.
internal val MEMTABLE_BYTES = if (BULK) 2048L * 1024 * 1024 else 64L * 1024 * 1024
internal const val BLOOM_BITS_PER_KEY = 10.0

// The ledger takes every write; the rest hold a handful of small rows each and have no use for the
// 64 MiB the default memtable would reserve for them.
internal const val COLD_WRITE_BUFFER_BYTES = 4L * 1024 * 1024

internal fun openingOptions(writeBuffers: WriteBufferManager): DBOptions = DBOptions()
    .setCreateIfMissing(true)
    .setCreateMissingColumnFamilies(true)
    .setWriteBufferManager(writeBuffers)
    // The default keeps every table file open for the life of the database, so descriptors grow with
    // the file count until the whole server cannot open a socket or a region file.
    .setMaxOpenFiles(MAX_OPEN_FILES)
    .setKeepLogFileNum(KEEP_LOG_FILES)
    .also { if (BULK) it.setMaxBackgroundJobs(Runtime.getRuntime().availableProcessors()) }

// Every open starts a new info log and keeps the last; RocksDB's default keeps a thousand, and a server restarted
// often had two thirds of a small base's folder in them.
internal const val KEEP_LOG_FILES = 10L

// The handles before the database that issued them; the options are the caller's to free after both.
internal fun RocksDB.closeWithHandles(handles: List<ColumnFamilyHandle>) {
    handles.forEach { it.close() }
    close()
}

// Cheap compression while a level is still being rewritten, and the slow thorough one once it has
// settled at the bottom and will be read far more often than it is written.
internal fun compressed() = ColumnFamilyOptions()
    .setCompressionType(CompressionType.LZ4_COMPRESSION)
    .setBottommostCompressionType(CompressionType.ZSTD_COMPRESSION)
    .setBottommostCompressionOptions(BOTTOM_COMPRESSION)
    .also { if (BULK) it.setWriteBufferSize(BULK_WRITE_BUFFER_BYTES) }

// ZSTD's level 6 rather than its default 3: a base of 100 million events came out 4.9% smaller for a fifth more
// compaction time, with lookups no slower; level 9 saved 0.7% more for two thirds more time and slower lookups.
// The options copy it, so one native object serves every family for the life of the process. Lazy: made at class
// load, it would come before anything loaded RocksDB's native library.
private const val BOTTOM_ZSTD_LEVEL = 6
private val BOTTOM_COMPRESSION by lazy { CompressionOptions().setEnabled(true).setLevel(BOTTOM_ZSTD_LEVEL) }

private const val BULK_WRITE_BUFFER_BYTES = 256L * 1024 * 1024
private const val MAX_OPEN_FILES = 1024

// Index and filter blocks live in the cache too: outside it a table reader keeps them for as long as
// its file is open, and they grow with the data with nothing to bound them. They go into the cache's
// high-priority pool, ahead of data blocks, since evicting an index costs a read on every lookup.
// A file's index and filter, whole, grow with its rows to megabytes, and a base of billions of rows has
// more of them than the cache holds: a point read loaded a whole file's worth to answer one key. Cut into
// partitions, a read loads the few kilobytes it needs, and the small top level of each stays pinned.
internal fun tableIn(cache: Cache, filter: Filter? = null): BlockBasedTableConfig = BlockBasedTableConfig()
    .setBlockCache(cache)
    .setCacheIndexAndFilterBlocks(true)
    .setCacheIndexAndFilterBlocksWithHighPriority(true)
    .setIndexType(IndexType.kTwoLevelIndexSearch)
    .setPartitionFilters(filter != null)
    .setMetadataBlockSize(METADATA_BLOCK_BYTES)
    .setPinTopLevelIndexAndFilter(true)
    .also { table -> filter?.let { table.setFilterPolicy(it) } }

private const val METADATA_BLOCK_BYTES = 4096L
internal const val CACHE_SHARD_BITS = 2

// Refusing a database that is already open, or failing to open it, has to hand the natives back with
// the refusal. Nothing outside reaches a constructor that threw, so the file lock and the native memory
// would be held until the process ends, and the next attempt to open — a retry, a reload — could never
// succeed.
// Anything thrown, errors included: whatever stopped the opening, the natives have to go back.
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> cleaningUpOnFailure(cleanup: () -> Unit, body: () -> T): T = try {
    body()
} catch (failure: Throwable) {
    runCatching { cleanup() }.onFailure(failure::addSuppressed)
    throw failure
}

// Read-only and with exactly the families already on disk, so a database this build refuses is handed
// back untouched. Null means there is nothing to refuse: no database, or one from before the schema was
// stamped.
internal fun storedStamp(path: String, metaCf: ByteArray, key: ByteArray): ByteArray? = Options().use { probe ->
    // Every database has a CURRENT file naming its manifest, so a directory without one holds none. The
    // listing cannot answer that: the Java binding drops its error and hands back an empty list, for a
    // database it failed to read as much as for none at all.
    if (!Files.exists(Path.of(path, "CURRENT"))) return null
    val existing = RocksDB.listColumnFamilies(probe, path)
    check(existing.isNotEmpty()) { "the database at $path exists but its column families could not be read" }
    val metaIndex = existing.indexOfFirst { it.contentEquals(metaCf) }
    if (metaIndex < 0) return null
    readStamp(path, existing, metaIndex, key)
}

private fun readStamp(path: String, families: List<ByteArray>, metaIndex: Int, key: ByteArray): ByteArray? {
    val handles = ArrayList<ColumnFamilyHandle>()
    return ColumnFamilyOptions().use { cfOptions ->
        DBOptions().setMaxOpenFiles(MAX_OPEN_FILES).use { options ->
            val probed = RocksDB.openReadOnly(options, path, families.map { ColumnFamilyDescriptor(it, cfOptions) }, handles)
            try {
                probed.get(handles[metaIndex], key)
            } finally {
                probed.closeWithHandles(handles)
            }
        }
    }
}
