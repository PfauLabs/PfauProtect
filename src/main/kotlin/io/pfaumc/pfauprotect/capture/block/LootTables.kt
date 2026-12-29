package io.pfaumc.pfauprotect.capture.block

import com.destroystokyo.paper.loottable.PaperLootableInventoryData
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.rollback.slotsOf
import net.minecraft.world.RandomizableContainer
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity

// Where the server keeps when a chest was last filled, and what stands there before the first time.
private const val REFILLS = "Paper.LootableData"
private const val NEVER = -1L

/** Whether a chest or a cart still holds a table its loot is rolled from: reading or writing one of its slots would roll it. */
internal fun lootWaits(holder: Any?): Boolean = when (holder) {
    is RandomizableContainer -> holder.lootTable != null && unfilled(holder.lootableData())
    is ContainerEntity -> holder.containerLootTable != null && unfilled(holder.lootableData())
    else -> false
}

/** Whether a block's tag names a table its loot was still to be rolled from. */
internal fun lootWaitsIn(tag: ByteArray?): Boolean = tableIn(tag) != null

internal fun tableIn(tag: ByteArray?): String? = tag?.let { nbtOf(it) }
    ?.takeIf { it.getCompoundOrEmpty(REFILLS).getLongOr("lastFill", NEVER) == NEVER }
    ?.getString(RandomizableContainer.LOOT_TABLE_TAG)?.orElse(null)

// Told by one row at a time: a table gone between two of them was rolled by whoever opened the chest.
internal fun tookTable(before: ByteArray?, after: ByteArray?): Boolean =
    after != null && lootWaitsIn(before) && tableIn(after) != tableIn(before)

// Where the server refills chests, the table stays on one that was rolled already.
private fun unfilled(data: PaperLootableInventoryData?) = data == null || data.lastFill == NEVER

private val rolling = ThreadLocal<Boolean>()

/** Whether [rollLoot] is what rolls loot on this thread: whoever called it files what came of it. */
internal fun lootIsFiled(): Boolean = rolling.get() == true

/**
 * `/loot` writes into slots and so rolls what waits there itself: rolled ahead of it, that loot is not taken for the command's.
 * Returns whether anything waited.
 */
internal fun rollLoot(holder: Any?): Boolean {
    if (!lootWaits(holder)) return false
    rolling.set(true)
    try {
        (holder as? RandomizableContainer)?.unpackLootTable(null)
        (holder as? ContainerEntity)?.unpackChestVehicleLootTable(null)
    } finally {
        rolling.remove()
    }
    return true
}

/**
 * Gives a block whose tag was just loaded what it held. The first of it put in would roll its loot anew beside: that was had
 * already, or its postings give it back; where neither, it [rolls] here, into the slots left free.
 */
internal fun refit(entity: BlockEntity, held: List<ItemStack>, rolls: Boolean, refills: () -> Boolean) {
    val slots = slotsOf(entity) ?: return
    val chest = entity as? RandomizableContainer
    val table = chest?.lootTable
    chest?.lootTable = null
    held.forEachIndexed { i, stack -> if (!stack.isEmpty) slots.set(i, stack) }
    // One the server [refills] keeps its table, and rolls it only when its time comes.
    val stays = rolls || !unfilled(chest?.lootableData()) && refills()
    if (table == null || !stays) return
    chest.lootTable = table
    if (rolls) rollLoot(chest)
}
