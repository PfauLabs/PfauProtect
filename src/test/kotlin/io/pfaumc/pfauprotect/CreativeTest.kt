package io.pfaumc.pfauprotect

import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(Vanilla::class)
class CreativeTest {
    private val byDefault = allowedMaterials(emptyList(), emptyList())

    @Test
    fun `what turns creative into resources is never allowed`() {
        val everything = allowedMaterials(Material.entries.map { it.name }, emptyList())
        val never = listOf(Material.SAND, Material.TNT, Material.OAK_SAPLING, Material.SHULKER_BOX, Material.SPAWNER)
        for (type in never) {
            assertFalse(type in byDefault, "$type by default")
            assertFalse(type in everything, "$type when everything is listed")
        }
    }

    @Test
    fun `plain building blocks and signs are allowed`() {
        for (type in listOf(Material.STONE_BRICKS, Material.OAK_SIGN, Material.OAK_PLANKS, Material.GLASS)) {
            assertTrue(type in byDefault, "$type")
        }
    }

    @Test
    fun `functional blocks need to be listed`() {
        for (type in listOf(Material.CHEST, Material.IRON_BLOCK, Material.BOOKSHELF, Material.CRAFTING_TABLE)) {
            assertFalse(type in byDefault, "$type")
        }
        assertTrue(Material.CHEST in allowedMaterials(listOf("chest"), emptyList()))
        assertTrue(Material.BOOKSHELF in allowedMaterials(listOf("minecraft:bookshelf"), emptyList()))
        assertTrue(Material.IRON_BLOCK in allowedMaterials(listOf("#minecraft:beacon_base_blocks"), emptyList()))
    }

    @Test
    fun `the admin can deny more and unknown entries are reported`() {
        val unknown = ArrayList<String>()
        val allowed = allowedMaterials(listOf("no_such_block"), listOf("glass", "#minecraft:no_such_tag"), unknown::add)
        assertFalse(Material.GLASS in allowed)
        assertEquals(listOf("no_such_block", "#minecraft:no_such_tag"), unknown)
    }

    @Test
    fun `a command is judged by its first word without namespace and case`() {
        val whitelist = setOf("msg", "gamemode")
        assertTrue(commandAllowed("/msg Bob hi", whitelist))
        assertTrue(commandAllowed("/Minecraft:GameMode survival", whitelist))
        assertFalse(commandAllowed("/give Bob stone", whitelist))
        assertFalse(commandAllowed("/give msg", whitelist))
        assertFalse(commandAllowed("/", whitelist))
    }
}
