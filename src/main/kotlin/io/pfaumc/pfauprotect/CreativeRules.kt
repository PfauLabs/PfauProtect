package io.pfaumc.pfauprotect

import com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent
import io.papermc.paper.event.player.PlayerPickBlockEvent
import io.papermc.paper.event.player.PlayerPickItemEvent
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.EntityPlaceEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.entity.PlayerLeashEntityEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.inventory.PrepareItemCraftEvent
import org.bukkit.event.player.PlayerArmorStandManipulateEvent
import org.bukkit.event.player.PlayerAttemptPickupItemEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerPickupArrowEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerShearEntityEvent
import org.bukkit.event.vehicle.VehicleDamageEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.event.vehicle.VehicleEnterEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The first word of a command line, without the slash and a namespace, lowercased. */
internal fun commandName(line: String): String = line.trimStart('/', ' ').substringBefore(' ').substringAfter(':').lowercase()

internal fun commandAllowed(line: String, whitelist: Set<String>): Boolean = commandName(line) in whitelist

// What a restricted player may still use with the right mouse button.
private val USABLE = setOf(Material.LEVER, Material.REPEATER, Material.COMPARATOR, Material.DAYLIGHT_DETECTOR, Material.BELL)

private fun usable(type: Material) =
    type in USABLE || Tag.DOORS.isTagged(type) || Tag.TRAPDOORS.isTagged(type) || Tag.FENCE_GATES.isTagged(type) ||
        Tag.BUTTONS.isTagged(type) || Tag.ALL_SIGNS.isTagged(type)

// Passive refusals (a pickup, a hit) are silent; the player acted on purpose in the others.
private fun refuseQuietly(event: Cancellable, entity: Entity?) {
    if (entity is Player && restricted(entity)) event.isCancelled = true
}

private const val MESSAGE_GAP_MILLIS = 1000

/** One message a second per player, however many events a click makes. */
class Refusals {
    private val told = ConcurrentHashMap<UUID, Long>()

    fun due(player: Player): Boolean {
        val now = System.currentTimeMillis()
        return told.merge(player.uniqueId, now) { was, _ -> if (now - was >= MESSAGE_GAP_MILLIS) now else was } == now
    }

    fun forget(player: Player) {
        told.remove(player.uniqueId)
    }
}

/**
 * Whatever is not explicitly allowed is denied: a restricted player holds only plain allowed blocks, places
 * them, and touches nothing else (see `.planning/SPEC-creative.md`). This half is the items and the commands.
 */
class CreativeItems(private val allowed: Set<Material>, private val refusals: Refusals) : Listener {
    @EventHandler
    fun onQuit(event: PlayerQuitEvent) = refusals.forget(event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCreativeSet(event: InventoryCreativeEvent) {
        val player = event.whoClicked as? Player ?: return
        if (!restricted(player)) return
        val asked = event.cursor
        when {
            // The client throwing a stack out of the creative screen.
            // Before the stash the slots still hold the survival inventory, and a creative copy of it would be stashed too.
            event.slotType == InventoryType.SlotType.OUTSIDE || stashPending(player) -> event.isCancelled = true
            asked.isEmpty -> Unit
            asked.type !in allowed -> {
                event.isCancelled = true
                if (refusals.due(player)) player.say("That block is not available in creative mode.")
            }
            // A fresh stack carries no container contents, block data, name or lore.
            else -> event.cursor = ItemStack(asked.type, asked.amount.coerceIn(1, asked.type.maxStackSize))
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPick(event: PlayerPickItemEvent) {
        if (!restricted(event.player)) return
        // A pick before the stash would be stashed with the survival inventory.
        val block = (event as? PlayerPickBlockEvent)?.block?.takeUnless { stashPending(event.player) }
        if (block == null || event.isIncludeData || block.type !in allowed) event.isCancelled = true
    }

    // The authoritative gate: whatever got into the hand, only a plain allowed block goes into the world.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        val player = event.player
        val hand = event.itemInHand
        if (!restricted(player) || (hand.type in allowed && hand.isSimilar(ItemStack(hand.type)))) return
        event.isCancelled = true
        if (refusals.due(player)) player.say("That block is not available in creative mode.")
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        if (!restricted(event.player)) return
        event.isCancelled = true
        if (refusals.due(event.player)) event.player.say("That is not available in creative mode.")
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onDeath(event: PlayerDeathEvent) {
        if (!restricted(event.entity)) return
        event.keepInventory = true
        event.drops.clear()
        event.droppedExp = 0
    }

    // The player's own inventory opens on the client with no event, so every event here is somebody else's window.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        val player = event.player as? Player ?: return
        if (!restricted(player)) return
        event.isCancelled = true
        if (refusals.due(player)) player.say("That is not available in creative mode.")
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onPrepareCraft(event: PrepareItemCraftEvent) {
        if ((event.view.player as? Player)?.let(::restricted) == true) event.inventory.result = null
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCraft(event: CraftItemEvent) = refuseQuietly(event, event.whoClicked)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        val player = event.player
        if (!restricted(player) || commandAllowed(event.message, Settings.creativeCommands)) return
        event.isCancelled = true
        if (refusals.due(player)) player.say("That command is not available in creative mode.")
    }
}

/** Pickups, right clicks on blocks, buckets and projectiles. */
class CreativeWorld : Listener {
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onAttemptPickup(event: PlayerAttemptPickupItemEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) = refuseQuietly(event, event.entity)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onArrow(event: PlayerPickupArrowEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onExperience(event: PlayerPickupExperienceEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH)
    fun onUse(event: PlayerInteractEvent) {
        val block = event.clickedBlock ?: return
        if (event.action != Action.RIGHT_CLICK_BLOCK || !restricted(event.player) || usable(block.type)) return
        // Placing against the block still works: only what the block itself does is refused.
        event.setUseInteractedBlock(Event.Result.DENY)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLaunch(event: ProjectileLaunchEvent) = refuseQuietly(event, event.entity.shooter as? Entity)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) = refuseQuietly(event, event.player)
}

/** Everything that touches an entity. */
class CreativeEntities : Listener {
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityUse(event: PlayerInteractEntityEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onStand(event: PlayerArmorStandManipulateEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: EntityDamageByEntityEvent) {
        val damager = event.damager
        refuseQuietly(event, if (damager is Projectile) damager.shooter as? Entity else damager)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHangingBreak(event: HangingBreakByEntityEvent) = refuseQuietly(event, event.remover)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleDamage(event: VehicleDamageEvent) = refuseQuietly(event, event.attacker)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleDestroy(event: VehicleDestroyEvent) = refuseQuietly(event, event.attacker)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleEnter(event: VehicleEnterEvent) = refuseQuietly(event, event.entered)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityPlace(event: EntityPlaceEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLeash(event: PlayerLeashEntityEvent) = refuseQuietly(event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onShear(event: PlayerShearEntityEvent) = refuseQuietly(event, event.player)
}
