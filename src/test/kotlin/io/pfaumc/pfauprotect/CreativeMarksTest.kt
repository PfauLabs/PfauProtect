package io.pfaumc.pfauprotect

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `the block's own drops are taken out and what a container held stays`() {
        val dropped = listOf("chest" to 1, "stone" to 5, "chest" to 1, "stone" to 70)
        // The chest block and the two chests it held, 70 stone of which 64 + 6 were its own contents.
        assertEquals(listOf(0, 5, 1, 70), keptAmounts(dropped, listOf("chest" to 1, "stone" to 0)))
        assertEquals(listOf(0, 3, 1, 70), keptAmounts(dropped, listOf("chest" to 1, "stone" to 2)))
    }

    @Test
    fun `a stack larger than the expected drop keeps the difference`() {
        assertEquals(listOf(1), keptAmounts(listOf("door" to 3), listOf("door" to 2)))
        assertEquals(listOf(0, 0), keptAmounts(listOf("door" to 1, "door" to 1), listOf("door" to 2)))
    }

    @Test
    fun `nothing expected leaves every drop`() {
        assertEquals(listOf(2, 4), keptAmounts(listOf("dirt" to 2, "sand" to 4), emptyList()))
    }
}
