package io.pfaumc.pfauprotect.capture.item

import io.pfaumc.pfauprotect.capture.block.lootIsFiled
import io.pfaumc.pfauprotect.capture.block.rollLoot
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import org.bukkit.Bukkit
import org.bukkit.block.Chest
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.event.world.LootGenerateEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Files what a loot table brought into a chest, a pot or a cart. */
class LootListener(
    private val plugin: Plugin,
    private val codec: ItemFormCodec,
    private val sink: (List<Transfer>) -> Unit,
) : Listener {
    // Structure loot has no earlier existence to move from, so without this every naturally generated
    // chest hands out items that were never received and can never balance.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLootGenerate(event: LootGenerateEvent) {
        if (!plugin.isEnabled || lootIsFiled()) return
        val holder = event.inventoryHolder
        val block = (holder as? BlockInventoryHolder)?.block
        val generated = event.loot.mapNotNull { codec.stackOf(it) }
        if (generated.isEmpty()) return
        // Vault and trial rewards roll per player on purpose, so who triggered the table is what tells
        // a legitimate second helping apart from an item appearing twice.
        val actor = (event.entity as? Player)?.uniqueId
        // The table shuffles its result into slots only after this event returns, so which slot each
        // stack landed in is knowable a tick later and from the container itself, not from the list.
        if (block != null) {
            Bukkit.getRegionScheduler().run(plugin, block.location) {
                val state = block.state
                // One half of a double chest has a table and slots of its own.
                val inventory = (state as? Chest)?.blockInventory ?: (state as? BlockInventoryHolder)?.inventory
                if (inventory != null) recordLoot(inventory, generated, actor) { slot -> containerAt(block, slot) }
            }
        } else if (holder is Entity) {
            // A chest that rides: a cart's or a boat's.
            rolled[holder.uniqueId] = Rolled(generated, actor)
            holder.scheduler.run(plugin, { landed(holder) }, { landed(holder) }) ?: landed(holder)
        }
    }

    private class Rolled(val loot: List<Stack>, val actor: UUID?)

    // What was rolled into a cart and is not in its slots yet.
    private val rolled = ConcurrentHashMap<UUID, Rolled>()

    /** What was last rolled into a cart is in its slots by now: a tick later, or as it goes before that. */
    internal fun landed(cart: Entity) {
        val got = rolled.remove(cart.uniqueId) ?: return
        val inventory = (cart as InventoryHolder).inventory
        recordLoot(inventory, got.loot, got.actor, containerHolders(inventory))
    }

    internal fun recordLoot(inventory: Inventory, generated: List<Stack>, actor: UUID?, at: ((slot: Int) -> Holder)?) {
        if (at == null) return
        val pending = HashMap<ItemKey, Int>()
        for (stack in generated) pending.merge(stack.key, stack.count, Int::plus)
        val timestamp = System.currentTimeMillis()
        val born = { slot: Int, key: ItemKey, qty: Int ->
            sink(listOf(Transfer(Cause.LOOT_GENERATE, Void, at(slot), key, qty, timestamp, actor = actor)))
        }
        for (slot in 0 until inventory.size) {
            val found = codec.stackOf(inventory.getItem(slot)) ?: continue
            val left = pending[found.key] ?: 0
            val qty = minOf(left, found.count)
            if (qty > 0) {
                pending[found.key] = left - qty
                born(slot, found.key, qty)
            }
        }
        // Out of it already: the hopper whose look rolled the loot took the first of it along. Of more than there was room for,
        // the rest never was.
        if ((0 until inventory.size).none { codec.stackOf(inventory.getItem(it)) == null }) return
        for ((key, qty) in pending) if (qty > 0) born(0, key, qty)
    }

    // Broken unopened, a cart or a boat rolls its loot as it falls out, with nothing to say whose it was, and its snapshot
    // would come back with the table still to be rolled. Registered before the handlers that read it, and no sooner than they
    // hear of it: one somebody still refuses to have broken keeps its loot.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleBreaks(event: VehicleDestroyEvent) = rolls(event.vehicle, (event.attacker as? Player)?.uniqueId)

    /** Rolls the loot of a cart or a boat about to go, if it has any still to roll. */
    fun rolls(vehicle: Entity, actor: UUID?) {
        if (!rollLoot((vehicle as CraftEntity).handle)) return
        val inventory = (vehicle as InventoryHolder).inventory
        val rolled = inventory.contents.mapNotNull { codec.stackOf(it) }
        recordLoot(inventory, rolled, actor, containerHolders(inventory))
    }
}
