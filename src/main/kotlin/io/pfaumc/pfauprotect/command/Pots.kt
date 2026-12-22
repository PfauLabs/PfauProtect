package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.capture.entity.nbtOf
import net.minecraft.core.HolderLookup
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.util.ProblemReporter
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.PotDecorations
import net.minecraft.world.level.storage.TagValueInput
import net.minecraft.world.level.storage.ValueInput

// A decorated pot keeps its one stack under a key of its own, not in the slot list of every other container. Suspicious
// sand keeps its buried loot under the same key, and is no container.
private const val POT_ITEM = "item"

private fun isPot(tag: CompoundTag) = tag.getStringOr("id", "") == "minecraft:decorated_pot"

internal fun holdsPotItem(tag: CompoundTag) = isPot(tag) && tag.contains(POT_ITEM)

/** The one stack a pot's tag holds, as slot 0; nothing for any other tag. */
internal fun potItem(tag: CompoundTag, input: ValueInput): Map<Int, ItemStack> {
    if (!isPot(tag)) return emptyMap()
    return input.read(POT_ITEM, ItemStack.CODEC).filter { !it.isEmpty }.map { mapOf(0 to it) }.orElse(emptyMap())
}

/**
 * The patterned faces of a decorated pot's payload as item keys, in the order front, left, right, back, a plain
 * brick face left out; null when the payload is no pot's or holds no pattern.
 */
internal fun potFaces(bytes: ByteArray, registries: () -> HolderLookup.Provider): List<Pair<Int, String>>? {
    val tag = runCatching { nbtOf(bytes) }.getOrNull() ?: return null
    if (!isPot(tag)) return null
    // Asked for only once the payload is a pot's: most rows carry none, and a test has no running server to ask.
    val pot = TagValueInput.create(ProblemReporter.DISCARDING, registries(), tag)
        .read("sherds", PotDecorations.CODEC).orElse(PotDecorations.EMPTY)
    return listOf(pot.front(), pot.left(), pot.right(), pot.back()).withIndex()
        .mapNotNull { (side, face) -> face.map { side to keyOf(it.typeHolder().value()) }.orElse(null) }
        .filter { it.second != "minecraft:brick" }
        .ifEmpty { null }
}

internal fun keyOf(item: Item) = BuiltInRegistries.ITEM.getKey(item).toString()
