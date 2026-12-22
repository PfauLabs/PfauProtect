package io.pfaumc.pfauprotect

import com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent
import io.papermc.paper.event.player.PlayerPickBlockEvent
import io.papermc.paper.event.player.PlayerPickItemEvent
import org.bukkit.Material
import org.bukkit.configuration.ConfigurationSection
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
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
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

/**
 * The block rules of `creative.blocks` in config.yml. Every entry is a material name, a `#tag` of blocks or a
 * glob with `*`; the defaults live in the file, so the code holds no list of its own.
 */
data class BlockRules(
    val deny: List<String>,
    val denyFalling: Boolean,
    val functional: List<String>,
    val plainBlockEntities: List<String>,
    val allowFunctional: List<String>,
)

internal fun blockRules(config: ConfigurationSection) = BlockRules(
    config.getStringList("creative.blocks.deny"),
    config.getBoolean("creative.blocks.deny-falling", true),
    config.getStringList("creative.blocks.functional"),
    config.getStringList("creative.blocks.plain-block-entities"),
    config.getStringList("creative.blocks.allow-functional"),
)

/** The first word of a command line, without the slash and a namespace, lowercased. */
internal fun commandName(line: String): String = line.trimStart('/', ' ').substringBefore(' ').substringAfter(':').lowercase()

internal fun commandAllowed(line: String, whitelist: Set<String>): Boolean = commandName(line) in whitelist

// Passive refusals (a pickup, a hit) are silent; the player acted on purpose in the others.
// `rule` is the key under `creative.refuse` in config.yml.
private fun refuseQuietly(rule: String, event: Cancellable, entity: Entity?) {
    if (Settings.refuses(rule) && entity is Player && restricted(entity)) event.isCancelled = true
}

private const val MESSAGE_GAP_MILLIS = 1000

/** One message a second per player, however many events a click makes. */
class Refusals {
    private val told = ConcurrentHashMap<UUID, Long>()

    fun due(player: Player): Boolean {
        val now = System.currentTimeMillis()
        var due = false
        // Compared by the flag, not by the stored time: two events in one millisecond store the same value.
        told.compute(player.uniqueId) { _, was ->
            if (was == null || now - was >= MESSAGE_GAP_MILLIS) {
                due = true
                now
            } else {
                was
            }
        }
        return due
    }

    /** Says [text] unless [due] says one went out a second ago; the text is built only when it is said. */
    inline fun tell(player: Player, text: () -> String) {
        if (due(player)) player.say(text())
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
            // Before the stash the slots still hold the survival inventory, and a creative copy of it would be stashed too.
            stashPending(player) -> event.isCancelled = true
            // The client throwing a stack out of the creative screen, unless dropping is allowed.
            event.slotType == InventoryType.SlotType.OUTSIDE && Settings.refuses("drop") -> event.isCancelled = true
            asked.isEmpty -> Unit
            asked.type !in allowed -> {
                event.isCancelled = true
                refusals.tell(player) { Texts.creativeBlockRefused }
            }
            // A fresh stack carries no container contents, block data, name or lore.
            else -> event.cursor = ItemStack(asked.type, asked.amount.coerceIn(1, asked.type.maxStackSize))
        }
    }

    // A middle-click clone puts a copy on the cursor, and before the stash the stash takes the cursor with the
    // survival inventory: the copy would come back out of it.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onClone(event: InventoryClickEvent) {
        if (event.action != InventoryAction.CLONE_STACK) return
        val player = event.whoClicked as? Player ?: return
        if (stashPending(player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPick(event: PlayerPickItemEvent) {
        if (!restricted(event.player)) return
        // A pick before the stash would be stashed with the survival inventory.
        val block = (event as? PlayerPickBlockEvent)?.block?.takeUnless { stashPending(event.player) }
        // The item the block gives, not its type: a wall torch or a wall sign is picked as the torch or the sign.
        if (block == null || event.isIncludeData || block.blockData.placementMaterial !in allowed) event.isCancelled = true
    }

    // The authoritative gate: whatever got into the hand, only a plain allowed block goes into the world.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        val player = event.player
        val hand = event.itemInHand
        if (!restricted(player) || (hand.type in allowed && hand.isSimilar(ItemStack(hand.type)))) return
        event.isCancelled = true
        refusals.tell(player) { Texts.creativeBlockRefused }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        if (!Settings.refuses("drop") || !restricted(event.player)) return
        event.isCancelled = true
        refusals.tell(event.player) { Texts.creativeRefused }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onDeath(event: PlayerDeathEvent) {
        if (!Settings.refuses("death-drops") || !restricted(event.entity)) return
        event.keepInventory = true
        event.drops.clear()
        event.droppedExp = 0
    }

    // The player's own inventory opens on the client with no event, so every event here is somebody else's window.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        val player = event.player as? Player ?: return
        if (!Settings.refuses("containers") || !restricted(player)) return
        event.isCancelled = true
        refusals.tell(player) { Texts.creativeRefused }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onPrepareCraft(event: PrepareItemCraftEvent) {
        if (Settings.refuses("crafting") && (event.view.player as? Player)?.let(::restricted) == true) event.inventory.result = null
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCraft(event: CraftItemEvent) = refuseQuietly("crafting", event, event.whoClicked)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        val player = event.player
        if (!Settings.refuses("commands") || !restricted(player) || commandAllowed(event.message, Settings.creativeCommands)) return
        event.isCancelled = true
        refusals.tell(player) { tr("That command is not available in creative mode.", "Эта команда недоступна в творческом режиме.") }
    }
}

/** Pickups, right clicks on blocks, buckets and projectiles. */
class CreativeWorld(private val usable: Set<Material>) : Listener {
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onAttemptPickup(event: PlayerAttemptPickupItemEvent) = refuseQuietly("pickup", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) = refuseQuietly("pickup", event, event.entity)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onArrow(event: PlayerPickupArrowEvent) = refuseQuietly("pickup", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onExperience(event: PlayerPickupExperienceEvent) = refuseQuietly("pickup", event, event.player)

    @EventHandler(priority = EventPriority.HIGH)
    fun onUse(event: PlayerInteractEvent) {
        val block = event.clickedBlock ?: return
        if (event.action != Action.RIGHT_CLICK_BLOCK || !Settings.refuses("block-use")) return
        if (!restricted(event.player) || block.type in usable || !interactable(block.type)) return
        // A denied block makes the server skip the item as well, so a block with no use of its own (stone) is left
        // alone, or nothing could be placed on it; nor is a sneak with something in hand, which vanilla sends straight
        // to the item. Placing against a chest therefore takes a sneak, as it always does.
        if (event.player.isSneaking && event.item != null) return
        event.setUseInteractedBlock(Event.Result.DENY)
    }

    // Whether right-clicking the block does something of its own: a chest, a pot, a composter, not stone.
    @Suppress("DEPRECATION") // Material.isInteractable is the only block-level answer the API has.
    private fun interactable(type: Material) = type.isInteractable

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLaunch(event: ProjectileLaunchEvent) = refuseQuietly("projectiles", event, event.entity.shooter as? Entity)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) = refuseQuietly("buckets", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) = refuseQuietly("buckets", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) = refuseQuietly("buckets", event, event.player)
}

/** Everything that touches an entity. */
class CreativeEntities : Listener {
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityUse(event: PlayerInteractEntityEvent) = refuseQuietly("entities", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onStand(event: PlayerArmorStandManipulateEvent) = refuseQuietly("entities", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: EntityDamageByEntityEvent) {
        val damager = event.damager
        refuseQuietly("entities", event, if (damager is Projectile) damager.shooter as? Entity else damager)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHangingBreak(event: HangingBreakByEntityEvent) = refuseQuietly("entities", event, event.remover)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleDamage(event: VehicleDamageEvent) = refuseQuietly("entities", event, event.attacker)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleDestroy(event: VehicleDestroyEvent) = refuseQuietly("entities", event, event.attacker)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleEnter(event: VehicleEnterEvent) = refuseQuietly("entities", event, event.entered)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityPlace(event: EntityPlaceEvent) = refuseQuietly("entities", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLeash(event: PlayerLeashEntityEvent) = refuseQuietly("entities", event, event.player)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onShear(event: PlayerShearEntityEvent) = refuseQuietly("entities", event, event.player)
}
