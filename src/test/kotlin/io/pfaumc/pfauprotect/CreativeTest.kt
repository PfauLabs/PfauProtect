package io.pfaumc.pfauprotect

import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.io.InputStreamReader

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(Vanilla::class)
class CreativeTest {
    // The jar's config.yml is the default rule set.
    private val defaults = blockRules(
        YamlConfiguration.loadConfiguration(InputStreamReader(javaClass.getResourceAsStream("/config.yml")!!)),
    )
    private val byDefault = allowedMaterials(defaults)

    @Test
    fun `what turns creative into resources is never allowed`() {
        val everything = allowedMaterials(defaults.copy(allowFunctional = Material.entries.map { it.name }))
        val never = listOf(Material.SAND, Material.TNT, Material.OAK_SAPLING, Material.SHULKER_BOX, Material.SPAWNER)
        for (type in never) {
            assertFalse(type in byDefault, "$type by default")
            assertFalse(type in everything, "$type when everything is allowed")
        }
    }

    @Test
    fun `globs match names and falling blocks follow deny-falling`() {
        assertTrue(Material.RED_SHULKER_BOX in materialsOf("*_shulker_box")!!)
        assertTrue(Material.INFESTED_STONE in materialsOf("minecraft:INFESTED_*")!!)
        assertEquals(null, materialsOf("*no_such_block*"))
        assertFalse(Material.SAND in byDefault)
        assertTrue(Material.SAND in allowedMaterials(defaults.copy(denyFalling = false)))
        assertTrue(Material.SHULKER_BOX !in allowedMaterials(defaults.copy(denyFalling = false)))
    }

    @Test
    fun `the deny list is the config's and nothing else`() {
        assertTrue(Material.TNT in allowedMaterials(defaults.copy(deny = emptyList())))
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
        assertTrue(Material.CHEST in allowedMaterials(defaults.copy(allowFunctional = listOf("chest"))))
        assertTrue(Material.BOOKSHELF in allowedMaterials(defaults.copy(allowFunctional = listOf("minecraft:bookshelf"))))
        assertTrue(Material.IRON_BLOCK in allowedMaterials(defaults.copy(allowFunctional = listOf("#minecraft:beacon_base_blocks"))))
        val byGlob = allowedMaterials(defaults.copy(allowFunctional = listOf("*chest")))
        assertTrue(Material.CHEST in byGlob && Material.TRAPPED_CHEST in byGlob)
    }

    @Test
    fun `the admin can deny more and unknown entries are reported`() {
        val unknown = ArrayList<String>()
        val rules = defaults.copy(
            deny = defaults.deny + listOf("glass", "#minecraft:no_such_tag"),
            allowFunctional = listOf("no_such_block"),
        )
        val allowed = allowedMaterials(rules, unknown::add)
        assertFalse(Material.GLASS in allowed)
        assertEquals(setOf("no_such_block", "#minecraft:no_such_tag"), unknown.toSet())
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
