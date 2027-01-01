package io.pfaumc.pfauprotect.capture.block

import com.destroystokyo.paper.loottable.PaperLootableInventoryData
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.item.containerHolders
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.rollback.slotsOf
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import net.minecraft.core.HolderLookup
import net.minecraft.util.ProblemReporter
import net.minecraft.world.RandomizableContainer
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity
import net.minecraft.world.level.storage.TagValueInput
import org.bukkit.block.Block
import org.bukkit.craftbukkit.block.CraftBlock
import org.bukkit.inventory.Inventory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.world.Container as NmsContainer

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
 * Rolls the loot of a [chest] ahead of what may write over it or break it. It goes on record, as [actor]'s doing, once that is
 * done; where nothing came of it, the loot is left to whoever opens the chest first. On the thread of the chest.
 */
internal class RolledAhead(
    private val chest: BlockEntity,
    codec: ItemFormCodec,
    private val registries: HolderLookup.Provider,
    private val world: UUID,
    private val actor: UUID?,
    private val sink: (List<Transfer>) -> Unit,
) {
    private val unopened = TagValueInput.create(ProblemReporter.DISCARDING, registries, chest.saveWithFullMetadata(registries))
    private val held = rollLoot(chest).let { Standing(chest.blockState, null, contentsOf(chest, codec)) }
    private val rolled = chest.saveWithFullMetadata(registries)
    private val timestamp = System.currentTimeMillis()
    private val at = chest.blockPos.let { WorldBlock(world, it.x, it.y, it.z) }
    private var over = false

    init {
        pending[at] = this
    }

    /** Whether the chest, with [standing] in its place now, waits for its loot again. Asked once more, it is not. */
    fun shut(standing: BlockEntity?): Boolean {
        if (over) return false
        over = true
        pending.remove(at, this)
        // Somebody looking into it sees the loot already.
        val unseen = standing === chest && (chest as? NmsContainer)?.viewers.isNullOrEmpty()
        // All of it, not only what it holds: a name or a lock it was given since would go with the loot.
        if (!unseen || chest.saveWithFullMetadata(registries) != rolled) {
            rolledRows(world, chest.blockPos, held, timestamp, actor).takeIf { it.isNotEmpty() }?.let(sink)
            return false
        }
        chest.loadWithComponents(unopened)
        chest.setChanged()
        return true
    }

    companion object {
        // What is rolled and not on record yet.
        private val pending = ConcurrentHashMap<WorldBlock, RolledAhead>()

        /** Somebody opens this: what is rolled there goes on record first, or what they take would be booked without it. */
        fun file(opened: Inventory) {
            if (pending.isEmpty()) return
            val at = containerHolders(opened) ?: return
            for (slot in 0 until opened.size) at(slot).block?.let(::file)
        }

        fun file(at: WorldBlock) {
            pending[at]?.shut(standing = null)
        }
    }
}

/**
 * The loot waiting in a block about to break, which would roll as it falls out, with nothing to say that it was loot. Null
 * where none waits, and for a shulker box: that one goes into its item with its table.
 */
internal fun rolledAhead(block: Block, codec: ItemFormCodec, actor: UUID?, sink: (List<Transfer>) -> Unit): RolledAhead? {
    val chest = entityOf(block)?.takeIf { it !is ShulkerBoxBlockEntity && lootWaits(it) } ?: return null
    return RolledAhead(chest, codec, (block as CraftBlock).level.registryAccess(), block.world.uid, actor, sink)
}

// Every block on a running server is the server's own; a test's stub block has no block entity to read.
internal fun entityOf(block: Block): BlockEntity? = (block as? CraftBlock)?.let { it.level.getBlockEntity(it.position) }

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
