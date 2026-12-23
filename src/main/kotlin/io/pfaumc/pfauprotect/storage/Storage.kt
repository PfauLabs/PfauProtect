package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.HolderType
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PostingRef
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
import io.pfaumc.pfauprotect.storage.rocks.afterPrefix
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
import org.rocksdb.BloomFilter
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.LRUCache
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteBufferManager
import org.rocksdb.WriteOptions
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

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

// A row this build cannot decode is not a row without gaps: it is a row nobody looked at. Counting
// the two together would let a ledger that has become unreadable report a clean sweep.
data class SweepReport(val checked: Int, val unreadable: Int, val gaps: List<String>, val reachedEnd: Boolean)

// `complete` tells a walk that reached the end from one cut off by its budget, which the list size can't;
// `unreadable` lets a rollback refuse to act over rows it couldn't decode.
data class EntryPage(val entries: List<LedgerEntry>, val complete: Boolean, val unreadable: Int = 0)

// Everything the item plane holds against one block position, and the rows of that position nobody
// could decode. A row that did not decode never balanced to anything, so it is counted apart from the
// postings rather than left out of them; `at` is null only where no row of the position decoded at all
// and the position cannot even be named.
data class BlockPostings(val at: WorldBlock?, val entries: List<LedgerEntry>, val unreadable: Int)

data class BlockPostingsPage(val positions: List<BlockPostings>, val reachedEnd: Boolean)

// What a rollback took back from a player who was not there to give it: the form, how many, and who ran
// the rollback. `key` is where it is kept, to be forgiven once taken.
class OwedItem(
    val key: ByteArray,
    val formId: Long,
    val qty: Int,
    val actor: UUID?,
    val since: Long = 0,
    val slots: List<Int> = emptyList(),
)

// Raised by a change to the key layout, the set of column families or the meaning of stored numbers:
// the record version in the value covers none of them, so without the bump an older database opens and
// every key is parsed as something it never was. Version 4 moved menu numbers to a registry without
// touching the layout; an ordinary entry's header byte is pinned to 0x00, so only this number can refuse
// such a database. WIDENS_FROM differ only by families this build adds on open, and an older build then
// refuses the result by the stamp. Version 7 added the chunk-time index, built from the rows on the first
// open of an older base. Version 9 added the actor index, empty for older rows: none of them has a cause it holds.
private const val SCHEMA_VERSION = 9L
private val WIDENS_FROM = setOf(4L, 5L, 6L, 7L, 8L)

// How many times a giving back is followed to the giving back of itself: a rollback, its undo, the
// undo of that. Past this a posting is taken as given back, which is the side that cannot mint items.
internal const val MAX_UNDO_DEPTH = 16

private const val FORMS = 0
private const val OWNERS = 1
private const val UUID_SIZE = 16
private const val MAX_REGION_SIDE_CHUNKS = 32

// The widest radius whose square fits the region read wherever its centre falls: 2r blocks starting on
// a chunk's last block reach into ceil(2r / 16) chunks after it.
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

// Rows that name their player only as the actor, with none of the player's own slots at either end, so the player's
// holders never lead to them: a throw straight out of somebody's container, and CoreProtect's deposits and
// withdrawals, which face the void.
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
private val META_SWEEP_CURSOR = "sweep_cursor".toByteArray()
private val META_BLOCK_CURSOR = "block_cursor".toByteArray()

private val WORLD_BLOCK_PREFIX = byteArrayOf(HolderType.WORLD_BLOCK.toByte())

internal val LOGGER: Logger = Logger.getLogger("PfauProtect")

internal fun longBytes(v: Long): ByteArray = ByteWriter(8).longBE(v).toByteArray()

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
                "$writer writer did not catch up in ${DRAIN_TIMEOUT_NANOS / 1_000_000} ms, ${behind()} $unit are unwritten"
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
                val until = System.nanoTime() + pause * 1_000_000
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
            "$writer writer cannot write for ${(now - failingSince) / 60_000} min now, " +
                "$backlog $unit wait, ${dropped.get() - droppedBefore} dropped: ${cause.message}",
        )
    }

    private fun recovered() {
        val minutes = (System.currentTimeMillis() - failingSince) / 60_000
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

    // What a rollback took back from a player who was offline, kept until they join: the player and an
    // ever-growing number as the key, the form, the quantity and who ran the rollback as the value.
    private val confiscationsCf: ColumnFamilyHandle

    // Every posting of a container or a block position again, by world, chunk and time: see [ChunkTime].
    private val byChunkCf: ColumnFamilyHandle
    private val byActorCf: ColumnFamilyHandle
    private val nextOwed = AtomicLong(System.currentTimeMillis() * 1000)

    private val queue = LinkedBlockingQueue<List<Transfer>>()

    // Notes are set from region threads, which must not wait on the writer, so a note goes into this
    // overlay at once (reads look here first) and the writer removes it once written. A null value is a
    // cleared note.
    private data class NoteKey(val family: Int, val at: WorldBlock)

    // Compared by identity: the writer takes a note off the overlay only if it is still this very write.
    private class NoteWrite(val key: NoteKey, val value: ByteArray?)

    private val pendingNotes = ConcurrentHashMap<NoteKey, NoteWrite>()

    // Every box owner note, read whole at open: a box is broken on its region thread, which must not read
    // the base. ponytail: one entry per shulker box standing, plus any a plugin removed without a break;
    // load per chunk if that ever grows past memory.
    private val boxOwners = ConcurrentHashMap<WorldBlock, UUID>()
    private val noteQueue = LinkedBlockingQueue<NoteWrite>()
    private val progress = WriterProgress("ledger", "transfers", queue, LEDGER_BACKLOG_LIMIT) { it.size }

    // What the writer took off `noteQueue` and could not write yet; the writer's alone.
    private var heldNotes: List<NoteWrite>? = null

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
        entriesCf = cfHandles[1]
        itemFormsCf = cfHandles[2]
        registryCf = cfHandles[3]
        metaCf = cfHandles[4]
        nestedOwnersCf = cfHandles[5]
        txCf = cfHandles[6]
        placedFormsCf = cfHandles[7]
        blockPayloadsCf = cfHandles[8]
        compensatedCf = cfHandles[9]
        confiscationsCf = cfHandles[10]
        byChunkCf = cfHandles[11]
        byActorCf = cfHandles[12]

        storedAtOpen = stored
        failClosed {
            nextTxId = db.readCounter(metaCf, META_TX_ID)
            for (ns in RegistryNamespace.entries) registryCounters[ns] = db.readCounter(metaCf, registryCounterKey(ns))
        }
    }

    private val writerThread = Thread(::runWriter, "pfauprotect-ledger-writer").apply { isDaemon = true }

    val registries = Registries(this)
    val forms = InternTable(itemFormsCf, META_ITEM_FORM_ID)

    // Block rows in the world bases cite these ids, so interning is synced (see syncWriteOptions).
    internal val payloads = PayloadTable(db, blockPayloadsCf, metaCf, META_BLOCK_PAYLOAD_ID, ::writeSynced)

    // Unregistered ids map to -1, which encodes to a number neither registry hands out, so a scan for
    // them finds nothing.
    private val knownIds = IdResolver { ns, uuid -> registries.lookupUuid(ns, uuid) ?: UNASSIGNED }

    init {
        failClosed {
            registries.load()
            forms.load()
            payloads.load()
            loadBoxOwners()
            // After the registries: a spot entry names its world by number. The stamp follows the index, so a
            // crash between them starts the rebuild again.
            // A 7 or 8 base already has the chunk-time index, so only 4..6 rebuild it.
            if (storedAtOpen != null && storedAtOpen in 4L..6L) indexChunks()
            if (storedAtOpen != SCHEMA_VERSION) db.put(metaCf, META_SCHEMA, longBytes(SCHEMA_VERSION))
            writerThread.start()
        }
    }

    // A damaged note costs one box its name, and must not keep the whole ledger from opening.
    private fun loadBoxOwners() {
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
    ): EntryPage = gate.reading({ EntryPage(emptyList(), false) }) {
        scan(EntryCodec.holderPrefix(holder, knownIds), fromTs, toTs, reverse, limit, keep, steps)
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
                // A spot entry carries its posting's key; the other tags are the key turned round.
                val key = if (tag == HolderType.SPOT_TAG) {
                    db.get(byChunkCf, index)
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
        return ChunkTime.key(key.copyOfRange(1, POSITIONAL_HEAD_SIZE), key[0].toInt() and 0xFF, key, POSITIONAL_HEAD_SIZE)
    }

    // The chunk-time entry of a player's posting that has a spot, which has no position in its key. Its
    // value is the posting's key, as the entry cannot be turned back into it.
    private fun spotKey(key: ByteArray, entry: LedgerEntry, ids: IdResolver): ByteArray? {
        val spot = entry.spot ?: return null
        if (entry.holder !is PlayerHolder) return null
        val scope = ByteWriter(EntryCodec.WORLD_NO_SIZE).shortBE(ids.id(RegistryNamespace.WORLD, spot.world)).toByteArray()
        val position = Zcode.encode(spot.x, spot.y, spot.z) + key.copyOfRange(key.size - ROW_TAIL_SIZE, key.size)
        return ChunkTime.key(scope, HolderType.SPOT_TAG, position, 0)
    }

    // The actor-time entry of a row [ACTOR_INDEXED] holds, on the side it left, so each movement has one.
    private fun actorKey(key: ByteArray, entry: LedgerEntry, ids: IdResolver): ByteArray? {
        val actor = entry.actor ?: return null
        // A deposit out of the void has no side it left, so its one posting is the one indexed.
        if (entry.cause !in ACTOR_INDEXED || entry.qty >= 0 && entry.cause != Cause.CP_CONTAINER_ADD) return null
        return actorIndexKey(ids.id(RegistryNamespace.PLAYER, actor), entry.timestamp, key)
    }

    /**
     * The rows [ACTOR_INDEXED] holds that name [actor], newest first, as many as [keep] keeps up to [limit], stepping
     * over at most [steps] of them before the page says it was cut short.
     */
    fun actorPage(
        actor: UUID,
        fromTs: Long,
        toTs: Long,
        limit: Int,
        keep: (LedgerEntry) -> Boolean = { true },
        steps: Int = Int.MAX_VALUE,
    ): EntryPage = gate.reading({ EntryPage(emptyList(), false) }) {
        val number = registries.lookupUuid(RegistryNamespace.PLAYER, actor) ?: return EntryPage(emptyList(), true)
        val prefix = ByteWriter(4).intBE(number).toByteArray()
        val found = ArrayList<LedgerEntry>()
        var walked = 0
        var unreadable = 0
        val from = seekKey(prefix, toTs, reverse = true)
        db.forEachUnder(byActorCf, prefix, reverse = true, from = from) { index, _ ->
            if (timeAt(index, prefix.size) < fromTs || found.size > limit) return@forEachUnder false
            if (walked++ >= steps) return@forEachUnder false
            val key = index.copyOfRange(ACTOR_HEAD_SIZE, index.size)
            // An entry whose posting is gone cannot be shown, and is counted as a row that could not be read.
            val entry = db.get(entriesCf, key)?.let { EntryCodec.decodeOrNull(key, it, registries) }
            if (entry == null) unreadable++ else if (keep(entry)) found += entry
            true
        }
        EntryPage(found.take(limit), found.size <= limit && walked <= steps, unreadable)
    }

    // Once, on the first open of a base written before the index existed, and before the schema says it has
    // one: a crash halfway through leaves the old stamp, and the next open starts again over the same keys.
    private fun indexChunks() {
        LOGGER.info("building the ledger's chunk-time index; this runs once")
        ChunkedBatch(db, writeOptions).use { batch ->
            db.forEachRow(entriesCf) { key, value ->
                chunkKey(key)?.let { batch.put(byChunkCf, it, NOTHING) }
                // Only a version 1 value has a spot, so the others are not decoded.
                if (value.isNotEmpty() && value[0].toInt() and 0x07 == EntryCodec.SPOT_VERSION) {
                    EntryCodec.decodeOrNull(key, value, registries)?.let { entry ->
                        spotKey(key, entry, knownIds)?.let { batch.put(byChunkCf, it, key) }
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
                    }
                }
                val openings = held.filterValues { it != 0 }.map { (key, qty) ->
                    val form = form(key.second)!!
                    if (qty > 0) {
                        Transfer(Cause.PURGE_OPENING, Void, key.first, form, key.third, qty, cutoff)
                    } else {
                        Transfer(Cause.PURGE_OPENING, key.first, Void, form, key.third, -qty, cutoff)
                    }
                }
                if (!dryRun) {
                    for (opening in openings) writeTransaction(batch, listOf(opening))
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

    fun transactionEntries(entry: LedgerEntry): List<LedgerEntry> = transactionEntries(entry, Int.MAX_VALUE)!!

    /** Null when the transaction's index names more than [atMost] postings, which are then not read. */
    fun transactionEntries(entry: LedgerEntry, atMost: Int): List<LedgerEntry>? = gate.reading({ listOf(entry) }) {
        // The index has to be asked first. A transaction that reaches past the first pair holds a
        // posting at the facing ordinal that is nobody's other half, and answering from it would give
        // the same transaction a different extent depending on which of its own postings asked.
        val packed = db.get(txCf, longBytes(entry.txId))
        if (packed != null) {
            if (ByteReader(packed).varInt() > atMost) return null
            val found = unpackKeys(packed).mapNotNull { key ->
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

    fun payload(payloadId: Long): ByteArray? = gate.reading({ null }) { payloads.valueOf(payloadId) }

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

    // Every posting that doesn't face the void needs its opposite half; a missing half is a hole in the
    // capture. Each pass resumes from a stored cursor, so the whole ledger is covered at a fixed cost per
    // pass.
    fun sweep(limit: Int): SweepReport = gate.reading({ SweepReport(0, 0, emptyList(), false) }) {
        val gaps = ArrayList<String>()
        var checked = 0
        var unreadable = 0
        var last: ByteArray? = null
        var reachedEnd = true
        var found = false
        fun walk(from: ByteArray?) = forEachUnder(ByteArray(0), reverse = false, from = from) { key, value ->
            found = true
            // Unreadable rows spend the budget too: a stretch of them the length of a year would
            // otherwise be walked in a single pass, on the thread that asked for one pass worth.
            if (checked + unreadable >= limit) {
                reachedEnd = false
                return@forEachUnder false
            }
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            if (entry == null) {
                unreadable++
            } else {
                checked++
                gapOf(entry)?.let { gaps += it }
            }
            last = key
            true
        }
        val cursor = db.get(metaCf, META_SWEEP_CURSOR)
        // A trailing zero byte makes the first key after the cursor itself.
        walk(cursor?.let { it.copyOf(it.size + 1) })
        // The walk throws on an error rather than end, so this never wraps round past damage to restart
        // every pass at the first key.
        if (cursor != null && !found) walk(null)
        if (reachedEnd || last == null) db.delete(metaCf, META_SWEEP_CURSOR) else db.put(metaCf, META_SWEEP_CURSOR, last)
        SweepReport(checked, unreadable, gaps, reachedEnd)
    }

    /**
     * The postings standing against block positions, walked under the one holder type that addresses
     * one. The rows of a position are contiguous — the key is the holder type, the world number, the
     * position, and only then the time — so every position comes back whole and is settled once.
     * Each pass picks up where the last one stopped, unloaded chunks and all.
     *
     * The budget is counted in rows but spent at a position boundary: half of a position's postings
     * balance to something the position never held.
     */
    fun blockPostings(limit: Int): BlockPostingsPage = gate.reading({ BlockPostingsPage(emptyList(), false) }) {
        if (limit <= 0) return BlockPostingsPage(emptyList(), false)
        val cursor = db.get(metaCf, META_BLOCK_CURSOR)
        val positions = ArrayList<BlockPostings>()
        val entries = ArrayList<LedgerEntry>()
        var unreadable = 0
        var position: ByteArray? = null
        var rows = 0
        var settled: ByteArray? = null
        var reachedEnd = true
        forEachUnder(WORLD_BLOCK_PREFIX, reverse = false, from = cursor) { key, value ->
            val at = key.copyOf(EntryCodec.POSITION_PREFIX_SIZE)
            val done = position
            if (done != null && !done.contentEquals(at)) {
                positions += BlockPostings(entries.firstOrNull()?.holder as? WorldBlock, ArrayList(entries), unreadable)
                entries.clear()
                unreadable = 0
                // Parked past the whole position rather than on its last row: the time follows the
                // position in the key, so a posting written to a position already settled sorts after
                // every row of it this pass read, and a cursor on that row would hand the next pass the
                // position with nothing but its new rows and a total that was never the position's.
                settled = afterPrefix(done)
                if (rows >= limit) {
                    reachedEnd = false
                    return@forEachUnder false
                }
            }
            position = at
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            if (entry == null) unreadable++ else entries += entry
            rows++
            true
        }
        if (reachedEnd && position != null) {
            positions += BlockPostings(entries.firstOrNull()?.holder as? WorldBlock, entries, unreadable)
        }
        val end = settled
        if (reachedEnd || end == null) db.delete(metaCf, META_BLOCK_CURSOR) else db.put(metaCf, META_BLOCK_CURSOR, end)
        BlockPostingsPage(positions, reachedEnd)
    }

    private fun gapOf(entry: LedgerEntry): String? {
        val other = entry.counterparty
        if (!other.addressable) return null
        // A transaction reassembled through the index brings back every posting it holds and not just
        // this pair, so the half that cancels this row is looked for rather than assumed to be second.
        val half = transactionEntries(entry).firstOrNull { it.holder == other && it.qty == -entry.qty }
        val where = "${entry.cause} of ${entry.qty} at ${entry.holder}, transaction ${entry.txId}"
        if (half == null) return "$where: nothing at $other gives back the ${entry.qty}"
        return if (half.itemFormId == entry.itemFormId) null else "$where: the halves name different items"
    }

    /**
     * Owes a player's items to a rollback that could not reach them: they were offline. Written at once
     * and fsynced, because the rollback has already put the items back where they came from and the
     * only other record of the debt is in memory. `since`, when the rollback's window opened, lets the join
     * follow what the player no longer holds into where they put it; it trails the value, so a debt written
     * before it was kept reads as one with nothing to follow. `slots`, where something owed to the player
     * goes back to (a totem into the hand it was spent from), trails `since` the same way, which is then
     * written even when it is zero. An older build reads the value up to `since` and stops there.
     */
    fun owe(player: UUID, formId: Long, qty: Int, actor: UUID?, since: Long = 0, slots: List<Int> = emptyList()) {
        gate.reading({ error(LEDGER_CLOSED) }) {
            val key = ByteWriter(24).uuid(player).longBE(nextOwed.getAndIncrement()).toByteArray()
            val value = ByteWriter(34 + 5 * slots.size).varLong(formId).varInt(qty).byte(if (actor == null) 0 else 1)
            if (actor != null) value.uuid(actor)
            if (since > 0 || slots.isNotEmpty()) value.varLong(since)
            if (slots.isNotEmpty()) {
                value.varInt(slots.size)
                for (slot in slots) value.varInt(slot)
            }
            db.put(confiscationsCf, syncWriteOptions, key, value.toByteArray())
        }
    }

    fun owedBy(player: UUID): List<OwedItem> = gate.reading({ emptyList() }) {
        val prefix = ByteWriter(16).uuid(player).toByteArray()
        val found = ArrayList<OwedItem>()
        db.forEachUnder(confiscationsCf, prefix, reverse = false) { key, bytes ->
            val value = ByteReader(bytes)
            val formId = value.varLong()
            val qty = value.varInt()
            val actor = if (value.byte() == 1) value.uuid() else null
            val since = if (value.remaining > 0) value.varLong() else 0
            val slots = if (value.remaining > 0) List(value.varInt()) { value.varInt() } else emptyList()
            found += OwedItem(key, formId, qty, actor, since, slots)
            true
        }
        found
    }

    fun forgive(owed: List<OwedItem>) {
        if (owed.isEmpty()) return
        gate.reading({}) { writeSynced { batch -> for (item in owed) batch.delete(confiscationsCf, item.key) } }
    }

    // A shulker's loot table copies a handful of components onto the dropped item and the owner mark is
    // not among them, so a box loses its name every time it is broken. This remembers the name for as
    // long as the box stands, and hands it back at the break so the chain of custody survives the cycle.
    fun ownerAt(world: UUID, x: Int, y: Int, z: Int): UUID? = boxOwners[WorldBlock(world, x, y, z)]

    fun setOwnerAt(world: UUID, x: Int, y: Int, z: Int, owner: UUID) {
        val at = WorldBlock(world, x, y, z)
        boxOwners[at] = owner
        putNote(OWNERS, at, ByteWriter(16).uuid(owner).toByteArray())
    }

    fun clearOwnerAt(world: UUID, x: Int, y: Int, z: Int) {
        val at = WorldBlock(world, x, y, z)
        boxOwners.remove(at)
        putNote(OWNERS, at, null)
    }

    override fun formAt(at: WorldBlock): ByteArray? = note(FORMS, at)

    override fun setFormAt(at: WorldBlock, form: ByteArray) = putNote(FORMS, at, form)

    override fun clearFormAt(at: WorldBlock) = putNote(FORMS, at, null)

    override fun takeFormsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> = formsAt(positions).also { clearFormsAt(positions) }

    fun formsAt(positions: List<WorldBlock>): Map<WorldBlock, ByteArray> = gate.reading({ emptyMap() }) {
        if (positions.isEmpty()) return emptyMap()
        val forms = HashMap<WorldBlock, ByteArray>(positions.size)
        val unsettled = positions.filter { at ->
            val pending = pendingNotes[NoteKey(FORMS, at)] ?: return@filter true
            pending.value?.let { forms[at] = it }
            false
        }
        if (unsettled.isEmpty()) return forms
        val keys = unsettled.map(::blockKey)
        val values = db.multiGetAsList(List(keys.size) { placedFormsCf }, keys)
        unsettled.forEachIndexed { i, at -> values[i]?.let { forms[at] = it } }
        forms
    }

    fun clearFormsAt(positions: List<WorldBlock>) {
        for (at in positions) putNote(FORMS, at, null)
    }

    private fun note(family: Int, at: WorldBlock): ByteArray? {
        pendingNotes[NoteKey(family, at)]?.let { return it.value }
        return gate.reading({ null }) { db.get(familyOf(family), blockKey(at)) }
    }

    private fun putNote(family: Int, at: WorldBlock, value: ByteArray?) {
        if (gate.closed) return
        val write = NoteWrite(NoteKey(family, at), value)
        pendingNotes[write.key] = write
        // Never dropped: a note is one per placed container or form, far fewer than the rows, and one left
        // only on the overlay would be gone after a restart.
        progress.offer(noteQueue, write, 1, bounded = false)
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
        ByteWriter(16 + Zcode.SIZE).uuid(at.world).bytes(Zcode.encode(at.x, at.y, at.z)).toByteArray()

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
            val ns = RegistryNamespace.byId(key[0].toInt() and 0xFF)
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
            batch.put(registryCf, key, ByteWriter(5).varInt(row.id).toByteArray())
        }
        for (ns in rows.mapTo(HashSet()) { it.ns }) {
            batch.put(metaCf, registryCounterKey(ns), longBytes(registryCounters.getValue(ns)))
        }
    }

    private fun runWriter() = progress.run(
        db,
        stopping = { !running },
        // The transaction queue too: one queued between the writer's last poll and the stop is still to be written.
        idle = { noteQueue.isEmpty() && queue.isEmpty() },
        beforeEach = {
            val notes = heldNotes ?: ArrayList<NoteWrite>().also { noteQueue.drainTo(it) }
            if (notes.isNotEmpty()) {
                heldNotes = notes
                writeNotes(notes)
                heldNotes = null
                progress.written.addAndGet(notes.size.toLong())
            }
        },
    ) { batch ->
        writing.withLock { writeAll(batch) }
        transactionsWritten.addAndGet(batch.size.toLong())
    }

    // Stands in, in tests, for a disk that refuses the batch.
    @Volatile
    internal var beforeWrite: () -> Unit = {}

    // A transaction that fails to encode is rolled back out of the batch and logged, so one bad row can't
    // silence the writer. A base that cannot write fails the whole batch instead, and the writer tries
    // it again as it was.
    private fun writeAll(transactions: List<List<Transfer>>) {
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
        var piece = ArrayList<Transfer>()
        var postings = 0
        for (transfer in transaction) {
            val count = listOf(transfer.from, transfer.to).count { it.addressable }
            if (postings + count > EntryCodec.MAX_ORDINAL + 1) {
                pieces += piece
                piece = ArrayList()
                postings = 0
            }
            piece += transfer
            postings += count
        }
        pieces += piece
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
            while (iter.isValid && ByteReader(iter.key()).longBE() >= 0) {
                val key = unpackKeys(iter.value()).firstOrNull()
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
        for (transfer in transaction) {
            val itemFormId = forms.idOf(transfer.form)
            val postings = listOf(
                entryOf(transfer, transfer.from, transfer.to, -transfer.qty, itemFormId, txId),
                entryOf(transfer, transfer.to, transfer.from, transfer.qty, itemFormId, txId),
            )
            for (posting in postings) {
                if (!posting.holder.addressable) continue
                val entry = posting.copy(ordinal = keys.size)
                val key = EntryCodec.key(entry.holder, entry.timestamp, txId, entry.ordinal, registries)
                batch.put(entriesCf, key, EntryCodec.value(entry, registries))
                chunkKey(key)?.let { batch.put(byChunkCf, it, NOTHING) }
                spotKey(key, entry, registries)?.let { batch.put(byChunkCf, it, key) }
                actorKey(key, entry, registries)?.let { batch.put(byActorCf, it, NOTHING) }
                keys += key
            }
        }
        // The two halves of a plain movement name each other and sit at ordinals 0 and 1, so the
        // second is a point read away and an index row would be a second write for nothing. Anything
        // larger — a break that drops several stacks at once, both sides of a mutation facing the
        // Void — has no such handle on its remaining postings and could not be reassembled at all.
        if (transaction.size > 1) batch.put(txCf, longBytes(txId), packKeys(keys))
        // In the batch that gives them back, so a crash cannot leave the items returned and the
        // postings still waiting to be returned a second time.
        for (transfer in transaction) {
            for (ref in transfer.reverts) batch.put(compensatedCf, refKey(ref), longBytes(txId))
        }
    }

    private fun refKey(ref: PostingRef): ByteArray = ByteWriter(9).longBE(ref.txId).byte(ref.ordinal).toByteArray()

    /**
     * Which of these postings a rollback has already given back, each with the transaction that gave
     * it back. A giving back can be given back in turn — a rollback undone by rolling back its own rows
     * — and then the posting is owed again, so the chain is followed to its end: an odd number of links
     * is given back, an even one is not. A compensating transaction counts as undone when any of its
     * postings was given back.
     */
    fun compensated(refs: Collection<PostingRef>): Map<PostingRef, Long> = gate.reading({ emptyMap() }) {
        if (refs.isEmpty()) return emptyMap()
        val asked = refs.toList()
        val by = db.multiGetAsList(List(asked.size) { compensatedCf }, asked.map(::refKey))
        val given = HashMap<PostingRef, Long>()
        db.newIterator(compensatedCf).use { iter ->
            asked.forEachIndexed { index, ref ->
                val first = by[index]?.let { ByteReader(it).longBE() } ?: return@forEachIndexed
                var giver = first
                var givenBack = true
                var ended = false
                for (step in 0 until MAX_UNDO_DEPTH) {
                    val prefix = longBytes(giver)
                    iter.seek(prefix)
                    // A chain cut short by an error flips the parity of everything after it.
                    if (!iter.isValid) iter.status()
                    val key = if (iter.isValid) iter.key() else null
                    if (key == null || !key.startsWith(prefix)) {
                        ended = true
                        break
                    }
                    giver = ByteReader(iter.value()).longBE()
                    givenBack = !givenBack
                }
                if (givenBack || !ended) given[ref] = first
            }
        }
        given
    }

    private fun packKeys(keys: List<ByteArray>): ByteArray {
        val w = ByteWriter(keys.sumOf { it.size + 2 } + 2)
        w.varInt(keys.size)
        for (key in keys) w.varInt(key.size).bytes(key)
        return w.toByteArray()
    }

    private fun unpackKeys(packed: ByteArray): List<ByteArray> {
        val r = ByteReader(packed)
        return List(r.varInt()) { r.bytes(r.varInt()) }
    }

    private fun entryOf(transfer: Transfer, holder: Holder, counterparty: Holder, qty: Int, itemFormId: Long, txId: Long) = LedgerEntry(
        holder = holder,
        timestamp = transfer.timestamp,
        txId = txId,
        kind = transfer.kind,
        cause = transfer.cause,
        confidence = transfer.confidence,
        counterparty = counterparty,
        itemFormId = itemFormId,
        qty = qty,
        damage = transfer.damage,
        actor = transfer.actor,
        // The one place every write passes: a y the position code cannot hold (a player flung far above the
        // build limit) would make the value and the index key throw and the movement be lost.
        spot = transfer.spot?.takeIf { it.y in Zcode.MIN_Y..Zcode.MAX_Y },
    )

    private inline fun forEachUnder(
        prefix: ByteArray,
        reverse: Boolean,
        from: ByteArray? = null,
        action: (ByteArray, ByteArray) -> Boolean,
    ) = db.forEachUnder(entriesCf, prefix, reverse, from, action)

    private fun scan(
        prefix: ByteArray,
        fromTs: Long,
        toTs: Long,
        reverse: Boolean,
        limit: Int,
        keep: (LedgerEntry) -> Boolean = { true },
        steps: Int = Int.MAX_VALUE,
    ): EntryPage {
        val found = ArrayList<LedgerEntry>()
        if (limit <= 0) return EntryPage(found, false)
        // A holder's keys run straight on into the time, so its walk starts at the window and stops where it
        // ends: the rows outside it would otherwise use up `steps` before the window is reached.
        val from = seekKey(prefix, if (reverse) toTs else fromTs, reverse)
        var unreadable = 0
        var walked = 0
        // One row past the limit is what separates a scan that ended from one that was cut off, and
        // it costs a single decode. Guessing from the size instead is wrong both ways: a range that
        // ends exactly on the limit reads as cut off, and rows dropped by the time window read as
        // room to spare.
        forEachUnder(prefix, reverse, from) { key, value ->
            if (timeAt(key, prefix.size).let { if (reverse) it < fromTs else it > toTs }) return@forEachUnder false
            if (walked++ >= steps) return@forEachUnder false
            val entry = EntryCodec.decodeOrNull(key, value, registries)
            // A row that does not decode cannot say when it was written, so it counts whatever the window.
            if (entry == null) unreadable++ else if (entry.timestamp in fromTs..toTs && keep(entry)) found += entry
            found.size <= limit
        }
        return EntryPage(found.take(limit), found.size <= limit && walked <= steps, unreadable)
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
            idByValue[key]?.let { return it }
            synchronized(this) {
                idByValue[key]?.let { return it }
                val id = nextId++
                stage {
                    it.put(cf, longBytes(id), value)
                    it.put(metaCf, counterKey, longBytes(nextId))
                }
                remember(id, value)
                minted.get()?.add(id)
                return id
            }
        }

        fun valueOf(id: Long): ByteArray? = valueById[id]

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
