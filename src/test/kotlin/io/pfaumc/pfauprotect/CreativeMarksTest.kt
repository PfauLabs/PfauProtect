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
}
