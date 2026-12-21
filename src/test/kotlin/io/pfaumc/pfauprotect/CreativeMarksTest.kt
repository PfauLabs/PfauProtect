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
    fun `a closed interval counts wherever it touches the span`() {
        val history = longArrayOf(7, 100, 200)
        assertFalse(Marks(none, noTimes, history).markedDuring(7, 50, 99))
        assertTrue(Marks(none, noTimes, history).markedDuring(7, 50, 100))
        assertTrue(Marks(none, noTimes, history).markedDuring(7, 200, 300))
        assertFalse(Marks(none, noTimes, history).markedDuring(7, 201, 300))
        assertFalse(Marks(none, noTimes, history).markedDuring(8, 0, 1_000))
    }

    @Test
    fun `a current mark counts from its own start on`() {
        val marks = intArrayOf(3, 7)
        val from = longArrayOf(50, 300)
        assertTrue(Marks(marks, from, noTimes).markedDuring(7, 290, 300))
        assertFalse(Marks(marks, from, noTimes).markedDuring(7, 290, 299))
        assertTrue(Marks(marks, from, noTimes).markedDuring(3, 1_000, 1_000))
    }

    // A creative block placed and broken in one millisecond keeps its mark for the break's rollback; the mark a
    // rollback opens a millisecond after its own rows does not count for undoing that rollback.
    @Test
    fun `marks of the row's millisecond count and a rollback's own does not`() {
        val row = 1_000L
        assertTrue(Marks(none, noTimes, longArrayOf(7, row, row)).markedDuring(7, row - 2_000, row))
        assertTrue(Marks(intArrayOf(7), longArrayOf(row), noTimes).markedDuring(7, row - 2_000, row))
        assertFalse(Marks(intArrayOf(7), longArrayOf(row + 1), noTimes).markedDuring(7, row - 2_000, row))
    }

    // A survival block placed seconds after the creative one at the same spot was broken is not taken for it.
    @Test
    fun `an older mark outside the span does not count`() {
        assertFalse(Marks(none, noTimes, longArrayOf(7, 100, 5_000)).markedDuring(7, 8_000, 10_000))
    }

    @Test
    fun `pruning drops only intervals closed before the cutoff`() {
        val history = longArrayOf(1, 10, 20, 2, 10, 500, 3, 30, 40)
        assertArrayEquals(longArrayOf(2, 10, 500), prunedHistory(history, 100))
        assertArrayEquals(history, prunedHistory(history, 0))
        assertArrayEquals(history, prunedHistory(history, 20))
    }
}
