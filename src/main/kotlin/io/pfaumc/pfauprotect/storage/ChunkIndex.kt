package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.HolderType
import io.pfaumc.pfauprotect.storage.rocks.seekKey
import io.pfaumc.pfauprotect.storage.rocks.startsWith
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ReadOptions
import org.rocksdb.RocksDB
import org.rocksdb.RocksIterator
import java.util.Arrays
import java.util.PriorityQueue

internal fun timeAt(key: ByteArray, offset: Int): Long = ByteReader(key).also { it.bytes(offset) }.longBE()

/** A box of block positions, both ends included. */
data class Box(val minX: Int, val maxX: Int, val minY: Int, val maxY: Int, val minZ: Int, val maxZ: Int) {
    fun holds(x: Int, y: Int, z: Int) = x in minX..maxX && y in minY..maxY && z in minZ..maxZ

    /** The same square over the whole height. */
    fun column() = copy(minY = Int.MIN_VALUE, maxY = Int.MAX_VALUE)

    val positions: Long get() = (maxX.toLong() - minX + 1) * (maxY.toLong() - minY + 1) * (maxZ.toLong() - minZ + 1)
}

/** The newest rows a walk of a box found, newest first; not `complete` when it may have left some out. */
data class BoxPage<T>(val rows: List<T>, val complete: Boolean)

/**
 * The index entries and rows one lookup may step over in one plane, shared by every walk of it: a radius spans many
 * chunks, and a budget each would let one lookup run up thousands of steps. Those of one walk may be part [of] them: it takes no
 * more than its own, and leaves the rest to the others.
 */
class Steps(private var left: Int, private val of: Steps? = null) {
    var ranOut = false
        private set

    // For `/pp debug`: how much of the budget the walks took.
    var used = 0
        private set

    fun take(): Boolean {
        if (left <= 0 || of?.take() == false) {
            ranOut = true
        } else {
            left--
            used++
        }
        return !ranOut
    }
}

// The value of an index entry, whose key says everything.
internal val NOTHING = ByteArray(0)

// What every row key ends in after its position: the time, the event or transaction, the ordinal.
internal const val ROW_TAIL_SIZE = 8 + 8 + 1

/**
 * The chunk-time index both kinds of base keep beside their rows. A row key runs a head, the position as
 * `Zcode` writes it and the tail; turned round, it runs a scope, the chunk, the tail, a tag for which family
 * or holder type the row is in, and the rest of the position. Inside a chunk the rows then sort by time,
 * where the rows themselves sort by position first, and a radius reads the newest of a chunk without stepping
 * through the history of every position in it. The value is empty, except under [HolderType.SPOT_TAG]: that
 * entry stands for a posting of a player's, or of a command's on a pile or an entity, that has a spot instead of a
 * position of its own, and its value is the holder of that posting, whose key in the entries family is that and the tail
 * (the whole key in entries from before schema 10).
 */
internal object ChunkTime {
    private const val POSITION_REST = Zcode.SIZE - Zcode.CHUNK_PREFIX_SIZE

    fun key(scope: ByteArray, tag: Int, rowKey: ByteArray, headSize: Int): ByteArray {
        val chunkEnd = headSize + Zcode.CHUNK_PREFIX_SIZE
        val positionEnd = headSize + Zcode.SIZE
        return ByteWriter(scope.size + Zcode.SIZE + ROW_TAIL_SIZE + 1)
            .bytes(scope)
            .bytes(rowKey.copyOfRange(headSize, chunkEnd))
            .bytes(rowKey.copyOfRange(positionEnd, rowKey.size))
            .byte(tag)
            .bytes(rowKey.copyOfRange(chunkEnd, positionEnd))
            .toByteArray()
    }

    fun size(scopeSize: Int) = scopeSize + Zcode.SIZE + ROW_TAIL_SIZE + 1

    fun tag(index: ByteArray): Int = index[index.size - POSITION_REST - 1].toInt() and BYTE_MASK

    /** The time, transaction or event, and ordinal of the row an index entry stands for, as they end its key. */
    fun tail(index: ByteArray, scopeSize: Int): ByteArray =
        (scopeSize + Zcode.CHUNK_PREFIX_SIZE).let { index.copyOfRange(it, it + ROW_TAIL_SIZE) }

    /** The row key an index entry stands for, [head] in front of it. */
    fun rowKey(index: ByteArray, scopeSize: Int, head: ByteArray): ByteArray {
        val chunkEnd = scopeSize + Zcode.CHUNK_PREFIX_SIZE
        return ByteWriter(head.size + Zcode.SIZE + ROW_TAIL_SIZE)
            .bytes(head)
            .bytes(index.copyOfRange(scopeSize, chunkEnd))
            .bytes(index.copyOfRange(index.size - POSITION_REST, index.size))
            .bytes(index.copyOfRange(chunkEnd, chunkEnd + ROW_TAIL_SIZE))
            .toByteArray()
    }

    fun position(index: ByteArray, scopeSize: Int): IntArray = Zcode.decode(
        index.copyOfRange(scopeSize, scopeSize + Zcode.CHUNK_PREFIX_SIZE) + index.copyOfRange(index.size - POSITION_REST, index.size),
    )
}

// One chunk's walk back through the chunk-time index, standing on its newest entry not yet taken; a block log
// position's walk back through its rows is the same, under the position's prefix.
internal class ChunkWalk(val iter: RocksIterator, val prefix: ByteArray, val size: Int) {
    var key = ByteArray(0)

    // Onto the next entry of the chunk, skipping any of a size no index entry has; false when none is left.
    fun settle(): Boolean {
        while (iter.isValid) {
            val at = iter.key()
            val within = at.startsWith(prefix)
            if (!within || at.size == size) {
                if (within) key = at
                return within
            }
            iter.prev()
        }
        return false
    }
}

/** What a walk of [newestInBox] is after: the box under [scope], the window of time and the page, on a budget of [steps]. */
internal class BoxQuery(val scope: ByteArray, val box: Box, val window: LongRange, val wanted: Int, val steps: Steps)

/** How a walk of [newestInBox] reads an index entry's row, which rows it keeps and which of those take a place on the page. */
internal class BoxRows<T>(val read: (ByteArray) -> T?, val keep: (T) -> Boolean, val counts: (T) -> Boolean = { true })

/**
 * The newest rows of the window standing in the box that [BoxRows.keep] keeps, newest first, at most
 * [BoxQuery.wanted], by the chunk-time index in [index] under the query's scope. Every chunk the box touches is
 * walked back at once, the newest entry of them all taken each time, and a row is read only when its entry is in
 * the box: a chunk the box only grazes is read back no further in time than the rest, where on its own it would be
 * read back until it had a page of its own. Rows rank by the tail of their key, the time and then the event or
 * transaction and the ordinal, the order both planes read in. A row `keep` keeps but `counts` does not is handed
 * back without taking a place on the page. Each entry and each row read is one of the `steps`; `complete` when
 * nothing of the window is left unwalked.
 */
internal fun <T> RocksDB.newestInBox(index: ColumnFamilyHandle, query: BoxQuery, rows: BoxRows<T>): BoxPage<T> =
    ReadOptions().setTotalOrderSeek(true).use { options ->
        BoxWalk(query, rows).use { walk ->
            walk.open(this, index, options)
            // A walk that ran out of steps is cut short whatever its iterators say.
            val complete = if (walk.fill()) {
                val left = walk.leftOut()
                walk.checkStatus()
                !left
            } else {
                false
            }
            BoxPage(walk.kept, complete)
        }
    }

private class BoxWalk<T>(private val query: BoxQuery, private val rows: BoxRows<T>) : AutoCloseable {
    val kept = ArrayList<T>()
    private var counted = 0
    private val tail = query.scope.size + Zcode.CHUNK_PREFIX_SIZE
    private val walks = ArrayList<ChunkWalk>()
    private val heads = PriorityQueue<ChunkWalk> { a, b ->
        Arrays.compareUnsigned(b.key, tail, tail + ROW_TAIL_SIZE, a.key, tail, tail + ROW_TAIL_SIZE)
    }

    fun open(db: RocksDB, index: ColumnFamilyHandle, options: ReadOptions) {
        val box = query.box
        val chunks = ((box.minX shr 4)..(box.maxX shr 4)).flatMap { cx -> ((box.minZ shr 4)..(box.maxZ shr 4)).map { cz -> cx to cz } }
        // Added as each opens: one that fails to open must not strand the walks opened before it.
        for ((cx, cz) in chunks) {
            walks += ChunkWalk(db.newIterator(index, options), query.scope + Zcode.chunkPrefix(cx, cz), ChunkTime.size(query.scope.size))
        }
        for (walk in walks) {
            walk.iter.seekForPrev(seekKey(walk.prefix, query.window.last, reverse = true))
            if (walk.settle()) heads += walk
        }
    }

    // Takes the walk standing on the newest entry left anywhere. Null when there is none, or when that entry is
    // older than the window, and so is everything behind it.
    private fun next(): ChunkWalk? = heads.poll()?.takeIf { timeAt(it.key, tail) >= query.window.first }

    private fun advance(head: ChunkWalk) {
        head.iter.prev()
        if (head.settle()) heads += head
    }

    private fun inBox(head: ChunkWalk): Boolean {
        val (x, y, z) = ChunkTime.position(head.key, query.scope.size)
        return query.box.holds(x, y, z)
    }

    /** Until the page is full or the window is walked; false when the steps ran out first. */
    fun fill(): Boolean {
        var afforded = true
        while (afforded && counted < query.wanted) {
            val head = next() ?: break
            afforded = take(head)
        }
        return afforded
    }

    private fun take(head: ChunkWalk): Boolean {
        if (!query.steps.take()) return false
        if (inBox(head)) {
            if (!query.steps.take()) return false
            rows.read(head.key)?.takeIf(rows.keep)?.let {
                kept += it
                if (rows.counts(it)) counted++
            }
        }
        advance(head)
        return true
    }

    // A page that filled on the window's last entry in the box left nothing out either. The entries after it
    // may all stand outside the box, in the chunks it grazes, so they are walked to the next one inside it;
    // a walk that runs out of steps leaves it unknown, which reads as left.
    fun leftOut(): Boolean {
        if (counted < query.wanted) return false
        var head = next()
        while (head != null && !inBox(head) && query.steps.take()) {
            advance(head)
            head = next()
        }
        return head != null
    }

    // An I/O error ends a walk as its last entry does, and only the status tells them apart.
    fun checkStatus() = walks.forEach { it.iter.status() }

    override fun close() = walks.forEach { it.iter.close() }
}
