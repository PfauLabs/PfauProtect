package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.HolderType
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.rocks.BLOCK_CACHE_BYTES
import io.pfaumc.pfauprotect.storage.rocks.BLOOM_BITS_PER_KEY
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.CACHE_SHARD_BITS
import io.pfaumc.pfauprotect.storage.rocks.COLD_WRITE_BUFFER_BYTES
import io.pfaumc.pfauprotect.storage.rocks.ChunkedBatch
import io.pfaumc.pfauprotect.storage.rocks.ESTIMATED_KEYS
import io.pfaumc.pfauprotect.storage.rocks.MEMTABLE_BYTES
import io.pfaumc.pfauprotect.storage.rocks.attempt
import io.pfaumc.pfauprotect.storage.rocks.cleaningUpOnFailure
import io.pfaumc.pfauprotect.storage.rocks.closeWithHandles
import io.pfaumc.pfauprotect.storage.rocks.compactionDebt
import io.pfaumc.pfauprotect.storage.rocks.compressed
import io.pfaumc.pfauprotect.storage.rocks.forEachRow
import io.pfaumc.pfauprotect.storage.rocks.forEachUnder
import io.pfaumc.pfauprotect.storage.rocks.openingOptions
import io.pfaumc.pfauprotect.storage.rocks.seekKey
import io.pfaumc.pfauprotect.storage.rocks.startsWith
import io.pfaumc.pfauprotect.storage.rocks.storedStamp
import io.pfaumc.pfauprotect.storage.rocks.tableIn
import io.pfaumc.pfauprotect.storage.versions.GameFixes
import io.pfaumc.pfauprotect.storage.versions.GameVersions
import io.pfaumc.pfauprotect.storage.versions.UNMARKED_VERSION
import io.pfaumc.pfauprotect.storage.versions.WrittenOn
import org.rocksdb.BloomFilter
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.LRUCache
import org.rocksdb.RocksDB
import org.rocksdb.RocksIterator
import org.rocksdb.WriteBatch
import org.rocksdb.WriteBufferManager
import org.rocksdb.WriteOptions
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

// `complete` tells a walk that reached the end from one cut off by its budget, which the list size can't;
// `unreadable` lets a rollback refuse to act over rows it couldn't decode.
// `walkedOut`: out of its steps, where a deeper read stops too.
data class EntryPage(
    val entries: List<LedgerEntry>,
    val complete: Boolean,
    val unreadable: Int = 0,
    val walkedOut: Boolean = false,
)

// The page a walk fills: of the rows offered it takes those [keep] keeps, and it counts the ones walked for them.
private class PageFill(val limit: Int, private val keep: (LedgerEntry) -> Boolean, private val steps: Steps) {
    private val found = ArrayList<LedgerEntry>()
    private var undecoded = 0

    // One row past the limit is what separates a walk that ended from one that was cut off, and it costs a single
    // decode. Guessing from the size instead is wrong both ways: a range that ends exactly on the limit reads as cut
    // off, and rows dropped by the time window read as room to spare.
    val overflowed: Boolean get() = found.size > limit

    /** Counts one more row walked; false once there are no [steps] left. */
    fun step(): Boolean = steps.take()

    fun offer(entry: LedgerEntry) {
        if (keep(entry)) found += entry
    }

    fun unreadable() {
        undecoded++
    }

    fun page() = EntryPage(found.take(limit), !overflowed && !steps.ranOut, undecoded, steps.ranOut)
}

// Raised by a change to the key layout, the set of column families or the meaning of stored numbers:
// the record version in the value covers none of them, so without the bump an older database opens and
// every key is parsed as something it never was. Version 4 moved menu numbers to a registry without
// touching the layout; an ordinary entry's header byte is pinned to 0x00, so only this number can refuse
// such a database. WIDENS_FROM differ only by families this build adds on open or by rows it reads in both their
// layouts, and an older build then refuses the result by the stamp. Version 7 added the chunk-time index, version 9 the
// actor index, which stays empty for older rows: none of them has a cause it holds. Version 10 shortened what `tx` and
// the spot entries say of a posting's key ([PostingKeys]), and leaves the rows it finds as they are. The records of
// rollbacks in `meta` and the index entries of what commands made raise nothing: an older build reads past them, and
// what its purge leaves of them leads to no row.
private const val SCHEMA_VERSION = 10L
private val WIDENS_FROM = setOf(4L, 5L, 6L, 7L, 8L, 9L)

// The widened schemas from before the chunk-time index, which is built from their rows on the first open.
private val WITHOUT_CHUNK_INDEX = 4L..6L

// How many of the last givings back are told apart by when they ran.
private const val GIVINGS = 4096

// How many times a giving back is followed to the giving back of itself: a rollback, its undo, the
// undo of that. Past this a posting is taken as given back, which is the side that cannot mint items.
internal const val MAX_UNDO_DEPTH = 16

private const val MAX_REGION_SIDE_CHUNKS = 32

// The widest radius a lookup takes: the walk of its box opens an iterator for every chunk the box touches. Wherever
// the centre falls, 2r blocks starting on a chunk's last block reach into ceil(2r / 16) chunks after it.
internal const val MAX_REGION_RADIUS = (MAX_REGION_SIDE_CHUNKS - 1) * 8

private const val LEDGER_CLOSED = "the ledger is closed"
internal const val MAX_BATCH = 256
internal const val WRITER_POLL_MILLIS = 50L
internal const val WAL_FLUSH_INTERVAL_NANOS = 1_000_000_000L
internal const val DRAIN_TIMEOUT_NANOS = 10_000_000_000L
internal const val WRITER_RETRY_MIN_MILLIS = 1_000L
internal const val WRITER_RETRY_MAX_MILLIS = 30_000L
internal const val WRITER_REPORT_MILLIS = 5 * 60_000L

// How far a writer that cannot write may fall behind before it drops what comes. At a few hundred
// bytes a transfer or a change, the ledger and a busy world together stay within a few hundred MB.
// ponytail: counted in items, not bytes; size them by bytes if a backlog of big items ever shows up.
internal const val LEDGER_BACKLOG_LIMIT = 200_000L
internal const val BLOCK_BACKLOG_LIMIT = 500_000L
private const val UNASSIGNED = -1

private val ENTRIES_CF = "entries".toByteArray()
private val ITEM_FORMS_CF = "item_forms".toByteArray()
private val REGISTRY_CF = "registry".toByteArray()
private val META_CF = "meta".toByteArray()
private val NESTED_OWNERS_CF = "nested_owners".toByteArray()
private val TX_CF = "tx".toByteArray()
private val PLACED_FORMS_CF = "placed_forms".toByteArray()
private val BLOCK_PAYLOADS_CF = "block_payloads".toByteArray()
private val COMPENSATED_CF = "compensated".toByteArray()
private val CONFISCATIONS_CF = "confiscations".toByteArray()
private val BY_CHUNK_CF = "by_chunk".toByteArray()
private val BY_ACTOR_CF = "by_actor".toByteArray()

// Where each family stands in the list the ledger is opened with; 0 is the default one.
private const val ENTRIES_FAMILY = 1
private const val ITEM_FORMS_FAMILY = 2
private const val REGISTRY_FAMILY = 3
private const val META_FAMILY = 4
private const val NESTED_OWNERS_FAMILY = 5
private const val TX_FAMILY = 6
private const val PLACED_FORMS_FAMILY = 7
private const val BLOCK_PAYLOADS_FAMILY = 8
private const val COMPENSATED_FAMILY = 9
private const val CONFISCATIONS_FAMILY = 10
private const val BY_CHUNK_FAMILY = 11
private const val BY_ACTOR_FAMILY = 12

// Rows that name their player only as the actor, with none of the player's own slots at either end, so the player's
// holders never lead to them: a throw straight out of somebody's container, and CoreProtect's deposits and
// withdrawals, which face the void. Indexed beside them is what a command did to a pile ([LedgerEntry.commanded]).
private val ACTOR_INDEXED = setOf(Cause.CONTAINER_THROW, Cause.CP_CONTAINER_ADD, Cause.CP_CONTAINER_REMOVE)

private val IMPORTED_MOVES = setOf(Cause.CP_CONTAINER_ADD, Cause.CP_CONTAINER_REMOVE)

// An actor-time entry: the player's number, the time, then the posting's `entries` key.
private const val ACTOR_HEAD_SIZE = 12

private fun actorIndexKey(player: Int, ts: Long, key: ByteArray): ByteArray =
    ByteWriter(ACTOR_HEAD_SIZE + key.size).intBE(player).longBE(ts).bytes(key).toByteArray()

// What a positional holder's key holds before its position: its type, then its world.
private const val POSITIONAL_HEAD_SIZE = 3
private val POSITIONAL_TYPES = HolderType.POSITIONAL.map { it.toByte() }.toSet()

private val META_SCHEMA = "schema".toByteArray()
private val META_TX_ID = "tx_id".toByteArray()
private val META_ITEM_FORM_ID = "item_form_id".toByteArray()
private val META_BLOCK_PAYLOAD_ID = "block_payload_id".toByteArray()
private val META_GAME_VERSIONS = "game_versions".toByteArray()

// The item forms of older games by number and by the data version they were made for, as that one writes them; empty where
// it reads no item. And the version they were last made for.
private val META_RENEWED_ON = "renewed_on".toByteArray()
private val META_RENEWED_FORM = "renewed_form/".toByteArray()

internal val LOGGER: Logger = Logger.getLogger("PfauProtect")

internal fun longBytes(v: Long): ByteArray = ByteWriter(Long.SIZE_BYTES).longBE(v).toByteArray()

internal fun RocksDB.readCounter(cf: ColumnFamilyHandle, key: ByteArray): Long = get(cf, key)?.let { ByteReader(it).longBE() } ?: 0L

// Read-only and with exactly the families already on disk, so a database this build refuses is handed
// back untouched. Null means there is nothing to refuse: no database, or one from before the schema was
// stamped.
internal fun storedSchema(path: String, metaCf: ByteArray, key: ByteArray): Long? =
    storedStamp(path, metaCf, key)?.let { ByteReader(it).longBE() }

// What the writer of either base has been handed, what it has written, and what keeps it from writing
// if something does. Counted in `unit`s, which `weight` tells per item: the ledger writer and its
// transfers, a block writer and its changes. A writer `capacity` units behind drops what comes rather
// than holding it: a disk that stays full must not take the heap with it.
// A writer thread must not die of anything, so `run` keeps the batch over whatever it throws.
@Suppress("TooGenericExceptionCaught")
internal class WriterProgress<T>(
    private val writer: String,
    private val unit: String,
    private val queue: BlockingQueue<T>,
    private val capacity: Long,
    private val weight: (T) -> Int,
) {
    val submitted = AtomicLong()
    val written = AtomicLong()
    val dropped = AtomicLong()

    // The latest failure for as long as the writer cannot write, null once it writes again.
    @Volatile
    var failure: Throwable? = null
        private set

    @Volatile
    private var failingSince = 0L
    private var droppedBefore = 0L
    private var lastReport = 0L

    @Volatile
    private var lastDropReport = 0L

    val backlog: Long get() = submitted.get() - written.get()

    // Into the writer's own queue or, for the ledger's notes, a second one it also takes. False when the
    // writer is too far behind, unless `bounded` is off: for what must not be lost even then. One item
    // larger than the whole capacity still goes to an idle writer. The room is taken by a compare-and-set,
    // so region threads offering at once cannot all pass the check and overshoot it together.
    fun <Q> offer(into: BlockingQueue<Q>, item: Q, units: Int, bounded: Boolean = true): Boolean {
        while (true) {
            val before = submitted.get()
            val behind = before - written.get()
            if (bounded && behind > 0 && behind + units > capacity) {
                val total = dropped.addAndGet(units.toLong())
                Metrics.dropped.labelValues(writer).inc(units.toDouble())
                val now = System.currentTimeMillis()
                if (now - lastDropReport >= WRITER_REPORT_MILLIS) {
                    lastDropReport = now
                    LOGGER.log(
                        Level.WARNING,
                        "$writer writer is $behind $unit behind, the most it holds, and drops what comes: $total dropped so far",
                    )
                }
                return false
            }
            if (submitted.compareAndSet(before, before + units)) break
        }
        into.add(item)
        return true
    }

    fun drain(deadline: Long = System.nanoTime() + DRAIN_TIMEOUT_NANOS) {
        val target = submitted.get()
        waitUntil(deadline) { target - written.get() }
    }

    /** Until [behind] comes to nothing: at once on a failing writer, and at [deadline] if it is still behind then. */
    fun waitUntil(deadline: Long, behind: () -> Long) {
        while (behind() > 0) {
            failIfFailing()
            check(System.nanoTime() < deadline) {
                val millis = TimeUnit.NANOSECONDS.toMillis(DRAIN_TIMEOUT_NANOS)
                "$writer writer did not catch up in $millis ms, ${behind()} $unit are unwritten"
            }
            Thread.sleep(1)
        }
        failIfFailing()
    }

    // At once rather than after the timeout: a writer that cannot write will not catch up in it either.
    private fun failIfFailing() {
        failure?.let {
            throw IllegalStateException(
                "$writer writer cannot write since ${Instant.ofEpochMilli(failingSince)}, $backlog $unit are unwritten",
                it,
            )
        }
    }

    // The loop both writers run: a batch at a time until `stopping` and `idle` together say an empty
    // queue is the end, with the log fsynced once a second. `beforeEach` runs after every wait, whether
    // anything came or not. A batch that fails is kept and tried again, sooner at first and then every
    // half minute, until the base takes it. A full disk stops a base, and RocksDB resumes it by itself
    // once there is room (to it ENOSPC is an error worth retrying); the writer then goes on where it was,
    // nothing lost but what did not fit in the meantime. Only at shutdown does it give up.
    fun run(db: RocksDB, stopping: () -> Boolean, idle: () -> Boolean = { true }, beforeEach: () -> Unit = {}, write: (List<T>) -> Unit) {
        var lastFlush = System.nanoTime()
        var held: List<T>? = null
        var pause = WRITER_RETRY_MIN_MILLIS
        while (true) {
            val batch = held ?: queue.poll(WRITER_POLL_MILLIS, TimeUnit.MILLISECONDS)?.let { first ->
                ArrayList<T>(MAX_BATCH).also {
                    it += first
                    queue.drainTo(it, MAX_BATCH - 1)
                }
            }
            try {
                // Held until written, so a failure in `beforeEach` keeps it as well, and one in the log
                // flush after it cannot have it written twice.
                held = batch
                beforeEach()
                if (batch != null) {
                    Metrics.writes.labelValues(writer).startTimer().use { write(batch) }
                    val units = batch.sumOf(weight).toLong()
                    written.addAndGet(units)
                    Metrics.written.labelValues(writer).inc(units.toDouble())
                }
                held = null
                if (System.nanoTime() - lastFlush >= WAL_FLUSH_INTERVAL_NANOS) {
                    db.flushWal(true)
                    lastFlush = System.nanoTime()
                }
            } catch (failure: Throwable) {
                failed(failure)
                if (stopping()) {
                    LOGGER.log(Level.SEVERE, "$writer writer stopped at shutdown without writing, $backlog $unit are lost")
                    return
                }
                val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pause)
                while (!stopping() && System.nanoTime() < until) Thread.sleep(WRITER_POLL_MILLIS)
                pause = minOf(pause * 2, WRITER_RETRY_MAX_MILLIS)
                continue
            }
            pause = WRITER_RETRY_MIN_MILLIS
            if (failure != null) recovered()
            if (batch == null && stopping() && idle()) return
        }
    }

    // "cannot write" in both lines on purpose: it is what the alert looks for.
    private fun failed(cause: Throwable) {
        val now = System.currentTimeMillis()
        if (failure == null) {
            failingSince = now
            droppedBefore = dropped.get()
            lastReport = now
            failure = cause
            LOGGER.log(Level.SEVERE, "$writer writer cannot write; it keeps $backlog $unit and tries again until it can", cause)
            return
        }
        failure = cause
        if (now - lastReport < WRITER_REPORT_MILLIS) return
        lastReport = now
        LOGGER.log(
            Level.WARNING,
            "$writer writer cannot write for ${TimeUnit.MILLISECONDS.toMinutes(now - failingSince)} min now, " +
                "$backlog $unit wait, ${dropped.get() - droppedBefore} dropped: ${cause.message}",
        )
    }

    private fun recovered() {
        val minutes = TimeUnit.MILLISECONDS.toMinutes(System.currentTimeMillis() - failingSince)
        failure = null
        LOGGER.log(
            Level.INFO,
            "$writer writer writes again after $minutes min, ${dropped.get() - droppedBefore} $unit were dropped meanwhile",
        )
    }
}

class RocksItemLog(dir: Path) : AutoCloseable, RegistryStore, PlacedForms {
    // Before any native object: a cache, unlike the option classes, does not load the library itself.
    init {
        RocksDB.loadLibrary()
    }

    // Lent to every world's base for as long as it is open. The pool is the native default's half for
    // index and filter blocks, which RocksJava's one-argument constructor leaves at nothing. Four shards
    // rather than the native default's 64: a file written before its index and filter were partitioned
    // has them as one block of megabytes, which a 4 MB shard cannot keep, and every read loaded it again.
    internal val blockCache = LRUCache(BLOCK_CACHE_BYTES, CACHE_SHARD_BITS, false, 0.5)
    internal val writeBuffers = WriteBufferManager(MEMTABLE_BYTES, blockCache)

    // Every base built on the cache and the memtable budget holds them until its own options are freed,
    // and one that failed to close still holds them; freeing them earlier is a use after free in native
    // code. So they go when the ledger and the last borrower are both done, whichever is later.
    private val lendingLock = Any()
    private var borrowers = 0
    private var lending = true

    internal fun borrowShared() = synchronized(lendingLock) {
        check(lending) { "the ledger is closed" }
        borrowers++
    }

    internal fun returnShared() = synchronized(lendingLock) {
        borrowers--
        if (!lending && borrowers == 0) freeShared()
    }

    private fun stopLending() = synchronized(lendingLock) {
        lending = false
        if (borrowers == 0) {
            freeShared()
        } else {
            LOGGER.log(Level.WARNING, "the block cache stays allocated for $borrowers world bases still open")
        }
    }

    private fun freeShared() {
        writeBuffers.close()
        blockCache.close()
    }
    private val dbOptions = openingOptions(writeBuffers)
    private val bloom = BloomFilter(BLOOM_BITS_PER_KEY)

    // Every family we ever ask for a single row by key wants the filter; the ones we only ever walk
    // would pay for it on every write and save nothing.
    private val filteredTable = tableIn(blockCache, bloom)
    private val plainTable = tableIn(blockCache)

    private val entriesOptions = compressed()
        .setTableFormatConfig(filteredTable)
        // A chunk is the first CHUNK_PREFIX_SIZE bytes of every key that addresses a position, so
        // this is what lets a lookup of one chunk skip the files that hold none of it. No memtable
        // prefix bloom: see MEMTABLE_BYTES.
        .useFixedLengthPrefixExtractor(EntryCodec.CHUNK_PREFIX_SIZE)
    private val pointReadOptions = compressed()
        .setTableFormatConfig(filteredTable)
        .setWriteBufferSize(COLD_WRITE_BUFFER_BYTES)
    private val unfilteredOptions = compressed()
        .setTableFormatConfig(plainTable)
        .setWriteBufferSize(COLD_WRITE_BUFFER_BYTES)

    private val writeOptions = WriteOptions()

    // A registry number or a payload may be named by another database, and that database flushes its
    // own log on a timer of its own. Write order alone does not survive a crash: the row citing the
    // number can reach the disk while the interning that produced it is still in this log, and on
    // restart the counter has rewound and hands the same number to a different value, so the surviving
    // row decodes to something it never named. Fsyncing here is what orders the two. A registry number is a
    // first-encounter cost, with the startup fill and an import's batch a single write each; payloads are new
    // with nearly every mob, so they are flushed once per batch of block rows (see PayloadTable).
    private val syncWriteOptions = WriteOptions().setSync(true)

    private val cfHandles = ArrayList<ColumnFamilyHandle>()
    private val db: RocksDB
    private val entriesCf: ColumnFamilyHandle
    private val itemFormsCf: ColumnFamilyHandle
    private val registryCf: ColumnFamilyHandle
    private val metaCf: ColumnFamilyHandle
    private val nestedOwnersCf: ColumnFamilyHandle
    private val txCf: ColumnFamilyHandle
    private val placedFormsCf: ColumnFamilyHandle
    private val blockPayloadsCf: ColumnFamilyHandle

    // Which postings a rollback has given back, and by which transaction: the original's tx_id and
    // ordinal as the key, the compensating tx_id as the value.
    private val compensatedCf: ColumnFamilyHandle

    // What a rollback is to take from a player who was offline or, below zero, to give them, kept until they join: see [Debts].
    private val confiscationsCf: ColumnFamilyHandle

    // Every posting of a container or a block position again, by world, chunk and time: see [ChunkTime].
    private val byChunkCf: ColumnFamilyHandle
    private val byActorCf: ColumnFamilyHandle

    private val queue = LinkedBlockingQueue<List<Transfer>>()

    private val progress = WriterProgress("ledger", "transfers", queue, LEDGER_BACKLOG_LIMIT) { it.size }

    // Transactions alone, apart from `progress`, which counts notes too: see `drain`. Taken and counted under
    // `intake`, so the count runs in queue order and a written count that reaches it covers every one before.
    private val intake = java.util.concurrent.locks.ReentrantLock()
    private val transactionsTaken = AtomicLong()
    private val transactionsWritten = AtomicLong()

    val backlog: Long get() = progress.backlog
    val failing: Boolean get() = progress.failure != null

    /** How many postings the ledger holds, as RocksDB estimates it without reading them. */
    fun estimatedRows(): Map<String, Long> = gate.reading({ emptyMap() }) {
        mapOf("entries" to db.getLongProperty(entriesCf, ESTIMATED_KEYS))
    }

    fun compactionDebt(): Long = gate.reading({ 0 }) { db.compactionDebt(cfHandles) }

    @Volatile
    private var running = true

    private val gate = BaseGate()

    private var pendingBatch: WriteBatch? = null

    // Held by the writer around each batch and by a purge around its single write: both take transaction
    // ids, and the counter is not shared otherwise.
    private val writing = java.util.concurrent.locks.ReentrantLock()

    private var nextTxId: Long = 0

    // When which transaction gave something back, for a page of a lookup to hold still while a rollback runs. Since the start
    // and of late only: no page is turned longer than that.
    private val givings = ConcurrentSkipListMap<Long, Long>()
    private val registryCounters = ConcurrentHashMap<RegistryNamespace, Long>()

    // The schema the base carried when it was opened, null for a new one.
    private var storedAtOpen: Long? = null

    init {
        // The options above are native objects: a directory that cannot be made must not strand them.
        cleaningUpOnFailure({ closeOptions() }) { Files.createDirectories(dir) }
        val path = dir.toAbsolutePath().toString()
        // Opening writes every missing column family into the manifest before anything can look at
        // the schema, and a build that does not know those families can no longer open the database
        // at all. A database refused for its schema has to be left exactly as it was found, or one
        // failed start of a newer build makes going back impossible.
        val stored = cleaningUpOnFailure({ closeOptions() }) {
            storedSchema(path, META_CF, META_SCHEMA)?.also {
                require(it == SCHEMA_VERSION || it in WIDENS_FROM) {
                    "database schema $it cannot be read by this build (schema $SCHEMA_VERSION); " +
                        "the ledger and blocks directories have to be removed together, because a " +
                        "block journal cites state, payload and player numbers minted in the ledger"
                }
            }
        }
        val descriptors = listOf(
            RocksDB.DEFAULT_COLUMN_FAMILY to unfilteredOptions,
            ENTRIES_CF to entriesOptions,
            ITEM_FORMS_CF to pointReadOptions,
            REGISTRY_CF to unfilteredOptions,
            META_CF to unfilteredOptions,
            NESTED_OWNERS_CF to pointReadOptions,
            TX_CF to pointReadOptions,
            PLACED_FORMS_CF to pointReadOptions,
            BLOCK_PAYLOADS_CF to pointReadOptions,
            COMPENSATED_CF to pointReadOptions,
            CONFISCATIONS_CF to unfilteredOptions,
            BY_CHUNK_CF to unfilteredOptions,
            BY_ACTOR_CF to unfilteredOptions,
        ).map { (name, options) -> ColumnFamilyDescriptor(name, options) }
        db = cleaningUpOnFailure({ closeOptions() }) { RocksDB.open(dbOptions, path, descriptors, cfHandles) }
        entriesCf = cfHandles[ENTRIES_FAMILY]
        itemFormsCf = cfHandles[ITEM_FORMS_FAMILY]
        registryCf = cfHandles[REGISTRY_FAMILY]
        metaCf = cfHandles[META_FAMILY]
        nestedOwnersCf = cfHandles[NESTED_OWNERS_FAMILY]
        txCf = cfHandles[TX_FAMILY]
        placedFormsCf = cfHandles[PLACED_FORMS_FAMILY]
        blockPayloadsCf = cfHandles[BLOCK_PAYLOADS_FAMILY]
        compensatedCf = cfHandles[COMPENSATED_FAMILY]
        confiscationsCf = cfHandles[CONFISCATIONS_FAMILY]
        byChunkCf = cfHandles[BY_CHUNK_FAMILY]
        byActorCf = cfHandles[BY_ACTOR_FAMILY]

        storedAtOpen = stored
        failClosed {
            nextTxId = db.readCounter(metaCf, META_TX_ID)
            for (ns in RegistryNamespace.entries) registryCounters[ns] = db.readCounter(metaCf, registryCounterKey(ns))
        }
    }

    private val overlay = NoteOverlay(db, listOf(placedFormsCf, nestedOwnersCf), gate, writeOptions, progress) { rows, also ->
        writing.withLock { writeAll(listOf(rows), also) }
    }
    private val notes = PlacedNotes(overlay, db, nestedOwnersCf)

    private val writerThread = Thread(::runWriter, "pfauprotect-ledger-writer").apply { isDaemon = true }

    val registries = Registries(this)
    val forms = InternTable(itemFormsCf, META_ITEM_FORM_ID)

    // Block rows in the world bases cite these ids, so interning is synced (see syncWriteOptions).
    internal val payloads = PayloadTable(db, blockPayloadsCf, metaCf, META_BLOCK_PAYLOAD_ID, ::writeSynced)

    // Unregistered ids map to -1, which encodes to a number neither registry hands out, so a scan for
    // them finds nothing.
    private val knownIds = IdResolver { ns, uuid -> registries.lookupUuid(ns, uuid) ?: UNASSIGNED }
    private val checks = LedgerChecks(db, entriesCf, metaCf, gate, registries) { transactionEntries(it) }
    private val undo = UndoBook(db, metaCf, gate, registries)
    private val settlements = Settlements(db, metaCf, gate, registries)
    private val debts = Debts(db, confiscationsCf, gate, registries, undo) { fill ->
        writeSynced { batch ->
            fill(batch)
            beforeWrite()
        }
    }

    init {
        failClosed {
            registries.load()
            forms.load()
            payloads.load()
            notes.loadBoxOwners()
            // After the registries: a spot entry names its world by number. The stamp follows the index, so a
            // crash between them starts the rebuild again.
            if (storedAtOpen != null && storedAtOpen in WITHOUT_CHUNK_INDEX) indexChunks()
            if (storedAtOpen != SCHEMA_VERSION) db.put(metaCf, META_SCHEMA, longBytes(SCHEMA_VERSION))
            writerThread.start()
        }
    }

    // Null until [playedOn]: read as it is.
    @Volatile
    private var payloadFix: ((Long, ByteArray) -> ByteArray)? = null

    @Volatile
    private var unnamedForm: ((ByteArray) -> ByteArray)? = null

    /**
     * Says this run is on a game of data version [version], before anything is captured. What older versions left here is
     * read from then on as this one writes it, and an item keeps its number across the update: known by its bytes, it
     * would otherwise be another item after one. The disk keeps what was written; only where each version began is marked.
     */
    fun playedOn(version: Int, codec: ItemFormCodec) {
        val marks = gate.reading({ null }) { db.get(metaCf, META_GAME_VERSIONS) }?.let(GameVersions::decode)
            ?: listOf(WrittenOn(if (storedAtOpen == null) version else UNMARKED_VERSION))
        val begins = WrittenOn(
            version,
            db.readCounter(metaCf, META_ITEM_FORM_ID),
            db.readCounter(metaCf, META_BLOCK_PAYLOAD_ID),
            db.readCounter(metaCf, registryCounterKey(RegistryNamespace.BLOCK_STATE)),
            db.readCounter(metaCf, registryCounterKey(RegistryNamespace.ENTITY_TYPE)),
        )
        val versions = GameVersions(if (marks.last().version == version) marks else marks + begins)
        writeSynced { it.put(metaCf, META_GAME_VERSIONS, versions.encode()) }
        if (versions.marks.size == 1) return

        val fixes = GameFixes(version)
        registries.rename(RegistryNamespace.BLOCK_STATE) { id, state ->
            versions.older(id.toLong(), WrittenOn::states)?.let { fixes.blockState(state, it) }
        }
        registries.rename(RegistryNamespace.ENTITY_TYPE) { id, type ->
            versions.older(id.toLong(), WrittenOn::entities)?.let { fixes.entityType(type, it) }
        }
        val old = OldForms(registries, codec, fixes)
        renewForms(version, old) { id -> versions.older(id, WrittenOn::forms) }
        // A block placed in creative is noted with no row of its item: a form no row names is today's if this game writes it
        // so, and otherwise of the newest older game it can be read from.
        val before = versions.marks.map { it.version }.filter { it < version }.distinct().sortedDescending()
        unnamedForm = { form ->
            val asked = if (old.isCurrent(form)) emptyList() else before
            asked.firstNotNullOfOrNull { from -> old.renewed(form, from).takeIf { it.isNotEmpty() } } ?: form
        }
        payloadFix = { id, bytes -> versions.older(id, WrittenOn::payloads)?.let { fixes.payload(bytes, it) } ?: bytes }
    }

    // The fixers take a third of a millisecond a form, so they run once per update and what they made is kept. What an earlier
    // update made is kept too: a block placed since then is noted with that.
    private fun renewForms(version: Int, old: OldForms, writtenOn: (Long) -> Int?) {
        val made = HashMap<Long, ByteArray>()
        val earlier = ArrayList<Pair<Long, ByteArray>>()
        db.forEachUnder(metaCf, META_RENEWED_FORM, reverse = false) { key, form ->
            val of = ByteReader(key.copyOfRange(META_RENEWED_FORM.size, key.size))
            val id = of.longBE()
            if (of.intBE() == version) made[id] = form else if (form.isNotEmpty()) earlier += id to form
            true
        }
        // One this game could not read is tried again: what it needs, a datapack's enchantment say, may be back.
        val done = db.readCounter(metaCf, META_RENEWED_ON) == version.toLong()
        val asked = if (done) made.filterValues { it.isEmpty() }.keys else forms.all.keys
        val fresh = ConcurrentHashMap<Long, ByteArray>()
        asked.parallelStream().forEach { id ->
            val form = forms.valueOf(id)
            val now = if (form == null) null else writtenOn(id)?.let { old.renewed(form, it) }
            if (now != null && (done || !now.contentEquals(form))) fresh[id] = now
        }
        made += fresh
        writeSynced { batch ->
            for ((id, form) in fresh) {
                val key = ByteWriter().bytes(META_RENEWED_FORM).longBE(id).intBE(version).toByteArray()
                batch.put(metaCf, key, form)
            }
            batch.put(metaCf, META_RENEWED_ON, longBytes(version.toLong()))
        }
        val unread = made.count { it.value.isEmpty() }
        if (!done) LOGGER.info("the game was updated: ${made.size - unread} kinds of items are read in its new format")
        if (unread > 0) LOGGER.log(Level.WARNING, "$unread kinds of items of an older game cannot be read on this one", old.failure)
        registries.mergedForms = forms.renew(made.filterValues { it.isNotEmpty() }, earlier)
    }

    private inline fun <T> failClosed(body: () -> T): T = cleaningUpOnFailure({ closeNatives() }, body)

    fun submit(transfer: Transfer) = submit(listOf(transfer))

    /** Every movement in the list shares one `tx_id`, which is what carries a graph walk across `Void`. */
    // `unbounded` takes the transaction even past the backlog limit: for rows that follow a change already made
    // that nothing would ever write again, as a creative stash swap.
    fun submit(transaction: List<Transfer>, unbounded: Boolean = false) {
        if (transaction.isEmpty()) return
        // A rollback's rows follow a world it has already changed: dropped, a second rollback would give
        // the same items back again.
        val bounded = !unbounded && transaction.none { it.cause == Cause.ROLLBACK }
        intake.withLock {
            // Once the writer is told to stop nobody takes the queue, and `drain` would wait for it in vain. Asked
            // under the lock `close` stops it under, so nothing is queued after the writer last looked.
            if (running && progress.offer(queue, transaction, transaction.size, bounded)) transactionsTaken.incrementAndGet()
        }
    }

    /**
     * Returns once everything submitted before the call is written. The writer's own count takes notes along with
     * transactions, and it writes notes ahead of them: a note filed after the call can fill the count while a
     * transaction filed before is still queued, so the transactions are waited for by their own count as well.
     */
    fun drain() {
        val transactions = transactionsTaken.get()
        val deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS
        progress.drain(deadline)
        progress.waitUntil(deadline) { transactions - transactionsWritten.get() }
    }

    fun holderEntries(holder: Holder, fromTs: Long, toTs: Long, limit: Int = 100): List<LedgerEntry> =
        holderPage(holder, fromTs, toTs, limit = limit).entries

    /** Whether any row was filed under [holder] up to [at]; what was submitted before the call counts. */
    fun everFiled(holder: Holder, at: Long): Boolean {
        drain()
        return holderPage(holder, 0, at, limit = 1).entries.isNotEmpty()
    }

    fun holderPage(
        holder: Holder,
        fromTs: Long,
        toTs: Long,
        reverse: Boolean = false,
        limit: Int = 100,
        // Applied as the rows are read, so `limit` counts only rows the caller wants: filtered afterwards,
        // a busy holder's newest rows fill the limit and an older one asked for is never reached.
        keep: (LedgerEntry) -> Boolean = { true },
        // How many rows a filtered read may step over in all before it stops and says it was cut short: a
        // filter that rarely matches would otherwise walk a holder's whole history under the read lock.
        steps: Int = Int.MAX_VALUE,
        // Those of the whole search, where many holders are read for one.
        shared: Steps = Steps(steps),
    ): EntryPage = gate.reading({ EntryPage(emptyList(), false) }) {
        scan(EntryCodec.holderPrefix(holder, knownIds), fromTs..toTs, reverse, PageFill(limit, keep, shared))
    }

    /**
     * The newest postings of the holders standing in the box that [keep] keeps, see [newestInBox], with the
     * postings in the box that this build could not decode counted apart.
     */
    fun boxPage(world: UUID, box: Box, fromTs: Long, toTs: Long, wanted: Int, steps: Steps, keep: (LedgerEntry) -> Boolean): EntryPage {
        val worldNo = registries.lookupUuid(RegistryNamespace.WORLD, world) ?: return EntryPage(emptyList(), true)
        return gate.reading({ EntryPage(emptyList(), false) }) {
            val scope = ByteWriter(2).shortBE(worldNo).toByteArray()
            var unreadable = 0
            val query = BoxQuery(scope, box, fromTs..toTs, wanted, steps)
            val rows = BoxRows({ index ->
                val tag = ChunkTime.tag(index)
                // A spot entry says whose posting it is; the other tags are the key turned round.
                val key = if (tag == HolderType.SPOT_TAG) {
                    db.get(byChunkCf, index)?.let { PostingKeys.whole(it, ChunkTime.tail(index, scope.size)) }
                } else {
                    ChunkTime.rowKey(index, scope.size, byteArrayOf(tag.toByte()) + scope)
                }
                key?.let { k -> db.get(entriesCf, k)?.let { EntryCodec.decodeOrNull(k, it, registries) ?: null.also { unreadable++ } } }
            }, keep)
            val page = db.newestInBox(byChunkCf, query, rows)
            EntryPage(page.rows, page.complete, unreadable)
        }
    }

    // The chunk-time entry of a posting, or null for a holder with no position.
    private fun chunkKey(key: ByteArray): ByteArray? {
        if (key.size != POSITIONAL_HEAD_SIZE + Zcode.SIZE + ROW_TAIL_SIZE || key[0] !in POSITIONAL_TYPES) return null
        return ChunkTime.key(key.copyOfRange(1, POSITIONAL_HEAD_SIZE), key[0].toInt() and BYTE_MASK, key, POSITIONAL_HEAD_SIZE)
    }

    // The chunk-time entry of a posting with a spot that has no position in its key: a player's, or what a command
    // made or took on the ground or on an entity, whose other end is the void. Its value is the posting's holder, which
    // the entry does not name.
    private fun spotKey(key: ByteArray, entry: LedgerEntry, ids: IdResolver): ByteArray? {
        val spot = entry.spot ?: return null
        val commanded = entry.counterparty == Void && entry.cause != Cause.ROLLBACK
        if (entry.holder !is PlayerHolder && !commanded) return null
        val scope = ByteWriter(EntryCodec.WORLD_NO_SIZE).shortBE(ids.id(RegistryNamespace.WORLD, spot.world)).toByteArray()
        val position = Zcode.encode(spot.x, spot.y, spot.z) + key.copyOfRange(key.size - ROW_TAIL_SIZE, key.size)
        return ChunkTime.key(scope, HolderType.SPOT_TAG, position, 0)
    }

    // The actor-time entry of a row [ACTOR_INDEXED] holds, on the side it left, so each movement has one.
    private fun actorKey(key: ByteArray, entry: LedgerEntry, ids: IdResolver): ByteArray? {
        val actor = entry.actor ?: return null
        // A deposit out of the void has no side it left, so its one posting is the one indexed. So it is with what a command
        // did to a pile.
        val indexed = entry.cause in ACTOR_INDEXED && (entry.qty < 0 || entry.cause == Cause.CP_CONTAINER_ADD) || entry.commanded
        if (!indexed) return null
        return actorIndexKey(ids.id(RegistryNamespace.PLAYER, actor), entry.timestamp, key)
    }

    /**
     * The rows the actor index holds that name [actor] ([ACTOR_INDEXED] and commands on piles), newest first, as many as
     * [keep] keeps up to [limit], stepping over at most [steps] of them before the page says it was cut short.
     */
    fun actorPage(
        actor: UUID,
        window: LongRange,
        limit: Int,
        keep: (LedgerEntry) -> Boolean = { true },
        steps: Int = Int.MAX_VALUE,
    ): EntryPage = gate.reading({ EntryPage(emptyList(), false) }) {
        val number = registries.lookupUuid(RegistryNamespace.PLAYER, actor) ?: return EntryPage(emptyList(), true)
        val prefix = ByteWriter(Int.SIZE_BYTES).intBE(number).toByteArray()
        val page = PageFill(limit, keep, Steps(steps))
        val from = seekKey(prefix, window.last, reverse = true)
        db.forEachUnder(byActorCf, prefix, reverse = true, from = from) { index, _ ->
            if (timeAt(index, prefix.size) < window.first || page.overflowed) return@forEachUnder false
            if (!page.step()) return@forEachUnder false
            val key = index.copyOfRange(ACTOR_HEAD_SIZE, index.size)
            // Gone with its posting: a purge by an older build leaves the entries it does not know of.
            val value = db.get(entriesCf, key) ?: return@forEachUnder true
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            if (entry == null) page.unreadable() else page.offer(entry)
            true
        }
        page.page()
    }

    // Once, on the first open of a base written before the index existed, and before the schema says it has
    // one: a crash halfway through leaves the old stamp, and the next open starts again over the same keys.
    private fun indexChunks() {
        LOGGER.info("building the ledger's chunk-time index; this runs once")
        ChunkedBatch(db, writeOptions).use { batch ->
            db.forEachRow(entriesCf) { key, value ->
                chunkKey(key)?.let { batch.put(byChunkCf, it, NOTHING) }
                // Only a version 1 value has a spot, so the others are not decoded.
                if (value.isNotEmpty() && value[0].toInt() and EntryCodec.VERSION_MASK == EntryCodec.SPOT_VERSION) {
                    EntryCodec.decodeOrNull(key, value, registries)?.let { entry ->
                        spotKey(key, entry, knownIds)?.let { batch.put(byChunkCf, it, PostingKeys.identityOf(key)) }
                    }
                }
            }
            batch.flush()
        }
    }

    // The entries family is keyed by holder, not by time, so a time window is a walk over all of it.
    internal fun forEachEntry(action: (LedgerEntry) -> Unit) = gate.reading({}) {
        db.forEachRow(entriesCf) { key, value -> EntryCodec.decodeOrNull(key, value, registries)?.let(action) }
    }

    /**
     * Deletes every posting older than the cutoff and writes, dated at the cutoff, what each holder held by
     * then. Both go in one write: a purge cut short between them would leave every balance short of what it
     * deleted, or holding it twice. The writer waits meanwhile, as the openings take its transaction ids.
     * Unreadable rows are left where they are. One walk of the whole family, off any region thread. Returns
     * how many postings went and how many openings stand for them.
     */
    // ponytail: the whole purge is one batch in memory, a few dozen bytes a posting; delete by holder ranges
    // if a purge ever outgrows that.
    fun purgeBefore(cutoff: Long, dryRun: Boolean): Pair<Int, Int> = gate.reading({ 0 to 0 }) {
        writing.withLock {
            WriteBatch().use { batch ->
                val held = HashMap<Triple<Holder, Long, Int?>, Int>()
                val broken = HashSet<Long>()
                val ended = undo.endedBefore(cutoff)
                val carried = settlements.carriedBy(ended)
                val standing = HashSet<Long>()
                var deleted = 0
                // A posting whose form cannot be read has no opening to stand for it, and deleting it would
                // take its holder's balance with it: it stays.
                db.forEachRow(entriesCf) { key, value ->
                    val entry = EntryCodec.decodeOrNull(key, value, registries)
                    if (entry != null && entry.timestamp < cutoff && form(entry.itemFormId) != null) {
                        // CoreProtect's deposits and withdrawals face the void, without what hoppers and loot put in:
                        // added up, they would make up a balance nobody held.
                        if (entry.cause !in IMPORTED_MOVES) {
                            held.merge(
                                Triple(entry.holder, entry.itemFormId, entry.damage),
                                entry.qty,
                                Int::plus,
                            )
                        }
                        deleted++
                        if (!dryRun) deletePosting(batch, key, entry, broken)
                    } else if (entry != null && entry.txId in carried) {
                        standing += entry.txId
                    }
                }
                val openings = held.filterValues { it != 0 }.map { (key, qty) ->
                    val form = checkNotNull(form(key.second))
                    if (qty > 0) {
                        Transfer(Cause.PURGE_OPENING, Void, key.first, form, key.third, qty, cutoff)
                    } else {
                        Transfer(Cause.PURGE_OPENING, key.first, Void, form, key.third, -qty, cutoff)
                    }
                }
                if (!dryRun) {
                    for (opening in openings) writeTransaction(batch, listOf(opening))
                    undo.purge(batch, ended, standing)
                    batch.put(metaCf, META_TX_ID, longBytes(nextTxId))
                    db.write(writeOptions, batch)
                }
                return deleted to openings.size
            }
        }
    }

    // `broken` are the transactions some posting of went already: the row naming all of them goes with the first, once,
    // since a delete per posting buries it under as many tombstones.
    private fun deletePosting(batch: WriteBatch, key: ByteArray, entry: LedgerEntry, broken: MutableSet<Long>) {
        batch.delete(entriesCf, key)
        chunkKey(key)?.let { batch.delete(byChunkCf, it) }
        spotKey(key, entry, knownIds)?.let { batch.delete(byChunkCf, it) }
        actorKey(key, entry, knownIds)?.let { batch.delete(byActorCf, it) }
        if (broken.add(entry.txId)) batch.delete(txCf, longBytes(entry.txId))
    }

    fun transactionEntries(entry: LedgerEntry): List<LedgerEntry> = checkNotNull(transactionEntries(entry, Int.MAX_VALUE))

    /** Null when the transaction's index names more than [atMost] postings, which are then not read. */
    fun transactionEntries(entry: LedgerEntry, atMost: Int): List<LedgerEntry>? = gate.reading({ listOf(entry) }) {
        // The index has to be asked first. A transaction that reaches past the first pair holds a
        // posting at the facing ordinal that is nobody's other half, and answering from it would give
        // the same transaction a different extent depending on which of its own postings asked.
        val packed = db.get(txCf, longBytes(entry.txId))
        if (packed != null) {
            val keys = PostingKeys.unpack(entry.txId, packed, atMost) ?: return null
            val found = keys.mapNotNull { key ->
                db.get(entriesCf, key)?.let { EntryCodec.decodeOrNull(key, it, registries) }
            }
            return if (found.isEmpty()) listOf(entry) else found
        }
        // No index row means one movement, which writes exactly the ordinals 0 and 1, so the half
        // facing this one is a point read away.
        val other = entry.counterparty
        if (!other.addressable) return listOf(entry)
        val otherKey = EntryCodec.key(other, entry.timestamp, entry.txId, 1 - entry.ordinal, knownIds)
        val decoded = db.get(entriesCf, otherKey)?.let { EntryCodec.decodeOrNull(otherKey, it, registries) }
        if (decoded == null) listOf(entry) else listOf(entry, decoded)
    }

    fun form(itemFormId: Long): ByteArray? = forms.valueOf(itemFormId)

    fun payload(payloadId: Long): ByteArray? {
        val kept = gate.reading({ null }) { payloads.valueOf(payloadId) }
        return if (kept == null) null else payloadFix?.invoke(payloadId, kept) ?: kept
    }

    /**
     * What the ledger books to every slot under these holders, by form, counting only rows written up
     * to a moment: a pass that runs while this reads files rows about a later state than the one it is
     * being compared with. A holder stands for all its slots: a player's inventory, a container's
     * position.
     */
    fun slotBalances(under: List<Holder>, upTo: Long): Map<Holder, Map<FormKey, Int>> = gate.reading({ emptyMap() }) {
        val totals = HashMap<Holder, HashMap<FormKey, Int>>()
        for (holder in under) {
            forEachUnder(EntryCodec.holderPrefix(holder, knownIds), reverse = false) { key, value ->
                val entry = EntryCodec.decodeOrNull(key, value, registries)
                val form = entry?.takeIf { it.timestamp <= upTo }?.let { forms.valueOf(it.itemFormId) }
                if (entry != null && form != null) {
                    totals.getOrPut(entry.holder) { HashMap() }.merge(FormKey(form), entry.qty, Int::plus)
                }
                true
            }
        }
        totals
    }

    fun sweep(limit: Int, own: Walk? = null): SweepReport = checks.sweep(limit, own)

    fun blockPostings(limit: Int, own: Walk? = null): BlockPostingsPage = checks.blockPostings(limit, own)

    fun owe(player: UUID, debt: Debt) = debts.owe(player, debt)

    fun owedBy(player: UUID, unclaimed: Boolean = false): List<OwedItem> = debts.owedBy(player, unclaimed)

    /** A form for a row that moves nothing to be written under, whichever; null in a ledger that has none. */
    internal fun anyForm(): ByteArray? = forms.any()

    /** What everybody owes and is owed, for an undoing to find what the rollback it undoes left on record. */
    internal fun allOwed(): List<OwedItem> = debts.all()

    /** What joins are taking at this moment. */
    internal val chases = Chases()

    internal fun claim(item: OwedItem): Boolean = debts.claim(item)

    internal fun release(items: List<OwedItem>) = debts.release(items)

    internal fun stands(item: OwedItem): Boolean = debts.stands(item)

    fun forgive(owed: List<OwedItem>) = debts.forgive(owed)

    internal fun exchange(all: Exchange) = debts.exchange(all)

    /** On record before the rollback's first row, and once more with its end when its last one is written. */
    internal fun fileRun(run: RunNote) {
        if (run.end == 0L) return writeSynced { undo.fileRun(it, run) }
        // The world is changed by then: refused, it must not stop what is still to be taken back.
        debts.kept.write("the end of the rollback begun at ${Instant.ofEpochMilli(run.start)}") { undo.fileRun(it, run) }
    }

    internal fun runs(): List<RunNote> = undo.runs()

    internal fun runsAt(time: Long): List<RunNote> = undo.runsAt(time)

    internal fun settled(run: Long, place: Holder): List<Settlement> = settlements.of(run, place)

    internal fun settledOnce() = SettledOnce(settlements::ever)

    /** The piles undoings since then put down again, by the posting that had taken each off the ground. */
    internal fun laidSince(since: Long): Map<PostingRef, List<Settlement>> = settlements.since(since)
        .filter { it.share.qty <= 0 && it.party.who is ItemEntityRef }
        .mapNotNull { laid -> laid.party.ref?.let { it to laid } }.groupBy({ it.first }, { it.second })

    /**
     * How much of what each posting carried is asked for already, and not given back again: paid by whoever got it to any
     * rollback, or owed to one. By the player and the posting as well, how much of that is theirs.
     */
    internal fun asked(settled: SettledOnce = settledOnce()): Map<Any, Int> {
        val asked = HashMap<Any, Int>()
        val shares = settled.standing.map { (it.party.who as? PlayerHolder)?.uuid to it.share } +
            debts.all().flatMap { owed -> owed.debt.answer?.shares.orEmpty().map { owed.player to it } }
        for ((who, share) in shares) {
            if (share.got == null || share.qty <= 0) continue
            asked.merge(share.got, share.qty, Int::plus)
            if (who != null) asked.merge(who to share.got, share.qty, Int::plus)
        }
        return asked
    }

    internal fun handsOf(run: Long): List<HandNote> = undo.hands(run)

    fun ownerAt(world: UUID, x: Int, y: Int, z: Int): UUID? = notes.ownerAt(world, x, y, z)

    fun setOwnerAt(world: UUID, x: Int, y: Int, z: Int, owner: UUID) = notes.setOwnerAt(world, x, y, z, owner)

    fun clearOwnerAt(world: UUID, x: Int, y: Int, z: Int) = notes.clearOwnerAt(world, x, y, z)

    override fun current(form: ByteArray): ByteArray {
        val fix = unnamedForm ?: return form
        val key = FormKey(form)
        return forms.renewals[key] ?: if (forms.lookup(form) != null) form else forms.renewals.getOrPut(key) { fix(form) }
    }

    // A block placed on an older game was noted with the form of its item there.
    override fun formAt(at: WorldBlock): ByteArray? = notes.formAt(at)?.let(::current)

    override fun setFormAt(at: WorldBlock, form: ByteArray) = notes.setFormAt(at, form)

    override fun clearFormAt(at: WorldBlock) = notes.clearFormAt(at)

    override fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> =
        notes.takeFormsAt(positions).mapValues { current(it.value) }

    override fun writeOff(positions: List<WorldBlock>, some: Boolean, row: (WorldBlock, ByteArray) -> Transfer?) =
        notes.writeOff(positions, some) { at, form -> row(at, current(form)) }

    override fun close() {
        intake.withLock { running = false }
        writerThread.join()
        gate.close(db, "the ledger", ::closeNatives)
    }

    private fun closeNatives() {
        db.closeWithHandles(cfHandles)
        closeOptions()
    }

    private fun closeOptions() {
        writeOptions.close()
        syncWriteOptions.close()
        entriesOptions.close()
        pointReadOptions.close()
        unfilteredOptions.close()
        // The table configs hold these, so they may only go once nothing can reach them.
        bloom.close()
        dbOptions.close()
        stopLending()
    }

    override fun loadAll(): List<RegistryRow> = gate.reading({ emptyList() }) {
        val rows = ArrayList<RegistryRow>()
        // Loaded in part, the registry would mint fresh numbers over names it still holds on disk, so a
        // walk that meets an error throws rather than ending early.
        db.forEachRow(registryCf) { key, value ->
            val ns = RegistryNamespace.byId(key[0].toInt() and BYTE_MASK)
            if (ns != null) rows += RegistryRow(ns, key.copyOfRange(1, key.size), ByteReader(value).varInt())
        }
        rows
    }

    override fun nextId(ns: RegistryNamespace): Int {
        val id = registryCounters.getValue(ns)
        registryCounters[ns] = id + 1
        return id.toInt()
    }

    // Never into the writer's batch, even on the writer thread: a player first seen by the writer is
    // named by a block row the moment a block writer finds the number, long before that batch is written,
    // and a transaction rolled out of it would take the row along while the number stays handed out.
    // Called under the registry's lock, so each counter written is the highest yet.
    override fun persist(rows: List<RegistryRow>) = writeSynced { batch ->
        for (row in rows) {
            val key = ByteWriter(1 + row.keyBytes.size).byte(row.ns.id).bytes(row.keyBytes).toByteArray()
            batch.put(registryCf, key, ByteWriter(VAR_INT_SIZE).varInt(row.id).toByteArray())
        }
        for (ns in rows.mapTo(HashSet()) { it.ns }) {
            batch.put(metaCf, registryCounterKey(ns), longBytes(registryCounters.getValue(ns)))
        }
    }

    private fun runWriter() = progress.run(
        db,
        stopping = { !running },
        // The transaction queue too: one queued between the writer's last poll and the stop is still to be written.
        idle = { overlay.isEmpty && queue.isEmpty() },
        beforeEach = {
            overlay.writePending()
            debts.kept.retry()
        },
    ) { batch ->
        writing.withLock { writeAll(batch) }
        transactionsWritten.addAndGet(batch.size.toLong())
    }.also { debts.kept.lose() }

    // Stands in, in tests, for a disk that refuses the batch.
    @Volatile
    internal var beforeWrite: () -> Unit = {}

    // A transaction that fails to encode is rolled back out of the batch and logged, so one bad row can't
    // silence the writer. A base that cannot write fails the whole batch instead, and the writer tries
    // it again as it was.
    // Anything thrown, errors included, takes the forms and transaction numbers back before the retry.
    @Suppress("TooGenericExceptionCaught")
    private fun writeAll(transactions: List<List<Transfer>>, also: (WriteBatch) -> Unit = {}) {
        val txIdBefore = nextTxId
        forms.recording()
        try {
            WriteBatch().use { batch ->
                pendingBatch = batch
                try {
                    for (transaction in transactions.flatMap(::fitting)) {
                        val formsBefore = forms.recorded()
                        batch.attempt({ failure ->
                            // The forms this transaction named left with it; still interned, their numbers would
                            // go to later postings with no form row behind them.
                            forms.forgetRecorded(formsBefore)
                            LOGGER.log(Level.SEVERE, "a movement could not be written and was dropped", failure)
                        }) { writeTransaction(batch, transaction) }
                    }
                } finally {
                    pendingBatch = null
                }
                // Once for the batch, after the last number it took: written per transaction, each was another
                // version of the same key in the memtable, and the meta family flushed every few seconds.
                batch.put(metaCf, META_TX_ID, longBytes(nextTxId))
                also(batch)
                beforeWrite()
                db.write(writeOptions, batch)
            }
        } catch (failure: Throwable) {
            // The same for the whole batch: its retry has to mint and stage them again. The transaction
            // numbers go back too, so the retry writes the very rows this attempt would have.
            forms.forgetRecorded()
            nextTxId = txIdBefore
            throw failure
        } finally {
            forms.stopRecording()
        }
    }

    // The posting ordinal is one byte, and a chunk of a rollback or a /fill over many containers can hold
    // more postings than that. Written whole it would fail and lose every row; cut at a movement's
    // boundary, each posting still finds its other half in its own transaction, and only the walk across
    // Void from one piece to the next is lost.
    private fun fitting(transaction: List<Transfer>): List<List<Transfer>> {
        if (transaction.size * 2 <= EntryCodec.MAX_ORDINAL + 1) return listOf(transaction)
        val pieces = ArrayList<List<Transfer>>()
        var start = 0
        var postings = 0
        transaction.forEachIndexed { index, transfer ->
            val count = listOf(transfer.from, transfer.to).count { it.addressable }
            if (postings + count > EntryCodec.MAX_ORDINAL + 1) {
                pieces += transaction.subList(start, index)
                start = index
                postings = 0
            }
            postings += count
        }
        pieces += transaction.subList(start, transaction.size)
        return pieces
    }

    /**
     * Movements brought over from another journal (`importer/`), one transaction each under the number its
     * importer gave it, written at once rather than through the writer. The numbers are below every one the
     * writer hands out, so these sort before its rows wherever the transaction number orders them, and taken
     * from the source, so writing the same movements again lands on the same keys with the same bytes.
     */
    // Under the writer's lock: a form the import interns while the writer holds a batch would be filed with a counter
    // that batch then writes back over. Synced, because the mark that says how far an import got is. A movement that
    // cannot be written is dropped and counted, as the writer drops one, so one bad row cannot stop an import for good.
    fun importTransfers(transfers: List<Pair<Long, Transfer>>): Int = gate.reading({ error(LEDGER_CLOSED) }) {
        holdingWriter {
            var dropped = 0
            // Before the registry is held below: a form never seen is fsynced on its own, and a world naming a new
            // player or state would wait for every one of them.
            for ((_, transfer) in transfers) forms.idOf(transfer.form)
            WriteBatch().use { batch ->
                // The players a batch names for the first time are fsynced together, not one at a time.
                registries.batched {
                    for ((txId, transfer) in transfers) {
                        require(txId < 0) { "imported transactions are numbered below the writer's" }
                        batch.attempt({ dropped++ }) { writeTransaction(batch, listOf(transfer), txId) }
                    }
                }
                db.write(syncWriteOptions, batch)
            }
            dropped
        }
    }

    /** Runs [body] while the writer holds no batch: what it interns is filed with counters nothing writes back over. */
    internal fun <T> holdingWriter(body: () -> T): T = writing.withLock(body)

    /**
     * When this journal began, as near as it can still tell: the time of its oldest transaction of more than one
     * posting. An import may bring over only what is older. Null for a journal with none.
     */
    fun journalStart(): Long? = gate.reading({ error(LEDGER_CLOSED) }) {
        db.newIterator(txCf).use { iter ->
            // Imported numbers are negative and sort after every one the writer handed out.
            iter.seekToFirst()
            while (iter.isValid) {
                val txId = ByteReader(iter.key()).longBE()
                if (txId < 0) break
                val key = PostingKeys.unpack(txId, iter.value())?.firstOrNull()
                val entry = key?.let { k -> db.get(entriesCf, k)?.let { EntryCodec.decodeOrNull(k, it, registries) } }
                if (entry != null) return entry.timestamp
                iter.next()
            }
        }
        null
    }

    /** How far an import got through a source, by the name it gave it; 0 for one never begun. */
    fun importMark(name: String): Long = gate.reading({ error(LEDGER_CLOSED) }) {
        db.get(metaCf, importMarkKey(name))?.let { ByteReader(it).longBE() } ?: 0
    }

    fun setImportMark(name: String, mark: Long) = writeSynced { it.put(metaCf, importMarkKey(name), longBytes(mark)) }

    private fun importMarkKey(name: String) = "import:$name".toByteArray()

    private fun writeTransaction(batch: WriteBatch, transaction: List<Transfer>, given: Long? = null) {
        val txId = given ?: nextTxId++
        val keys = ArrayList<ByteArray>(transaction.size * 2)
        var notes = 0
        for (transfer in transaction) {
            val itemFormId = forms.idOf(transfer.form)
            val leaving = PostingRef(txId, keys.size).takeIf { transfer.from.addressable }
            for (note in transfer.notes) undo.file(batch, note, txId, notes++, leaving)
            for (posting in postingsOf(transfer, itemFormId, txId)) {
                if (!posting.holder.addressable) continue
                val entry = posting.copy(ordinal = keys.size)
                val key = EntryCodec.key(entry.holder, entry.timestamp, txId, entry.ordinal, registries)
                batch.put(entriesCf, key, EntryCodec.value(entry, registries))
                chunkKey(key)?.let { batch.put(byChunkCf, it, NOTHING) }
                spotKey(key, entry, registries)?.let { batch.put(byChunkCf, it, PostingKeys.identityOf(key)) }
                actorKey(key, entry, registries)?.let { batch.put(byActorCf, it, NOTHING) }
                keys += key
            }
        }
        // The two halves of a plain movement name each other and sit at ordinals 0 and 1, so the
        // second is a point read away and an index row would be a second write for nothing. Anything
        // larger — a break that drops several stacks at once, both sides of a mutation facing the
        // Void — has no such handle on its remaining postings and could not be reassembled at all.
        if (transaction.size > 1) batch.put(txCf, longBytes(txId), PostingKeys.pack(keys))
        // In the batch that gives them back, so a crash cannot leave the items returned and the
        // postings still waiting to be returned a second time.
        givingBack(batch, transaction.flatMap { it.reverts }, txId)
    }

    private fun givingBack(batch: WriteBatch, refs: List<PostingRef>, txId: Long) {
        if (refs.isEmpty()) return
        givings.putIfAbsent(System.currentTimeMillis(), txId)
        if (givings.size > GIVINGS) givings.pollFirstEntry()
        for (ref in refs) batch.put(compensatedCf, refKey(ref), longBytes(txId))
    }

    private fun refKey(ref: PostingRef): ByteArray = ByteWriter(Long.SIZE_BYTES + 1).longBE(ref.txId).byte(ref.ordinal).toByteArray()

    /** What gave this posting back last, whether that stands or not, what gave that back in turn, and so on to the end. */
    internal fun giversOf(ref: PostingRef): List<Long> = gate.reading({ emptyList() }) {
        val first = db.get(compensatedCf, refKey(ref))?.let { ByteReader(it).longBE() }
        if (first == null) emptyList() else db.newIterator(compensatedCf).use { giversFrom(it, first) }
    }

    // One link past the depth at most.
    private fun giversFrom(iter: RocksIterator, first: Long): List<Long> = generateSequence(first) { giver ->
        val prefix = longBytes(giver)
        iter.seek(prefix)
        // A chain cut short by an error flips the parity of everything after it.
        if (!iter.isValid) iter.status()
        if (iter.isValid && iter.key().startsWith(prefix)) ByteReader(iter.value()).longBE() else null
    }.take(MAX_UNDO_DEPTH + 1).toList()

    /** The transaction that last gave this posting back, whether that was given back in its turn or not. */
    internal fun giverOf(ref: PostingRef): Long? = gate.reading({ null }) {
        db.get(compensatedCf, refKey(ref))?.let { ByteReader(it).longBE() }
    }

    /**
     * Which of these postings a rollback has already given back, each with the transaction that gave
     * it back. A giving back can be given back in turn — a rollback undone by rolling back its own rows
     * — and then the posting is owed again, so the chain is followed to its end: an odd number of links
     * is given back, an even one is not. A compensating transaction counts as undone when any of its
     * postings was given back. [asOf], what was given back from that moment on is left out.
     */
    fun compensated(refs: Collection<PostingRef>, asOf: Long = Long.MAX_VALUE): Map<PostingRef, Long> = gate.reading({ emptyMap() }) {
        if (refs.isEmpty()) return emptyMap()
        val since = givings.ceilingEntry(asOf)?.value ?: Long.MAX_VALUE
        val asked = refs.toList()
        val by = db.multiGetAsList(List(asked.size) { compensatedCf }, asked.map(::refKey))
        val given = HashMap<PostingRef, Long>()
        db.newIterator(compensatedCf).use { iter ->
            asked.forEachIndexed { index, ref ->
                val first = by[index]?.let { ByteReader(it).longBE() } ?: return@forEachIndexed
                // One followed to the depth and not to its end is odd too, and taken for given back.
                if (giversFrom(iter, first).takeWhile { it < since }.size % 2 == 1) given[ref] = first
            }
        }
        given
    }

    // The two sides of a movement: what left its holder, then what arrived at the other one.
    private fun postingsOf(transfer: Transfer, itemFormId: Long, txId: Long): List<LedgerEntry> {
        val leaving = LedgerEntry(
            holder = transfer.from,
            timestamp = transfer.timestamp,
            txId = txId,
            kind = transfer.kind,
            cause = transfer.cause,
            confidence = transfer.confidence,
            counterparty = transfer.to,
            itemFormId = itemFormId,
            qty = -transfer.qty,
            damage = transfer.damage,
            actor = transfer.actor,
            // The one place every write passes: a y the position code cannot hold (a player flung far above the
            // build limit) would make the value and the index key throw and the movement be lost.
            spot = transfer.spot?.takeIf { it.y in Zcode.MIN_Y..Zcode.MAX_Y },
        )
        return listOf(leaving, leaving.copy(holder = transfer.to, counterparty = transfer.from, qty = transfer.qty))
    }

    private inline fun forEachUnder(
        prefix: ByteArray,
        reverse: Boolean,
        from: ByteArray? = null,
        action: (ByteArray, ByteArray) -> Boolean,
    ) = db.forEachUnder(entriesCf, prefix, reverse, from, action)

    private fun scan(prefix: ByteArray, window: LongRange, reverse: Boolean, page: PageFill): EntryPage {
        if (page.limit <= 0) return EntryPage(emptyList(), false)
        // A holder's keys run straight on into the time, so its walk starts at the window and stops where it
        // ends: the rows outside it would otherwise use up `steps` before the window is reached.
        val from = seekKey(prefix, if (reverse) window.last else window.first, reverse)
        forEachUnder(prefix, reverse, from) { key, value ->
            if (timeAt(key, prefix.size).let { if (reverse) it < window.first else it > window.last }) return@forEachUnder false
            if (!page.step()) return@forEachUnder false
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            // A row that does not decode cannot say when it was written, so it counts whatever the window.
            if (entry == null) page.unreadable() else if (entry.timestamp in window) page.offer(entry)
            !page.overflowed
        }
        return page.page()
    }

    // An interned row must land in the same batch as the counter that named it, or a crash in between
    // hands the same number out twice. The writer's forms go into its own batch, with the rows that name
    // them; anything else is written and fsynced on its own before its number is handed out.
    private fun stage(write: (WriteBatch) -> Unit) {
        if (Thread.currentThread() === writerThread) pendingBatch?.let { return write(it) }
        writeSynced(write)
    }

    private fun writeSynced(fill: (WriteBatch) -> Unit) = gate.reading({ error(LEDGER_CLOSED) }) {
        WriteBatch().use { batch ->
            fill(batch)
            db.write(syncWriteOptions, batch)
        }
    }

    private fun registryCounterKey(ns: RegistryNamespace): ByteArray = "reg:${ns.id}".toByteArray()

    // Interning, lossless and whole: what goes in comes back out byte for byte, because an edit to a
    // sign has to be reproducible from what was kept of it.
    inner class InternTable(private val cf: ColumnFamilyHandle, private val counterKey: ByteArray) {
        private val idByValue = ConcurrentHashMap<FormKey, Long>()
        private val valueById = ConcurrentHashMap<Long, ByteArray>()
        private var nextId: Long = 0

        fun load() {
            nextId = db.readCounter(metaCf, counterKey)
            db.forEachRow(cf) { key, value -> remember(ByteReader(key).longBE(), value) }
        }

        // One lock for the same mint race as `Registries`.
        // Handed out only once staged, so a failed write never leaves a cached number nothing was written under.
        fun idOf(value: ByteArray): Long {
            val key = FormKey(value)
            return idByValue[key] ?: synchronized(this) {
                idByValue[key] ?: nextId++.also { id ->
                    stage {
                        it.put(cf, longBytes(id), value)
                        it.put(metaCf, counterKey, longBytes(nextId))
                    }
                    remember(id, value)
                    minted.get()?.add(id)
                }
            }
        }

        fun valueOf(id: Long): ByteArray? = valueById[id]

        fun any(): ByteArray? = valueById.values.firstOrNull()

        val all: Map<Long, ByteArray> get() = valueById

        /** What [renew] put in place of older values, by those. */
        val renewals = ConcurrentHashMap<FormKey, ByteArray>()

        /**
         * Reads each number in [renewed] as the value given for it from now on. The old bytes, and those an [earlier] update
         * gave, still find the number: a note on a block holds them. Returns the numbers that came to one value with another,
         * and that other, which stands for both.
         */
        fun renew(renewed: Map<Long, ByteArray>, earlier: List<Pair<Long, ByteArray>>): Map<Long, Long> {
            val before = renewed.keys.mapNotNull { id -> valueById[id]?.let { id to it } } + earlier
            valueById += renewed
            val merged = HashMap<Long, Long>()
            for ((id, now) in renewed.toSortedMap()) {
                val standing = idByValue[FormKey(now)]?.takeIf { valueById[it].contentEquals(now) } ?: id
                idByValue[FormKey(now)] = standing
                if (standing != id) merged[id] = standing
            }
            for ((id, was) in before) {
                val now = valueById[id]?.takeUnless { it.contentEquals(was) } ?: continue
                renewals[FormKey(was)] = now
                idByValue.putIfAbsent(FormKey(was), id)
            }
            return merged
        }

        // The ids this thread mints from `recording()` on, so the writer can forget the ones whose rows a
        // rolled-back transaction took with it. Other threads stage into batches of their own.
        private val minted = ThreadLocal<MutableList<Long>?>()

        fun recording() = minted.set(ArrayList())

        // How many this thread has minted since `recording()`, so `forgetRecorded` can take only those after.
        fun recorded(): Int = minted.get()?.size ?: 0

        fun stopRecording() = minted.remove()

        @Synchronized
        fun forgetRecorded(since: Int = 0) {
            val ids = minted.get() ?: return
            val gone = ids.subList(since, ids.size)
            for (id in gone) valueById.remove(id)?.let { idByValue.remove(FormKey(it), id) }
            gone.clear()
        }

        // Unlike idOf, never mints: asking about a value must not intern it.
        fun lookup(value: ByteArray): Long? = idByValue[FormKey(value)]

        private fun remember(id: Long, value: ByteArray) {
            idByValue[FormKey(value)] = id
            valueById[id] = value
        }
    }
}
