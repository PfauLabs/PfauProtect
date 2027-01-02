package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Vanilla
import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(Vanilla::class)
class InspectorTest {
    @Test
    fun `a click picks its place and part by button, mode and block`() {
        fun pick(left: Boolean, spectator: Boolean, kind: HitKind) = choose(left, spectator, kind)
        val chest = HitKind.CONTAINER
        assertEquals(Choice(false, Part.BLOCK), pick(true, false, chest))
        assertEquals(Choice(false, Part.BLOCK), pick(true, true, chest))
        assertEquals(Choice(false, Part.ALL), pick(true, false, HitKind.OTHER))
        assertEquals(Choice(false, Part.CONTENTS), pick(false, false, chest))
        assertEquals(Choice(false, Part.ALL), pick(false, true, chest))
        assertEquals(Choice(false, Part.BLOCK), pick(true, false, HitKind.CRAFTER))
        assertEquals(Choice(false, Part.ALL), pick(false, false, HitKind.CRAFTER), "its slots switched off are the block's rows")
        assertEquals(Choice(false, Part.ALL), pick(false, false, HitKind.INTERACTABLE))
        assertEquals(Choice(true, Part.ALL), pick(false, false, HitKind.OTHER))
        assertEquals(Choice(false, Part.ALL), pick(false, true, HitKind.OTHER))
    }

    // A right click on what a hand works and is less than a full cube asks about the block; on a full cube or a block
    // a hand does not work, about the place in front, where whatever stood on it was.
    @Test
    fun `a right click asks about a block a hand works unless it is a full cube`() {
        val itself = listOf(
            Material.COPPER_GOLEM_STATUE,
            Material.OAK_DOOR,
            Material.LEVER,
            Material.REPEATER,
            Material.OAK_SIGN,
            Material.OAK_WALL_SIGN,
            Material.OAK_HANGING_SIGN,
        )
        val inFront = listOf(Material.STONE, Material.STONE_STAIRS, Material.CRAFTING_TABLE, Material.NOTE_BLOCK)
        assertEquals(itself, itself.filter(::answersRightClick))
        assertEquals(emptyList<Material>(), inFront.filter(::answersRightClick))
    }
}
