package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.idIndex
import io.pfaumc.pfauprotect.storage.rocks.BaseGate
import io.pfaumc.pfauprotect.storage.rocks.KEEP_LOG_FILES
import io.pfaumc.pfauprotect.storage.rocks.cleaningUpOnFailure
import io.pfaumc.pfauprotect.storage.rocks.closeWithHandles
import io.pfaumc.pfauprotect.storage.rocks.forEachRow
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ColumnFamilyOptions
import org.rocksdb.DBOptions
import org.rocksdb.RocksDB
import org.rocksdb.RocksDBException
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level

/**
 * What a player said, ran or did on the way in and out, and whom they hit: what an investigation reads beside
 * the planes. A build that has no name for a kind skips the line.
 */
enum class ChatKind(val id: Int) {
    // TOTEM is the hit a totem took instead of a death: the same fields as a hit. BOOK is a book written in or
    // signed, its `text` a [BookEdit]. CHAT_LOCAL and CHAT_GLOBAL are chat where it has the two halves; CHAT is
    // chat with no half known, as everything was before them.
    // The CP_ kinds are lines brought over from CoreProtect (`importer/`), kept apart so nobody takes them for ours.
    CHAT(id = 0),
    COMMAND(id = 1),
    JOIN(id = 2),
    QUIT(id = 3),
    HIT(id = 4),
    TOTEM(id = 5),
    BOOK(id = 6),
    CHAT_LOCAL(id = 7),
    CHAT_GLOBAL(id = 8),
    CP_CHAT(id = 9),
    CP_COMMAND(id = 10),
    CP_JOIN(id = 11),
    CP_QUIT(id = 12),
    ;

    val said: Boolean get() = this == CHAT || this == CHAT_LOCAL || this == CHAT_GLOBAL || this == CP_CHAT

    val struck: Boolean get() = this == HIT || this == TOTEM

    companion object {
        val byId = idIndex(entries) { it.id }
    }
}

/** Who was hit, how hard after armour, and whether the one striking was seen or worked out. */
data class Hit(val victim: UUID, val damage: Float, val confidence: Confidence)

/**
 * What one edit of a book changed, kept as a book line's `text`: the book's own mark (`#` and eight hex digits,
 * the same on every edit of it and on its copies), the title it was signed under if this edit signed it, and
 * each page that changed, as it was and as it became. The fields are split by two control characters taken out of
 * what was written, so `filter:` still finds the mark or a word of a page in the text.
 */
data class BookEdit(val book: String, val title: String?, val pages: List<Page>) {
    data class Page(val number: Int, val before: String, val after: String)

    // A page is whatever the client sent, so the two separators are taken out of it: a page holding them would
    // otherwise read back as pages nobody wrote.
    fun text(): String = "$book$FIELD${clean(title.orEmpty())}" +
        pages.joinToString("") { "$PAGE${it.number}$FIELD${clean(it.before)}$FIELD${clean(it.after)}" }

    companion object {
        private const val FIELD = '\u001F'
        private const val PAGE = '\u001E'

        private fun clean(text: String) = text.replace(FIELD, '\uFFFD').replace(PAGE, '\uFFFD')

        fun of(text: String): BookEdit? = runCatching {
            val parts = text.split(PAGE)
            val head = parts.first().split(FIELD, limit = 2)
            val pages = parts.drop(1).map { page ->
                val (number, before, after) = page.split(FIELD, limit = 3)
                Page(number.toInt(), before, after)
            }
            BookEdit(head[0], head.getOrNull(1)?.takeIf { it.isNotEmpty() }, pages)
        }.getOrNull()

        /** The pages that differ between two versions of a book, counted from one; a page added or taken away is one of them. */
        fun changed(before: List<String>, after: List<String>): List<Page> = (0 until maxOf(before.size, after.size)).mapNotNull { i ->
            val was = before.getOrElse(i) { "" }
            val now = after.getOrElse(i) { "" }
            if (was == now) null else Page(i + 1, was, now)
        }
    }
}

// A hit's `text` is what struck: the item in the hand, empty for a bare one, or the arrow, the dog, the TNT.
data class ChatLine(
    val timestamp: Long,
    val kind: ChatKind,
    val player: UUID,
    val text: String,
    val world: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val z: Int = 0,
    val hit: Hit? = null,
)

/**
 * The numbers a line has for a player or a world, in the chat's own base and not the ledger's: a ledger begun anew hands
 * its numbers out again, and every line kept beside it would then name somebody else. A name is its bytes, a UUID's or a
 * world's, and two of the same bytes share a number, as the field it stands in says which it is.
 */
private class ChatNames(private val db: RocksDB, private val cf: ColumnFamilyHandle) {
    private val numbers = ConcurrentHashMap<FormKey, Int>()
    private val names = ConcurrentHashMap<Int, ByteArray>()
    private var next = 0

    init {
        db.forEachRow(cf) { name, number -> remember(name, ByteReader(number).varInt()) }
    }

    fun numberOf(player: UUID): Int = numberOf(ByteWriter(UUID_SIZE).uuid(player).toByteArray())

    fun numberOf(world: String): Int = numberOf(world.toByteArray(Charsets.UTF_8))

    fun player(number: Int): UUID = ByteReader(named(number)).uuid()

    fun world(number: Int): String = named(number).toString(Charsets.UTF_8)

    private fun named(number: Int): ByteArray = requireNotNull(names[number]) { "no name has the number $number" }

    // Written before the line that cites it, so the log of writes has it first and a crash cannot keep only the line.
    // An import mints on a thread of its own beside the writer's.
    private fun numberOf(name: ByteArray): Int = numbers[FormKey(name)] ?: synchronized(this) {
        numbers[FormKey(name)] ?: next.also { number ->
            db.put(cf, name, ByteWriter(VAR_INT_SIZE).varInt(number).toByteArray())
            remember(name, number)
        }
    }

    private fun remember(name: ByteArray, number: Int) {
        names[number] = name
        numbers[FormKey(name)] = number
        next = maxOf(next, number + 1)
    }
}

/**
 * A base of its own beside the ledger, so the ledger's families stay as they are. Keyed by time, then a
 * sequence that keeps two lines of one millisecond apart; no address is kept of anyone, only who and where
 * in the world. Written by one thread of its own, read from any.
 */
class ChatLog(dir: Path) : AutoCloseable {
    private val options = DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true).setKeepLogFileNum(KEEP_LOG_FILES)
    private val familyOptions = ColumnFamilyOptions()
    private val families = ArrayList<ColumnFamilyHandle>()
    private val db: RocksDB
    private val names: ChatNames
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "pfauprotect-chat-writer").apply { isDaemon = true } }

    // Starts at an arbitrary point, which makes it unlikely that a restart within one millisecond reuses the
    // numbers a line of that millisecond already has. Kept positive: the read seeks below Int.MAX_VALUE.
    private val sequence = AtomicInteger((System.nanoTime() and 0x3FFF_FFFF).toInt())

    // A lookup reads from the async scheduler and the writer may be mid-put when the plugin is disabled;
    // RocksDB must not be closed under either, and a freed handle in RocksJava is a crash, not an error.
    private val gate = BaseGate()

    init {
        RocksDB.loadLibrary()
        db = cleaningUpOnFailure(::closeOptions) {
            Files.createDirectories(dir)
            val described = listOf(RocksDB.DEFAULT_COLUMN_FAMILY, NAMES_CF).map { ColumnFamilyDescriptor(it, familyOptions) }
            RocksDB.open(options, dir.toAbsolutePath().toString(), described, families)
        }
        names = cleaningUpOnFailure(::closeBase) { ChatNames(db, families.last()) }
    }

    fun submit(line: ChatLine) {
        val key = keyOf(line.timestamp, sequence.getAndIncrement())
        // Silent once the writer is shut down: a line that arrives after close has nowhere to go.
        runCatching {
            writer.execute {
                try {
                    gate.reading({}) { db.put(key, encode(line)) }
                } catch (failure: RocksDBException) {
                    // Neither the line nor the player: what was said stays out of the log file.
                    LOGGER.log(Level.WARNING, "a chat line could not be written", failure)
                }
            }
        }
    }

    /**
     * Lines brought over from another log, each with its own sequence: the import picks it from where the line
     * came from, so writing the same lines again lands on the same keys instead of beside them. Written at once,
     * not through the writer, and only for times older than anything this log has seen.
     */
    fun importLines(lines: List<Pair<ChatLine, Int>>) = gate.reading({ error("the chat log is closed") }) {
        WriteBatch().use { batch ->
            for ((line, seq) in lines) {
                require(seq >= 0) { "a sequence is kept positive" }
                batch.put(keyOf(line.timestamp, seq), encode(line))
            }
            // Synced, as the mark that says how far an import got is.
            WriteOptions().setSync(true).use { db.write(it, batch) }
        }
    }

    /** Lines from `fromTs` to `toTs`, newest first, those the filter keeps, at most `limit`. */
    fun read(fromTs: Long, toTs: Long, limit: Int, keeps: (ChatLine) -> Boolean): List<ChatLine> = gate.reading({ emptyList() }) {
        val out = ArrayList<ChatLine>()
        db.newIterator().use { iter ->
            iter.seekForPrev(keyOf(toTs, Int.MAX_VALUE))
            while (iter.isValid && out.size < limit) {
                val ts = ByteReader(iter.key()).longBE()
                if (ts < fromTs) break
                decode(ts, iter.value())?.takeIf(keeps)?.let(out::add)
                iter.prev()
            }
            iter.status()
        }
        out
    }

    /**
     * Deletes every line older than [cutoff] and says how many there were; [dryRun] only counts them. No other
     * line hangs on one, so unlike the planes nothing is kept back but the names, as the ledger keeps its own:
     * a number given up would be handed out again.
     */
    fun purgeBefore(cutoff: Long, dryRun: Boolean): Long = gate.reading({ 0 }) {
        // Sequences are kept positive, so the first key of the cutoff's millisecond is at sequence zero.
        val end = keyOf(cutoff, 0)
        var lines = 0L
        db.newIterator().use { iter ->
            iter.seekToFirst()
            while (iter.isValid && ByteReader(iter.key()).longBE() < cutoff) {
                lines++
                iter.next()
            }
            iter.status()
        }
        if (!dryRun && lines > 0) {
            db.deleteRange(ByteArray(0), end)
            db.compactRange(ByteArray(0), end)
        }
        lines
    }

    // The lines already queued get their chance to be written. A line the writer took up just as the wait
    // ran out finds the base closed and is dropped, rather than reaching a freed handle.
    override fun close() {
        writer.shutdown()
        if (!writer.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
            LOGGER.log(Level.WARNING, "the chat log closed with ${writer.shutdownNow().size} lines unwritten")
        }
        gate.close(db, "the chat log", ::closeBase)
    }

    private fun closeBase() {
        db.closeWithHandles(families)
        closeOptions()
    }

    private fun closeOptions() {
        options.close()
        familyOptions.close()
    }

    private fun keyOf(ts: Long, seq: Int): ByteArray = ByteWriter(KEY_SIZE).longBE(ts).intBE(seq).toByteArray()

    // A hit's own fields sit between the place and the text.
    private fun encode(line: ChatLine): ByteArray {
        val text = line.text.toByteArray(Charsets.UTF_8)
        val out = ByteWriter(FIELDS_SIZE + text.size)
            .byte(VERSION).byte(line.kind.id)
            .varInt(names.numberOf(line.player)).varInt(names.numberOf(line.world))
            .zigZagInt(line.x).zigZagInt(line.y).zigZagInt(line.z)
        if (line.kind.struck) {
            val hit = requireNotNull(line.hit) { "a hit line without its hit" }
            out.varInt(names.numberOf(hit.victim)).intBE(hit.damage.toRawBits()).byte(hit.confidence.id)
        }
        return out.bytes(text).toByteArray()
    }

    private fun decode(ts: Long, value: ByteArray): ChatLine? = runCatching {
        val b = ByteReader(value)
        val version = b.byte()
        if (version != VERSION && version != SPELLED_VERSION) return null
        val spelled = version == SPELLED_VERSION
        fun player() = if (spelled) b.uuid() else names.player(b.varInt())
        fun coordinate() = if (spelled) b.intBE() else b.zigZagInt()

        val kind = ChatKind.byId(b.byte()) ?: return null
        val player = player()
        val world = if (spelled) b.bytes(b.intBE()).toString(Charsets.UTF_8) else names.world(b.varInt())
        val x = coordinate()
        val y = coordinate()
        val z = coordinate()
        val hit = if (kind.struck) {
            Hit(player(), Float.fromBits(b.intBE()), Confidence.byId(b.byte()) ?: return null)
        } else {
            null
        }
        val text = b.bytes(b.remaining).toString(Charsets.UTF_8)
        ChatLine(ts, kind, player, text, world, x, y, z, hit)
    }.getOrNull()

    private companion object {
        // Lines of version 0 spell out the players and the world, and are never rewritten.
        const val SPELLED_VERSION = 0
        const val VERSION = 1
        val NAMES_CF = "names".toByteArray()
        const val KEY_SIZE = Long.SIZE_BYTES + Int.SIZE_BYTES
        const val FIELDS_SIZE = 32
        const val CLOSE_WAIT_SECONDS = 10L
    }
}
