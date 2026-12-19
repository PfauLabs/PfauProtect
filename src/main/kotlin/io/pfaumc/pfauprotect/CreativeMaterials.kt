package io.pfaumc.pfauprotect

import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.tags.BlockTags
import net.minecraft.tags.TagKey
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.Fallable
import org.bukkit.Material
import org.bukkit.craftbukkit.util.CraftMagicNumbers

// Each of these turns creative into resources, entities or free mining, so no config can allow them.
private val HARD_DENY = setOf(
    "TNT", "SPAWNER", "TRIAL_SPAWNER", "VAULT", "CREAKING_HEART", "BUDDING_AMETHYST", "SCULK_CATALYST",
    "BEEHIVE", "BEE_NEST", "TURTLE_EGG", "SNIFFER_EGG", "FROGSPAWN", "DRAGON_EGG", "RESPAWN_ANCHOR",
    "WITHER_SKELETON_SKULL", "WITHER_SKELETON_WALL_SKULL", "CARVED_PUMPKIN", "JACK_O_LANTERN",
    "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK", "STRUCTURE_BLOCK", "JIGSAW",
    "BARRIER", "LIGHT", "BEDROCK", "END_PORTAL_FRAME", "REINFORCED_DEEPSLATE", "TEST_BLOCK", "TEST_INSTANCE_BLOCK",
    // Scaffolding falls as an entity without being Fallable; a cake is food for whoever clicks it.
    "SCAFFOLDING", "CAKE",
    // Plants that grow or multiply.
    "MANGROVE_PROPAGULE", "MELON_STEM", "PUMPKIN_STEM", "CACTUS", "SUGAR_CANE", "BAMBOO", "KELP", "CHORUS_PLANT",
    "CHORUS_FLOWER", "COCOA", "SWEET_BERRY_BUSH", "NETHER_WART", "BROWN_MUSHROOM", "RED_MUSHROOM",
    "CRIMSON_FUNGUS", "WARPED_FUNGUS",
)

// Allowed only when the admin lists them: they work, or open something, or hand out a mechanic for free.
private val FUNCTIONAL = setOf(
    "CRAFTING_TABLE", "GRINDSTONE", "STONECUTTER", "LOOM", "CARTOGRAPHY_TABLE", "SMITHING_TABLE",
    "FLETCHING_TABLE", "COMPOSTER", "CAULDRON", "LODESTONE", "NOTE_BLOCK",
)

private fun hardDenied(type: Material, block: Block): Boolean {
    val name = type.name
    val state = block.defaultBlockState()
    return name in HARD_DENY || block is Fallable || name.endsWith("SHULKER_BOX") || name.startsWith("INFESTED_") ||
        name.contains("VINE") || state.`is`(BlockTags.SAPLINGS) || state.`is`(BlockTags.CROPS)
}

// Signs, banners and heads carry data only the filter strips; any other block entity is a container or a machine.
private fun functional(type: Material, block: Block): Boolean {
    val name = type.name
    val state = block.defaultBlockState()
    val plain = name.endsWith("_SIGN") || name.endsWith("_BANNER") || name.endsWith("_HEAD") || name.endsWith("_SKULL")
    return name in FUNCTIONAL || state.`is`(BlockTags.BEACON_BASE_BLOCKS) || state.`is`(BlockTags.ENCHANTMENT_POWER_PROVIDER) ||
        block is EntityBlock && !plain
}

private fun tagMaterials(tag: String): Set<Material>? {
    val id = runCatching { Identifier.parse(tag.lowercase()) }.getOrNull()
    val blocks = id?.let { BuiltInRegistries.BLOCK.get(TagKey.create(Registries.BLOCK, it)).orElse(null) }
    return blocks?.mapTo(HashSet()) { CraftMagicNumbers.getMaterial(it.value()) }
}

/** The materials of a config entry: a material name or a `#tag` of blocks; null when it names nothing. */
internal fun materialsOf(entry: String): Set<Material>? {
    val name = entry.trim()
    return if (name.startsWith("#")) {
        tagMaterials(name.substring(1))
    } else {
        Material.getMaterial(name.removePrefix("minecraft:").uppercase())?.let { setOf(it) }
    }
}

/**
 * What creative may hold and place: every block that is also an item, less what can never be allowed, less
 * the functional ones the admin did not list, less what the admin denied. Whatever is not named stays allowed.
 */
fun allowedMaterials(functional: Collection<String>, deny: Collection<String>, unknown: (String) -> Unit = {}): Set<Material> {
    fun resolve(entries: Collection<String>) = entries.flatMapTo(HashSet()) { entry ->
        materialsOf(entry) ?: emptySet<Material>().also { unknown(entry) }
    }
    val listed = resolve(functional)
    val denied = resolve(deny)
    return Material.entries.filterTo(HashSet()) { type ->
        // A block that is also an item, by the registries: Material.isBlock needs a running server.
        val block: Block? = CraftMagicNumbers.getBlock(type)
        val item: Item? = CraftMagicNumbers.getItem(type)
        block != null && block !== Blocks.AIR && item != null && item !== Items.AIR && !type.isLegacy && type !in denied &&
            !hardDenied(type, block) && (type in listed || !functional(type, block))
    }
}
