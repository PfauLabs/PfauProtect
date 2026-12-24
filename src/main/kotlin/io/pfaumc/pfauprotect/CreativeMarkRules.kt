package io.pfaumc.pfauprotect

import com.destroystokyo.paper.event.block.BlockDestroyEvent
import io.papermc.paper.event.block.BlockBreakBlockEvent
import io.papermc.paper.event.block.PlayerShearBlockEvent
import io.pfaumc.pfauprotect.capture.block.otherHalfOf
import io.pfaumc.pfauprotect.capture.item.placesBlock
import org.bukkit.ExplosionResult
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.Campfire
import org.bukkit.block.Chest
import org.bukkit.block.data.Directional
import org.bukkit.entity.Enderman
import org.bukkit.event.Cancellable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.player.PlayerHarvestBlockEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack

/** A mark counts only while `creative.marks.enabled` is on; an old mark is then inert. */
private fun marked(block: Block) = Settings.marksEnabled && CreativeMarks.marked(block)

// The setting is read before the marks: it is the cheaper of the two.
private inline fun refuseMarked(rule: String, event: Cancellable, touchesMark: () -> Boolean) {
    if (Settings.marks(rule) && touchesMark()) event.isCancelled = true
}

/** The block a marked block's break was asked about, and what its container held when it broke. */
private class Breaking(val at: Block, val partner: Block?, val held: List<Pair<Material, Int>>)

/**
 * Placing marks a block and removing it takes its drops away (see `.planning/SPEC-creative.md`, Marks). Marks
 * are chunk state read and written on the region thread of the block the event is about.
 */
class CreativeMarking(private val refusals: Refusals) : Listener {
    // Between a break and the drop event of the same call.
    private val breaking = ThreadLocal<Breaking?>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        // The same second refusal as the capture's: the item put the old block back.
        if (!event.canBuild()) return
        // The server raises a placement for what an axe, wax or a flint does to a block in place too: the block
        // is the same one, made of what it was made of, and keeps its mark.
        if (!placesBlock(event.itemInHand.type)) return
        val placed = buildList {
            add(event.block)
            otherHalfOf(event.block)?.let(::add)
            (event as? BlockMultiPlaceEvent)?.replacedBlockStates?.forEach { add(it.block) }
        }
        // Any placement that is not a restricted player's takes the mark off the position.
        val mark = Settings.marksEnabled && restricted(event.player)
        placed.forEach { if (mark) CreativeMarks.mark(it) else CreativeMarks.unmark(it) }
    }

    // Before the capture's MONITOR handlers, which read the drop list this one cuts down.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        breaking.remove()
        val block = event.block
        val partner = otherHalfOf(block)
        if (!Settings.marksEnabled || !CreativeMarks.involved(block, partner)) return
        if (Settings.marksBreakCreativeOnly && event.player.gameMode != GameMode.CREATIVE) {
            event.isCancelled = true
            refusals.tell(event.player) {
                tr("That block can only be broken in creative mode.", "Этот блок можно сломать только в творческом режиме.")
            }
            return
        }
        event.expToDrop = 0
        // A second getDrops roll would differ (Fortune, loot tables), so the drops are not predicted: only what
        // the container held survives, and a block without an inventory keeps nothing.
        val held = listOfNotNull(block, partner).flatMap { part ->
            heldIn(part.getState(false)).orEmpty().map { it.type to it.amount }
        }
        breaking.set(Breaking(block, partner, held))
    }

    // What the container held is all that stays; the block's own item is not in that budget.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDrops(event: BlockDropItemEvent) {
        val pending = breaking.get() ?: return
        breaking.remove()
        if (pending.at != event.block) return
        val items = event.items
        val kept = keptAmounts(items.map { it.itemStack.type to it.itemStack.amount }, pending.held)
        for (i in items.indices.reversed()) {
            val item = items[i]
            when {
                kept[i] == 0 -> items.removeAt(i)
                kept[i] != item.itemStack.amount -> item.itemStack = item.itemStack.clone().also { it.amount = kept[i] }
            }
        }
        CreativeMarks.unmark(pending.at)
        pending.partner?.let { CreativeMarks.unmark(it) }
    }

    // Support lost, a wither, a ravager.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDestroy(event: BlockDestroyEvent) {
        if (event.willDrop() && marked(event.block)) event.setWillDrop(false)
    }

    // Water, or a piston breaking the block.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBreakBlock(event: BlockBreakBlockEvent) {
        if (event.drops.isNotEmpty() && marked(event.block)) event.drops.clear()
    }

    // Burning leaves fire, not air, so the lazy check on air and liquids does not clear it.
    // ponytail: fade and form into air or a liquid need no handler, the mark is cleared the next time it is read.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBurn(event: BlockBurnEvent) = CreativeMarks.unmark(event.block)
}

private val DESTROYING = setOf(ExplosionResult.DESTROY, ExplosionResult.DESTROY_WITH_DECAY)

/**
 * A marked block that an explosion takes is turned into air first, so the blast finds nothing to drop;
 * one that holds an inventory is taken out of the blast so its contents are not lost. The air pass runs after
 * the capture's explosion handlers, which have read the states by then.
 */
class CreativeBlast : Listener {
    // Before the capture's MONITOR handlers, so the journal does not record what is taken out as destroyed.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityProtect(event: EntityExplodeEvent) = protect(event.blockList())

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockProtect(event: BlockExplodeEvent) = protect(event.blockList())

    // A container is taken out in both modes, here and not at MONITOR: by then the capture has journaled it as destroyed.
    private fun protect(blocks: MutableList<Block>) {
        if (!Settings.marksEnabled) return
        val all = Settings.marksExplosionsProtect
        blocks.removeIf { marked(it) && (all || heldIn(it.getState(false)) != null) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        if (event.explosionResult in DESTROYING) strip(event.blockList())
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        if (event.explosionResult in DESTROYING) strip(event.blockList())
    }

    private fun strip(blocks: MutableList<Block>) {
        for (block in blocks) {
            if (!marked(block)) continue
            block.setType(Material.AIR, false)
            CreativeMarks.unmark(block)
        }
    }
}

private val BUILDS = setOf(SpawnReason.BUILD_IRONGOLEM, SpawnReason.BUILD_SNOWMAN, SpawnReason.BUILD_COPPERGOLEM, SpawnReason.BUILD_WITHER)

private val GROWERS = setOf(Material.BONE_MEAL, Material.SHEARS)

/** Mechanisms that could move a marked block or make something of it are refused. */
class CreativeMechanisms : Listener {
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onExtend(event: BlockPistonExtendEvent) {
        refuseMarked("pistons", event) { event.blocks.any(::marked) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onRetract(event: BlockPistonRetractEvent) {
        refuseMarked("pistons", event) { event.blocks.any(::marked) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEnderman(event: EntityChangeBlockEvent) {
        refuseMarked("endermen", event) { event.entity is Enderman && marked(event.block) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onFertilize(event: BlockFertilizeEvent) {
        refuseMarked("growth", event) { marked(event.block) }
    }

    // A tall flower fed bone meal drops a copy of itself and raises no fertilize event, so the meal is stopped
    // before it lands, from a hand or a dispenser alike.
    @EventHandler(priority = EventPriority.HIGH)
    fun onBoneMeal(event: PlayerInteractEvent) {
        val block = event.clickedBlock ?: return
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.item?.type != Material.BONE_MEAL) return
        refuseMarked("growth", event) { listOfNotNull(block, otherHalfOf(block)).any(::marked) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val facing = (event.block.blockData as? Directional)?.facing ?: return
        val target = event.block.getRelative(facing)
        // Shears on a pumpkin make seeds and a face, so they are stopped like the meal.
        if (event.item.type !in GROWERS) return
        refuseMarked("growth", event) { listOfNotNull(target, otherHalfOf(target)).any(::marked) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHarvest(event: PlayerHarvestBlockEvent) {
        refuseMarked("growth", event) { marked(event.harvestedBlock) }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onShear(event: PlayerShearBlockEvent) {
        refuseMarked("growth", event) { marked(event.block) }
    }

    // A golem or a wither built out of marked blocks would be an entity out of a creative session.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBuild(event: CreatureSpawnEvent) {
        if (event.spawnReason !in BUILDS || !Settings.marks("golems")) return
        val at = event.location.block
        val near = (-1..1).any { dx -> (0..2).any { dy -> (-1..1).any { dz -> marked(at.getRelative(dx, dy, dz)) } } }
        if (near) event.isCancelled = true
    }
}

/**
 * What a block holds that a survival player may have put there, null for a block that holds nothing. A double
 * chest's `inventory` is both halves, so a half counts only its own; a campfire holds food without being an
 * InventoryHolder.
 */
private fun heldIn(state: BlockState): List<ItemStack>? = when (state) {
    is Chest -> state.blockInventory.contents.filterNotNull()
    is InventoryHolder -> state.inventory.contents.filterNotNull()
    is Campfire -> (0 until state.size).mapNotNull { state.getItem(it) }
    else -> null
}
