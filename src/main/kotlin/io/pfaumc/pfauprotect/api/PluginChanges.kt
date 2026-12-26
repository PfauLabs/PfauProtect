package io.pfaumc.pfauprotect.api

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.PlacedForms
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.craftbukkit.block.data.CraftBlockData
import java.util.UUID

/** Files what other plugins say they did to blocks, on both planes. */
internal class PluginChanges(private val blocks: BlockLogs, private val placed: PlacedForms) {
    fun file(actor: UUID?, block: Block, before: BlockData, after: BlockData) {
        val log = blocks.get(block.world.uid) ?: return
        val now = System.currentTimeMillis()
        val row = BlockChange(block.x, block.y, block.z, before.asString, after.asString, Cause.BLK_PLUGIN, now, actor = actor)
        log.submit(listOf(row))
        // The item the replaced block was built from left with it. Where a block may be put without breaking what stood there,
        // the note is that of a block the same event has just put there.
        // ponytail: grass somebody planted, replaced by a plugin's block, keeps its note until something is put there again.
        val (was, stands) = (before as CraftBlockData).state to (after as CraftBlockData).state
        val putOver = was.canBeReplaced() && !stands.isAir && !stands.liquid()
        if (putOver || before.material == after.material) return
        placed.writeOff(listOf(WorldBlock(block.world.uid, block.x, block.y, block.z))) { at, form ->
            Transfer(Cause.BLK_PLUGIN, at, Void, form, null, 1, now, actor = actor)
        }
    }
}
