package io.pfaumc.pfauprotect

import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.tags.TagKey
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.Fallable
import org.bukkit.Material
import org.bukkit.craftbukkit.util.CraftMagicNumbers

private fun tagMaterials(tag: String): Set<Material>? {
    val id = runCatching { Identifier.parse(tag.lowercase()) }.getOrNull()
    val blocks = id?.let { BuiltInRegistries.BLOCK.get(TagKey.create(Registries.BLOCK, it)).orElse(null) }
    return blocks?.mapTo(HashSet()) { CraftMagicNumbers.getMaterial(it.value()) }
}

private fun globMaterials(glob: String): Set<Material> {
    val pattern = Regex(glob.uppercase().split('*').joinToString(".*") { Regex.escape(it) })
    return Material.entries.filterTo(HashSet()) { !it.isLegacy && pattern.matches(it.name) }
}

/** The materials of a config entry: a material name, a `#tag` of blocks or a `*` glob; null when it names nothing. */
internal fun materialsOf(entry: String): Set<Material>? {
    val name = entry.trim().lowercase()
    return when {
        name.startsWith("#") -> tagMaterials(name.substring(1))
        '*' in name -> globMaterials(name.removePrefix("minecraft:")).takeIf { it.isNotEmpty() }
        else -> Material.getMaterial(name.removePrefix("minecraft:").uppercase())?.let { setOf(it) }
    }
}

/** Every material the entries name; each entry that names nothing goes to [unknown] and is otherwise ignored. */
fun resolveMaterials(entries: Collection<String>, unknown: (String) -> Unit = {}): Set<Material> =
    entries.flatMapTo(HashSet()) { entry -> materialsOf(entry) ?: emptySet<Material>().also { unknown(entry) } }

// Block entities are containers or machines, but the plain ones (signs, banners, heads) carry data only the filter strips.
private fun functional(type: Material, block: Block, named: Set<Material>, plain: Set<Material>) =
    type in named || block is EntityBlock && type !in plain

/**
 * What creative may hold and place: every block that is also an item, less the denied ones, less falling blocks
 * when asked, less the functional ones the admin did not allow. Whatever is not named stays allowed.
 */
fun allowedMaterials(rules: BlockRules, unknown: (String) -> Unit = {}): Set<Material> {
    val denied = resolveMaterials(rules.deny, unknown)
    val named = resolveMaterials(rules.functional, unknown)
    val plain = resolveMaterials(rules.plainBlockEntities, unknown)
    val listed = resolveMaterials(rules.allowFunctional, unknown)
    // Legacy materials are left out before the registries are asked: asking about one loads the whole legacy
    // conversion table, which a test fork with the default heap does not survive.
    return Material.entries.filterTo(HashSet()) { type ->
        if (type.isLegacy) return@filterTo false
        // A block that is also an item, by the registries: Material.isBlock needs a running server.
        val block: Block? = CraftMagicNumbers.getBlock(type)
        val item: Item? = CraftMagicNumbers.getItem(type)
        block != null && block !== Blocks.AIR && item != null && item !== Items.AIR && type !in denied &&
            !(rules.denyFalling && block is Fallable) && (type in listed || !functional(type, block, named, plain))
    }
}
