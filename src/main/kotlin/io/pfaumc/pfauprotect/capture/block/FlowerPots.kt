package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.attribution.blockNameOf
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.FlowerPotBlock

/** What stands in the flower pot a state is: air in an empty one, null for any other block. */
private fun plantIn(state: String): Block? {
    val name = blockNameOf(state)
    val pot = name == "minecraft:flower_pot" || name.startsWith("minecraft:potted_")
    return if (pot) (blockBehind(state) as? FlowerPotBlock)?.potted else null
}

/**
 * What was put into a flower pot and what was taken out of it, one of them air; null for any other change. Told by the
 * block's own row: a plant in a pot is a block, and its item's row names no place.
 */
internal fun potted(before: String, after: String): Pair<Block, Block>? {
    val was = plantIn(before) ?: return null
    val now = plantIn(after) ?: return null
    return (now to was).takeIf { now != was }
}
