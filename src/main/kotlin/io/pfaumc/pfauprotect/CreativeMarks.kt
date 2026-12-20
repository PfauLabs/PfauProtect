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

/**
 * The blocks a restricted creative player put down, in the chunk's PDC. Every call runs on the region thread of
 * the chunk and never touches RocksDB.
 */
object CreativeMarks {
    private val key = NamespacedKey("pfauprotect", "creative")

    private fun read(chunk: Chunk): IntArray = chunk.persistentDataContainer.get(key, PersistentDataType.INTEGER_ARRAY) ?: IntArray(0)

    private fun write(chunk: Chunk, marks: IntArray) {
        val data = chunk.persistentDataContainer
        if (marks.isEmpty()) data.remove(key) else data.set(key, PersistentDataType.INTEGER_ARRAY, marks)
    }

    private fun packed(block: Block) = packMark(block.x, block.y, block.z, block.world.minHeight)

    /** A mark counts only while something stands there that is not air or a liquid; a stale one is cleared when met. */
    fun marked(block: Block): Boolean {
        val chunk = block.chunk
        val marks = read(chunk)
        val at = packed(block)
        // Kept sorted: a chunk built full in creative holds tens of thousands, and a blast asks about hundreds.
        // ponytail: every read still copies the array out of the PDC; a per-chunk cache if blasts on big builds lag.
        if (marks.binarySearch(at) < 0) return false
        val standing = !block.type.isAir && !block.isLiquid
        if (!standing) unmark(block)
        return standing
    }

    fun mark(block: Block) {
        val chunk = block.chunk
        val marks = read(chunk)
        val at = packed(block)
        val i = marks.binarySearch(at)
        if (i < 0) write(chunk, marks.copyOfRange(0, -i - 1) + at + marks.copyOfRange(-i - 1, marks.size))
    }

    fun unmark(block: Block) {
        val chunk = block.chunk
        val marks = read(chunk)
        val i = marks.binarySearch(packed(block))
        if (i >= 0) write(chunk, marks.copyOfRange(0, i) + marks.copyOfRange(i + 1, marks.size))
    }

    /** Whether the block, or the other half it stands with, is marked. */
    fun involved(block: Block, partner: Block?): Boolean = marked(block) || partner != null && marked(partner)
}
