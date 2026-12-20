package io.pfaumc.pfauprotect

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CreativeMarksTest {
    // The encoding read back: chunk-local x, world y, chunk-local z.
    private fun unpackMark(packed: Int, minHeight: Int) = Triple(packed and 15, (packed ushr 8) + minHeight, (packed shr 4) and 15)

    @Test
    fun `a packed position comes back from the chunk corners and the height range`() {
        for (minHeight in listOf(-64, 0)) {
            for (x in listOf(-16, -1, 0, 15, 31)) {
                for (z in listOf(-16, -1, 0, 15, 31)) {
                    for (y in listOf(minHeight, 0, 63, minHeight + 383)) {
                        val (lx, py, lz) = unpackMark(packMark(x, y, z, minHeight), minHeight)
                        assertEquals(Triple(x and 15, y, z and 15), Triple(lx, py, lz), "$x $y $z over $minHeight")
                    }
                }
            }
        }
    }

    @Test
    fun `positions that differ in one coordinate pack differently`() {
        val packed = setOf(packMark(0, -64, 0, -64), packMark(1, -64, 0, -64), packMark(0, -64, 1, -64), packMark(0, -63, 0, -64))
        assertEquals(4, packed.size)
    }

    @Test
    fun `a container keeps only what it held and its own item goes`() {
        // A chest holding 2 chests and 5 dirt drops itself with them.
        assertEquals(listOf(2, 5), keptAmounts(listOf("chest" to 3, "dirt" to 5), listOf("chest" to 2, "dirt" to 5)))
    }

    @Test
    fun `the contents are spread over the stacks of one type`() {
        assertEquals(listOf(1, 1, 0), keptAmounts(listOf("door" to 1, "door" to 3, "door" to 1), listOf("door" to 2)))
    }

    @Test
    fun `no contents removes every drop`() {
        assertEquals(listOf(0, 0), keptAmounts(listOf("dirt" to 2, "sand" to 4), emptyList()))
    }

    private val none = IntArray(0)
    private val noTimes = LongArray(0)

    @Test
    fun `a closed interval holds its start and not its end`() {
        val history = longArrayOf(7, 100, 200)
        assertFalse(wasMarked(7, 99, none, noTimes, history))
        assertTrue(wasMarked(7, 100, none, noTimes, history))
        assertTrue(wasMarked(7, 199, none, noTimes, history))
        assertFalse(wasMarked(7, 200, none, noTimes, history))
        assertFalse(wasMarked(8, 150, none, noTimes, history))
    }

    @Test
    fun `a current mark counts from its own start on`() {
        val marks = intArrayOf(3, 7)
        val from = longArrayOf(50, 300)
        assertTrue(wasMarked(7, 300, marks, from, noTimes))
        assertFalse(wasMarked(7, 299, marks, from, noTimes))
        assertTrue(wasMarked(3, 1_000, marks, from, noTimes))
    }

    @Test
    fun `a position marked again keeps the older interval apart from the new one`() {
        val history = longArrayOf(7, 100, 200)
        val marks = intArrayOf(7)
        val from = longArrayOf(400)
        assertTrue(wasMarked(7, 150, marks, from, history))
        assertFalse(wasMarked(7, 300, marks, from, history))
        assertTrue(wasMarked(7, 400, marks, from, history))
    }

    // A rollback moves the marks at the timestamp of its own rows; undoing it asks just before that row.
    @Test
    fun `undoing a rollback reads the marks as they stood before its rows`() {
        val row = 1_005L
        // The rollback took a marked block away: its interval closes at the row's moment.
        assertTrue(wasMarked(7, row - 1, intArrayOf(), longArrayOf(), longArrayOf(7, 100, row)))
        // The rollback put a creative block back where a survival one stood: its mark opens at the row's moment.
        assertFalse(wasMarked(7, row - 1, intArrayOf(7), longArrayOf(row), longArrayOf()))
    }

    @Test
    fun `pruning drops only intervals closed before the cutoff`() {
        val history = longArrayOf(1, 10, 20, 2, 10, 500, 3, 30, 40)
        assertArrayEquals(longArrayOf(2, 10, 500), prunedHistory(history, 100))
        assertArrayEquals(history, prunedHistory(history, 0))
        assertArrayEquals(history, prunedHistory(history, 20))
    }
}
