package io.pfaumc.pfauprotect

import org.bukkit.Chunk
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.persistence.PersistentDataType

private const val LOCAL_BITS = 4
private const val LOCAL_MASK = 15
private const val Y_SHIFT = 8

/** A position inside its chunk as one int: x in 4 bits, z in the next 4, the height above the world's floor above them. */
internal fun packMark(x: Int, y: Int, z: Int, minHeight: Int): Int =
    ((y - minHeight) shl Y_SHIFT) or ((z and LOCAL_MASK) shl LOCAL_BITS) or (x and LOCAL_MASK)

/**
 * What of a break's drops is left once the block's own are taken out: for each dropped stack the amount to keep
 * (0 removes it). Only what the container held is kept, matched by type and summed, so a chest holding 2 chests
 * that drops 3 keeps 2: the block's own item, and any loot roll on top of it, is not in the contents.
 */
internal fun <T> keptAmounts(dropped: List<Pair<T, Int>>, contents: List<Pair<T, Int>>): List<Int> {
    val budget = HashMap<T, Int>()
    for ((type, amount) in contents) budget.merge(type, amount, Int::plus)
    return dropped.map { (type, amount) ->
        val taken = minOf(amount, budget[type] ?: 0)
        if (taken > 0) budget.merge(type, -taken, Int::plus)
        taken
    }
}

private const val TRIPLE = 3
private const val DAY_MILLIS = 86_400_000L

/**
 * Whether the position was marked at any moment of `[start, end]`, a mark that opened or closed in the very
 * millisecond of the row asked about included. A rollback opens its own marks a millisecond after its rows, so
 * undoing it does not see them.
 */
internal fun Marks.markedDuring(pos: Int, start: Long, end: Long): Boolean {
    val i = at.binarySearch(pos)
    if (i >= 0 && from[i] <= end) return true
    return (history.indices step TRIPLE).any { history[it] == pos.toLong() && history[it + 1] <= end && start <= history[it + 2] }
}

/** The history without the intervals that closed before `cutoff`; 0 or less keeps everything. */
internal fun prunedHistory(history: LongArray, cutoff: Long): LongArray {
    if (cutoff <= 0) return history
    val kept = (history.indices step TRIPLE).filter { history[it + 2] >= cutoff }
    if (kept.size * TRIPLE == history.size) return history
    return LongArray(kept.size * TRIPLE) { history[kept[it / TRIPLE] + it % TRIPLE] }
}

/** The chunk's marks: sorted packed positions, the time each was set (same index), and the closed intervals. */
internal class Marks(val at: IntArray, val from: LongArray, val history: LongArray)

/**
 * The blocks a restricted creative player put down, in the chunk's PDC. Every call runs on the region thread of
 * the chunk and never touches RocksDB.
 *
 * Storage: current marks are a sorted INTEGER_ARRAY (`creative`) with a parallel LONG_ARRAY of set times
 * (`creative_from`), so the hot lookups stay a binary search; marks that ended go to `creative_history` as
 * triples (position, from, until) and are pruned after `creative.marks.history-days`. A rollback asks
 * [markedDuring] for what the position was before a row, instead of guessing it from the journal.
 */
object CreativeMarks {
    private val key = NamespacedKey("pfauprotect", "creative")
    private val fromKey = NamespacedKey("pfauprotect", "creative_from")
    private val historyKey = NamespacedKey("pfauprotect", "creative_history")

    private fun read(chunk: Chunk): Marks {
        val data = chunk.persistentDataContainer
        val at = data.get(key, PersistentDataType.INTEGER_ARRAY) ?: IntArray(0)
        val from = data.get(fromKey, PersistentDataType.LONG_ARRAY) ?: LongArray(0)
        return Marks(
            at,
            if (from.size == at.size) from else from.copyOf(at.size),
            data.get(historyKey, PersistentDataType.LONG_ARRAY) ?: LongArray(0),
        )
    }

    private fun write(chunk: Chunk, marks: Marks, now: Long) {
        val data = chunk.persistentDataContainer
        val days = Settings.marksHistoryDays
        val history = prunedHistory(marks.history, if (days > 0) now - days * DAY_MILLIS else 0)
        if (marks.at.isEmpty()) {
            data.remove(key)
            data.remove(fromKey)
        } else {
            data.set(key, PersistentDataType.INTEGER_ARRAY, marks.at)
            data.set(fromKey, PersistentDataType.LONG_ARRAY, marks.from)
        }
        if (history.isEmpty()) data.remove(historyKey) else data.set(historyKey, PersistentDataType.LONG_ARRAY, history)
    }

    private fun packed(block: Block) = packMark(block.x, block.y, block.z, block.world.minHeight)

    /** A mark counts only while something stands there that is not air or a liquid; a stale one is cleared when met. */
    fun marked(block: Block): Boolean {
        // Kept sorted: a chunk built full in creative holds tens of thousands, and a blast asks about hundreds.
        // ponytail: every read still copies the array out of the PDC; a per-chunk cache if blasts on big builds lag.
        // Only the live positions: the history can grow without bound and only a rollback needs it.
        val at = block.chunk.persistentDataContainer.get(key, PersistentDataType.INTEGER_ARRAY) ?: return false
        if (at.binarySearch(packed(block)) < 0) return false
        val standing = !block.type.isAir && !block.isLiquid
        if (!standing) unmark(block)
        return standing
    }

    /** Whether the position was marked at any moment of `[start, end]` (millis), however it stands now. */
    fun markedDuring(block: Block, start: Long, end: Long): Boolean {
        return read(block.chunk).markedDuring(packed(block), start, end)
    }

    // `now` is the moment the change counts from; a rollback passes the timestamp its own rows get, so undoing it asks
    // about the same millisecond the marks moved at.
    fun mark(block: Block, now: Long = System.currentTimeMillis()) {
        val chunk = block.chunk
        val marks = read(chunk)
        val at = packed(block)
        val i = marks.at.binarySearch(at)
        if (i >= 0) return
        val p = -i - 1
        write(
            chunk,
            Marks(
                marks.at.copyOfRange(0, p) + at + marks.at.copyOfRange(p, marks.at.size),
                marks.from.copyOfRange(0, p) + now + marks.from.copyOfRange(p, marks.from.size),
                marks.history,
            ),
            now,
        )
    }

    fun unmark(block: Block, now: Long = System.currentTimeMillis()) {
        val chunk = block.chunk
        val marks = read(chunk)
        val at = packed(block)
        val i = marks.at.binarySearch(at)
        if (i < 0) return
        // Kept even when it opened and closed in one millisecond: the journal's rows of that millisecond need it.
        val closed = longArrayOf(at.toLong(), marks.from[i], maxOf(now, marks.from[i]))
        write(
            chunk,
            Marks(
                marks.at.copyOfRange(0, i) + marks.at.copyOfRange(i + 1, marks.at.size),
                marks.from.copyOfRange(0, i) + marks.from.copyOfRange(i + 1, marks.from.size),
                marks.history + closed,
            ),
            now,
        )
    }

    /** Whether the block, or the other half it stands with, is marked. */
    fun involved(block: Block, partner: Block?): Boolean = marked(block) || partner != null && marked(partner)
}
