package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.LOGGER
import io.pfaumc.pfauprotect.storage.RocksItemLog
import net.minecraft.commands.arguments.blocks.BlockStateParser
import net.minecraft.core.HolderLookup
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.state.BlockState
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.LongAdder
import java.util.logging.Level

/** What became of the rows an import read, by what was done with them or why not. */
class ImportCounts {
    private val counts = ConcurrentSkipListMap<String, LongAdder>()

    fun add(what: String, n: Long = 1) {
        if (n != 0L) counts.computeIfAbsent(what) { LongAdder() }.add(n)
    }

    operator fun get(what: String): Long = counts[what]?.sum() ?: 0

    fun sumOf(vararg what: String): Long = what.sumOf { get(it) }

    override fun toString() = counts.entries.joinToString(", ") { "${it.key} ${it.value.sum()}" }
}

/** Where the imported rows go: the item ledger, the chat log, and the block log of a world by CoreProtect's name for it. */
class ImportJournals(
    val ledger: RocksItemLog,
    val chat: ChatLog,
    val worldOf: (String) -> UUID?,
    val logOf: (UUID) -> BlockLog?,
)

/** What the running game lends the import: the registries, the item codec and the reader of a row's item meta. */
class ImportGame(
    val registries: HolderLookup.Provider,
    val codec: ItemFormCodec,
    // What a container row's metadata adds to the bare item: a server's Bukkit reads it, a test has none.
    val meta: (ByteArray, ItemStack) -> ItemStack = { _, stack -> stack },
)

/** What holds the import back: the live journal's backlog, and the room left on the disk. */
class ImportPace(
    val busy: () -> Boolean = { false },
    val freeBytes: () -> Long = { Long.MAX_VALUE },
)

/**
 * Brings a CoreProtect database's history over, as rows of their own causes (`BLK_CP_*`, `CP_*`, the `CP_` chat
 * kinds), up to [until]: everything older than this plugin's own journal, so no row is here twice. Blocks a player or
 * CoreProtect's `#tnt`-like agents changed, kills, sign texts, a player's deposits and withdrawals, chat, commands,
 * joins and quits; what the world does by itself (`#water`, `#vine`, `#decay` and the like), clicks, ender chests,
 * drops and pickups and what hoppers moved are left where they are.
 *
 * Every row is numbered from where it came from, below every number the writers hand out, so a run stopped and run
 * again writes the same keys with the same rows (a page of signs cut short by a restart stores their text a second
 * time), and the marks it leaves in the ledger let it go on from where it got to. Runs on a thread of its own and
 * never on a region's; [ImportPace.busy] holds it back while the live journal has work waiting, and too little room
 * on the disk ([ImportPace.freeBytes]) stops it, since a full disk stops the live journal too.
 */
class CoreProtectImport(
    private val file: Path,
    private val copy: Boolean,
    val until: Long,
    private val journals: ImportJournals,
    private val game: ImportGame,
    private val pace: ImportPace = ImportPace(),
) {
    val counts = ImportCounts()

    @Volatile
    var table: String = ""
        private set

    @Volatile
    var at: Long = 0
        private set

    /** Null while it runs; then how it ended. */
    @Volatile
    var outcome: String? = null
        private set

    @Volatile
    private var stopping = false

    /** One table of the database: how its rows are read, and what becomes of a page of them. */
    private class Table<T : CpRow>(
        val name: String,
        val columns: String,
        val read: (RowReader) -> T,
        val write: (List<T>, Boolean) -> Long?,
    )

    private class Cursor(val mark: String, var after: Long) {
        var limit = PAGE
    }

    fun stop() {
        stopping = true
    }

    // The thread must end with an outcome whatever it died of: null reads as "running" for good.
    @Suppress("TooGenericExceptionCaught")
    fun run() {
        outcome = try {
            CoreProtectSource(file, copy).use { source ->
                importTables(openRun(source))
                if (stopping) "stopped" else "done"
            }
        } catch (failure: Throwable) {
            LOGGER.log(Level.SEVERE, "the CoreProtect import failed", failure)
            "failed: ${failure.message}"
        }
        LOGGER.info("CoreProtect import $outcome: $counts")
    }

    private fun openRun(source: CoreProtectSource): CoreProtectRun {
        val maps = CpMaps.read(source)
        // A world with no base here would see its rows passed over while the marks moved past them for good.
        val missing = maps.worlds.values.filter { name -> journals.worldOf(name)?.let(journals.logOf) == null }
        check(missing.isEmpty()) { "CoreProtect's worlds ${missing.joinToString()} are not loaded here" }
        // The marks belong to this database: another one starts from its own beginning. Its creation second is
        // the one thing of it that neither a backup nor `/co purge` changes; a copy of it that went on apart
        // shares it, and every row up to the copy too, so nothing in the file could tell those apart.
        // ponytail: two databases made in the same second pass as one; an operator's own stamp if that happens.
        val origin = checkNotNull(source.one("SELECT time FROM co_version ORDER BY rowid LIMIT 1", emptyList()) { it.getLong(1) }) {
            "co_version does not read, so this database cannot be told from another"
        }
        // Imported keys are numbered from the source's rowids, which a second database would repeat: one per journal.
        val before = journals.ledger.importMark(ORIGIN_MARK)
        check(before == 0L || before == origin) { "this journal already holds an import from another CoreProtect database" }
        if (before == 0L) journals.ledger.setImportMark(ORIGIN_MARK, origin)
        return CoreProtectRun(source, maps, origin, counts, journals, game)
    }

    private fun importTables(run: CoreProtectRun) {
        val signs = CoreProtectSigns(run)
        val blocks = CoreProtectBlocks(run, signs)
        val containers = CoreProtectContainers(run)
        val chats = CoreProtectChats(run)
        walk(run, Table("co_block", CpBlock.COLUMNS, ::CpBlock, blocks::write))
        walk(run, whole("co_sign", CpSign.COLUMNS, ::CpSign, signs::write))
        walk(run, whole("co_container", CpItem.COLUMNS, ::CpItem, containers::write))
        walk(run, whole("co_chat", CpMessage.COLUMNS, ::CpMessage, chats::chat))
        walk(run, whole("co_command", CpMessage.COLUMNS, ::CpMessage, chats::commands))
        walk(run, whole("co_session", CpSession.COLUMNS, ::CpSession, chats::sessions))
    }

    /** A table whose write takes every row it is given, so nothing is held back for the next page. */
    private fun <T : CpRow> whole(name: String, columns: String, read: (RowReader) -> T, write: (List<T>) -> Unit) =
        Table(name, columns, read) { rows, _ ->
            write(rows)
            null
        }

    /** Pages through a table from its mark on; the mark is the rowid up to which the writes took the rows. */
    private fun <T : CpRow> walk(run: CoreProtectRun, spec: Table<T>) {
        table = spec.name
        val mark = markOf(run.origin, spec.name)
        val cursor = Cursor(mark, journals.ledger.importMark(mark))
        var onward = true
        while (onward && readyForPage()) {
            at = cursor.after
            val page = run.source.page(spec.name, spec.columns, cursor.after, cursor.limit) { spec.read(RowReader(it)) }
            onward = if (page.rows.isEmpty()) stepOver(run, spec.name, page.broken, cursor) else takePage(spec, page, cursor)
        }
        at = cursor.after
    }

    /** Waits while the live journal has work; false once the import is to stop, a disk too full for the live journal included. */
    private fun readyForPage(): Boolean {
        if (!stopping && pace.freeBytes() < MIN_FREE_BYTES) {
            stopping = true
            LOGGER.severe("the CoreProtect import stopped: less than ${MIN_FREE_BYTES / GIB} GiB left on the disk")
        }
        while (!stopping && pace.busy()) Thread.sleep(BUSY_WAIT_MILLIS)
        return !stopping
    }

    /** An empty page is the table's end, or damage; true when the walk goes on past damage it stepped over. */
    private fun stepOver(run: CoreProtectRun, name: String, broken: Boolean, cursor: Cursor): Boolean {
        val next = if (broken) run.source.skipFrom(name, cursor.after) else null
        if (broken && next == null) {
            counts.add("$name stopped on damage")
            LOGGER.warning("CoreProtect import: $name does not read past row ${cursor.after}; the rest of it is not imported")
        }
        if (next != null) {
            // A row that reads by itself but not in a page is stepped over alone, or the walk would stand still.
            val past = maxOf(next, cursor.after + 1)
            counts.add("$name unreadable", past - cursor.after)
            LOGGER.warning("CoreProtect import: $name rows ${cursor.after + 1}..$past do not read and were skipped")
            cursor.after = past
            journals.ledger.setImportMark(cursor.mark, past)
        }
        return next != null
    }

    /** Writes what of the page is older than [until]; false once the table has ended. */
    private fun <T : CpRow> takePage(spec: Table<T>, page: CoreProtectSource.Page<T>, cursor: Cursor): Boolean {
        // The table ends at its first row past `until`, and the mark stops short of it: a later import with a later
        // `until` starts there, grouping the rows as this one would have. A row CoreProtect filed a moment late,
        // older than `until` but behind that first one, is left to such a later import.
        val end = page.rows.indexOfFirst { it.millis >= until }
        val ended = end >= 0
        val kept = if (ended) page.rows.subList(0, end) else page.rows
        val last = ended || page.broken || page.rows.size < cursor.limit
        val took = spec.write(kept, last)
        if (took == MORE) {
            cursor.limit *= 2
            return true
        }
        cursor.limit = PAGE
        // What the write held back is read again.
        cursor.after = when {
            took != null && took != kept.lastOrNull()?.rowid -> took
            ended -> page.rows[end].rowid - 1
            else -> page.rows.last().rowid
        }
        journals.ledger.setImportMark(cursor.mark, cursor.after)
        return !ended
    }

    companion object {
        private const val PAGE = 10_000
        private const val BUSY_WAIT_MILLIS = 500L
        private const val GIB = 1L shl 30
        private const val MIN_FREE_BYTES = 20 * GIB

        // The widths of an imported number (see [idOf]): bits of seconds and of rowid, where the seconds begin.
        private const val SECONDS_BITS = 31
        private const val ROWID_BITS = 30
        private const val SECONDS_SHIFT = 32

        private const val SEQUENCE_BITS = 28
        private const val SEQUENCE_MASK = (1L shl SEQUENCE_BITS) - 1

        internal const val ORIGIN_MARK = "coreprotect"

        // What a write answers when its page held only part of one event: read it again, larger.
        internal const val MORE = Long.MIN_VALUE

        /**
         * An imported event's or transaction's number: below zero, so below every number a writer hands out, and
         * growing with the time and then the rowid, so imported rows keep their order among themselves wherever the
         * number orders them. 31 bits of seconds (to 2038), the table's tag, 30 bits of rowid.
         */
        internal fun idOf(tag: Int, timeSeconds: Long, rowid: Long): Long {
            require(timeSeconds in 0 until (1L shl SECONDS_BITS) && rowid in 0 until (1L shl ROWID_BITS)) {
                "row $rowid at $timeSeconds has no number"
            }
            return Long.MIN_VALUE + (timeSeconds shl SECONDS_SHIFT) + (tag.toLong() shl ROWID_BITS) + rowid
        }

        // A chat line's sequence within its millisecond: positive, as the chat log keeps them, and one per source row.
        internal fun chatSequence(tag: Int, rowid: Long): Int = (tag shl SEQUENCE_BITS) or (rowid and SEQUENCE_MASK).toInt()

        // CoreProtect stamps its database with the time it made it, which tells one database from another.
        internal fun markOf(origin: Long, table: String) = "coreprotect:$origin:$table"

        internal fun parsed(state: String): BlockState? =
            runCatching { BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, state, false).blockState() }.getOrNull()

        /**
         * The state CoreProtect wrote as a material and its properties, written the way this journal writes one
         * (`BlockData.asString`). A property this game no longer has costs the properties, not the block:
         * [approximated] hears of it. Null for a block this game does not know.
         */
        internal fun blockStateOf(material: String, properties: List<String>, approximated: () -> Unit = {}): String? {
            val exact = if (properties.isEmpty()) parsed(material) else parsed("$material[${properties.joinToString(",")}]")
            val state = exact ?: parsed(material)?.also { approximated() } ?: return null
            return BlockStateParser.serialize(state)
        }
    }
}
