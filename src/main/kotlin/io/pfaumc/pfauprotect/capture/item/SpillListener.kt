package io.pfaumc.pfauprotect.capture.item

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent
import io.pfaumc.pfauprotect.attribution.Notes
import io.pfaumc.pfauprotect.attribution.Stamped
import io.pfaumc.pfauprotect.capture.block.SpawnOrigins
import io.pfaumc.pfauprotect.capture.block.spotOf
import io.pfaumc.pfauprotect.capture.block.toWorldBlock
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.nmsView
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.entity.vehicle.boat.AbstractChestBoat
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.inventory.InventoryHolder
import java.util.UUID
import net.minecraft.world.entity.Entity as NmsEntity
import net.minecraft.world.item.ItemStack as NmsItemStack

/**
 * What falls out of a chest boat or a chest cart. Struck, blown up or taken by `/kill`, it says so ahead, and what falls is
 * expected out of its slots. Gone in any other way, over the edge of the world or by another plugin's hand, it spills before
 * the game tells anybody: the first pile to fall finds the rest still in the slots, and by the removal, which comes within
 * the same call, all of what it held is known again.
 */
class SpillListener(
    private val codec: ItemFormCodec,
    private val origins: SpawnOrigins,
    private val loot: LootListener,
    // Writes the end of a cart as it stands now.
    private val ending: (Entity) -> Unit,
) : Listener {
    // Without an [item] where another plugin cancelled it: it is out of its slot all the same.
    private class Pile(val item: Item?, val stack: NmsItemStack)

    // What each cart that may be the one had in its slots by then, the first pile out of it already.
    private class Spill(val left: Map<UUID, Left>) {
        val piles = ArrayList<Pile>()
    }

    private val spilling = ThreadLocal<Spill>()

    private class Told(val tick: Int, override val at: Long) : Stamped

    // The carts that said so ahead, and in what tick: they go within it, or somebody kept them.
    private val told = Notes<UUID, Told>(TOLD_MILLIS, System::currentTimeMillis)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleDestroy(event: VehicleDestroyEvent) = spills(event.vehicle, (event.attacker as? Player)?.uniqueId)

    /** A cart or a boat goes, and its chest falls out of it the moment it does. */
    fun spills(vehicle: Entity, actor: UUID?) {
        val contents = (vehicle as? InventoryHolder)?.inventory?.contents ?: return
        // One that was kept after all is never seen to go.
        told.sweep()
        told[vehicle.uniqueId] = Told(Bukkit.getCurrentTick(), System.currentTimeMillis())
        loot.landed(vehicle)
        val spot = spotOf(vehicle.location)
        for ((slot, stack) in contents.withIndex()) {
            val encoded = codec.encodeOrNull(stack) ?: continue
            origins.expect(
                EntitySlot(vehicle.uniqueId, slot),
                Cause.CONTAINER_BREAK_DROP,
                encoded.key,
                spot,
                encoded.count,
                actor,
                tag = vehicle.uniqueId,
            )
        }
    }

    // Ahead of the listener every birth is written by, which leaves these be: whose they are is known a moment later.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onSpawn(event: ItemSpawnEvent) {
        val item = event.entity
        val spill = ongoing() ?: begun(item)?.also(spilling::set) ?: return
        val stack = nmsView(item.itemStack).copy()
        spill.piles += Pile(item.takeUnless { event.isCancelled }, stack)
        if (!event.isCancelled) origins.accounted(item.uniqueId, stack.count)
    }

    // One whose cart was never seen to go is over: what fell in it came out of nowhere known.
    private fun ongoing(): Spill? {
        val spill = spilling.get() ?: return null
        if (insideSpill()) return spill
        spilling.remove()
        write(spill.piles, spill.piles.map { null }, null)
        return null
    }

    // The stack is walked only beside a cart, and none of those there has said it is going: it would be that one's.
    private fun begun(item: Item): Spill? {
        val pile = (item as CraftEntity).handle
        // By their kind: every item there is comes through here, and a list of all that lies around each would be long.
        val carts = CARTS.flatMap { pile.level().getEntitiesOfClass(it, pile.boundingBox.inflate(1.0)) }
            .map { it.bukkitEntity }.filter { fellFrom(item.location, it.location) }
        if (carts.isEmpty() || carts.any { told[it.uniqueId]?.tick == Bukkit.getCurrentTick() } || !insideSpill()) return null
        val first = nmsView(item.itemStack)
        return Spill(carts.associate { cart -> cart.uniqueId to Left(checkNotNull(cart.containerEntity()).itemStacks, first) })
    }

    // Inside the emptying of a cart that goes, and not of one that was refused before it ever stood in the world.
    private fun insideSpill() = StackWalker.getInstance().walk { frames ->
        val callers = frames.dropWhile { it.className != ContainerEntity::class.java.name || it.methodName != EMPTYING }
            .map { it.methodName }.toList()
        callers.isNotEmpty() && ADDING !in callers
    }

    // Before the listener that writes the end of an entity: that one's snapshot would find it empty.
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onGone(event: EntityRemoveFromWorldEvent) {
        val gone = event.entity
        val cart = gone.containerEntity() ?: return
        told.remove(gone.uniqueId)
        // Another one may be removed by whoever heard of a pile of the spilling one falling: that goes on.
        val spill = spilling.get()?.takeUnless { gone.uniqueId !in it.left && insideSpill() } ?: return
        spilling.remove()
        // Not the one that spilled, or only its chunk unloads: what is in it is its own.
        val left = spill.left[gone.uniqueId]?.takeIf { (gone as CraftEntity).handle.removalReason?.shouldDestroy() == true }
        if (left == null) write(spill.piles, spill.piles.map { null }, null) else emptied(gone, cart, left, spill.piles)
    }

    private fun emptied(gone: Entity, cart: ContainerEntity, left: Left, piles: List<Pile>) {
        val held = left.refilled()
        val slots = cart.itemStacks
        held.forEachIndexed { i, stack -> slots[i] = stack.copy() }
        loot.landed(gone)
        ending(gone)
        slots.clear()
        write(piles, slotsOf(held, piles.map { it.stack }), gone.uniqueId)
    }

    private fun write(piles: List<Pile>, from: List<Int?>, cart: UUID?) {
        for ((pile, slot) in piles.zip(from)) {
            val item = pile.item ?: continue
            val out = if (slot == null || cart == null) null else EntitySlot(cart, slot)
            codec.encodeOrNull(item.itemStack)?.let { origins.born(item.uniqueId, out, it.key, it.count, tag = cart ?: item.uniqueId) }
        }
    }

    private fun Entity.containerEntity() = (this as? CraftEntity)?.handle as? ContainerEntity
}

// Told of and gone within one tick, however long that is.
private const val TOLD_MILLIS = 60_000L

// Where the game empties a cart or a boat that goes, and where it asks of anything new whether it may stand in the world.
private const val EMPTYING = "chestVehicleRemoved"
private const val ADDING = "doEntityAddEventCalling"

// Every kind of [ContainerEntity].
private val CARTS = listOf<Class<out NmsEntity>>(AbstractMinecartContainer::class.java, AbstractChestBoat::class.java)

/** The game drops a chest's piles within the block the cart stands in, each turned its own way. */
internal fun fellFrom(pile: Location, cart: Location) = pile.toWorldBlock() == cart.toWorldBlock()

/** What was left in the [slots] of a cart once the [first] pile had fallen out of it. */
internal class Left(slots: List<NmsItemStack>, first: NmsItemStack) {
    private val stacks = slots.map { it.copy() }
    private val first = first.copy()

    // A stack that went whole leaves itself behind, of none, in its slot. One a player had out earlier does as well: of the
    // same thing it is taken for this one, and only the slot is wrong then.
    private val emptied = slots.takeWhile { it.isEmpty }.indexOfLast { NmsItemStack.isSameItemSameComponents(asOne(it), first) }

    // What it was a stack of is told only while it counts for something.
    private fun asOne(stack: NmsItemStack): NmsItemStack {
        if (stack === NmsItemStack.EMPTY) return stack
        stack.count = 1
        return stack.copy().also { stack.count = 0 }
    }

    /** What the cart held before that pile fell. */
    fun refilled(): List<NmsItemStack> {
        val slot = if (emptied >= 0) emptied else maxOf(stacks.indexOfFirst { !it.isEmpty }, 0)
        return stacks.mapIndexed { i, stack -> if (i == slot) first.copyWithCount(first.count + stack.count) else stack }
    }
}

/** The slot each of [piles] fell out of, in the order they fell; null for one that was in none. */
internal fun slotsOf(held: List<NmsItemStack>, piles: List<NmsItemStack>): List<Int?> {
    val left = held.map { it.copy() }
    return piles.map { pile ->
        val slot = left.indexOfFirst { NmsItemStack.isSameItemSameComponents(it, pile) }.takeIf { it >= 0 }
        slot?.also { left[it].shrink(pile.count) }
    }
}
