package io.pfaumc.pfauprotect.api

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import net.minecraft.world.level.block.CakeBlock
import net.minecraft.world.level.block.CandleCakeBlock
import net.minecraft.world.level.block.FlowerPotBlock
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.craftbukkit.block.data.CraftBlockData
import java.util.UUID
import net.minecraft.world.level.block.Block as NmsBlock

// The pot stays whatever is planted in it, and the cake whatever stands on it.
private fun stays(gone: NmsBlock, put: NmsBlock) = pieceOf(gone) == pieceOf(put)

private fun pieceOf(block: NmsBlock): Any = when (block) {
    is FlowerPotBlock -> FlowerPotBlock::class
    is CakeBlock, is CandleCakeBlock -> CakeBlock::class
    else -> block
}

/** Files what other plugins say they did to blocks, on both planes. */
internal class PluginChanges(private val blocks: BlockLogs, private val ledger: RocksItemLog) {
    fun file(actor: UUID?, block: Block, before: BlockData, after: BlockData) {
        val log = blocks.get(block.world.uid) ?: return
        val now = System.currentTimeMillis()
        val row = BlockChange(block.x, block.y, block.z, before.asString, after.asString, Cause.BLK_PLUGIN, now, actor = actor)
        log.submit(listOf(row))
        // A sign moved from a post to the wall is the same item still.
        val placed = before.placementMaterial
        val (gone, put) = listOf(before, after).map { (it as CraftBlockData).state.block }
        if (stays(gone, put) || !placed.isAir && placed == after.placementMaterial) return
        // The item the replaced block was built from left with it. Where a block may be put without breaking what stood there,
        // the note may be that of a block the same event has just put there, and is of another item then.
        val putOver = (before as CraftBlockData).state.canBeReplaced()
        val was = placed.key.toString()
        ledger.writeOff(listOf(WorldBlock(block.world.uid, block.x, block.y, block.z)), some = putOver) { at, form ->
            val theirs = !putOver || ledger.registries.keyOf(RegistryNamespace.ITEM_TYPE, itemTypeIdOf(form)) == was
            if (theirs) Transfer(Cause.BLK_PLUGIN, at, Void, form, null, 1, now, actor = actor) else null
        }
    }
}
