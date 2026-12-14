package io.pfaumc.pfauprotect.command

import io.papermc.paper.event.entity.EntityBreakByEntityEvent
import io.pfaumc.pfauprotect.TARGET_RANGE
import io.pfaumc.pfauprotect.attribution.typeOf
import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.Container
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.vehicle.VehicleDamageEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.util.RayTraceResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

class Inspector(private val lookups: Lookups) : Listener {
    private val enabled = ConcurrentHashMap.newKeySet<UUID>()

    // What each player last asked about and when: a held click repeats, and each repeat was a whole answer.
    private val last = ConcurrentHashMap<UUID, Pair<Any, Long>>()

    // The place each player last clicked and the question asked of it, which /pp i page asks again at another page.
    // ponytail: the last click only; an arrow under an older answer is refused rather than paging another place, which
    // a hidden heading would not tell apart. Keep a few per player if clicking again gets in the way.
    private val shown = ConcurrentHashMap<UUID, Pair<LookupTarget, LookupQuery>>()

    // Names each click for its arrows. Started at random rather than at zero or the clock, so an arrow left in chat
    // from before a restart names no click of this run, whatever the clock did.
    private val clicks = AtomicLong(ThreadLocalRandom.current().nextLong(Long.MAX_VALUE / 2))

    fun toggle(player: Player, desired: Boolean?): Boolean {
        val next = desired ?: (player.uniqueId !in enabled)
        if (next) enabled += player.uniqueId else enabled -= player.uniqueId
        return next
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.player.uniqueId !in enabled) return
        val aim = clicked(event) ?: return
        if (again(event.player, aim.first.location to aim.second.part)) return
        val player = event.player
        val (target, choice) = aim
        // The moment is pinned here, as the page buttons of a lookup pin it: rows written since would shift every page.
        val query = LookupQuery(part = choice.part, click = clicks.incrementAndGet(), asOf = System.currentTimeMillis())
        val asked = lookupTargetAt(target) to query
        shown[player.uniqueId] = asked
        lookups.run(player, asked.first, asked.second)
    }

    private fun again(player: Player, what: Any): Boolean {
        val now = System.currentTimeMillis()
        val before = last.put(player.uniqueId, what to now)
        return before != null && before.first == what && now - before.second < REPEAT_MILLIS
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        if (event.player.uniqueId !in enabled || event.hand != EquipmentSlot.HAND) return
        event.isCancelled = true
        inspect(event.player, event.rightClicked)
    }

    // A frame, a stand or an end crystal hit while inspecting is asked about rather than broken, or set off.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onHit(event: EntityDamageByEntityEvent) {
        val player = event.damager as? Player ?: return
        if (player.uniqueId !in enabled) return
        // A mob or a player is fought as usual: an inspector who could not hit back would be defenceless.
        if (!spared(event.entity)) return
        event.isCancelled = true
        inspect(player, event.entity)
    }

    // Whatever is fixed to a block breaks on the hit without being damaged first, an empty frame among them. A frame,
    // a painting or a leash knot says so as a Hanging; a cushion, which is none, through Paper's own event.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onHangingHit(event: HangingBreakByEntityEvent) {
        val player = event.remover as? Player ?: return
        if (player.uniqueId !in enabled) return
        event.isCancelled = true
        inspect(player, event.entity)
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onBreak(event: EntityBreakByEntityEvent) {
        val player = event.remover as? Player ?: return
        if (player.uniqueId !in enabled) return
        event.isCancelled = true
        inspect(player, event.entity)
    }

    // A minecart or a boat takes its hits through an event of its own.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onVehicleHit(event: VehicleDamageEvent) {
        val player = event.attacker as? Player ?: return
        if (player.uniqueId !in enabled) return
        event.isCancelled = true
        inspect(player, event.vehicle)
    }

    private fun inspect(player: Player, entity: Entity) {
        if (again(player, entity.uniqueId)) return
        shown -= player.uniqueId
        lookups.entity(player, entity.uniqueId, typeOf(entity), lookupTargetAt(entity.location))
    }

    /**
     * Another [page] of [click], which an arrow carries; false when that is not the player's last click on a block.
     */
    fun page(player: Player, page: Int, click: Long): Boolean {
        val (target, query) = shown[player.uniqueId]?.takeIf { it.second.click == click } ?: return false
        lookups.run(player, target, query.copy(page = page))
        return true
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        enabled -= event.player.uniqueId
        last -= event.player.uniqueId
        shown -= event.player.uniqueId
    }
}

private const val REPEAT_MILLIS = 1_000L

/**
 * Which button an action is, left or right; null for one the inspector leaves alone. Air actions only count in
 * spectator mode: a survival swing at a mob fires LEFT_CLICK_AIR and would flood lookups, and a survival right click in
 * air is eating.
 */
private fun leftOf(action: Action, spectator: Boolean): Boolean? = when (action) {
    Action.LEFT_CLICK_BLOCK -> true
    Action.RIGHT_CLICK_BLOCK -> false
    Action.LEFT_CLICK_AIR -> true.takeIf { spectator }
    Action.RIGHT_CLICK_AIR -> false.takeIf { spectator }
    else -> null
}

/**
 * Whether an inspector's hit on [entity] is a question rather than a blow: anything but a living mob or player, or a
 * shot, which is hit to send it back.
 */
internal fun spared(entity: Entity): Boolean = entity is ArmorStand || entity !is LivingEntity && entity !is Projectile

private const val STEP = 0.05

// The block an inspector's click asks about and what it asks, the click taken from the world on the way.
private fun clicked(event: PlayerInteractEvent): Pair<Block, Choice>? {
    val left = leftOf(event.action, event.player.gameMode == GameMode.SPECTATOR) ?: return null
    // A block click is ours even when the ray finds nothing: else the torch meant for inspection gets broken.
    if (event.clickedBlock != null) event.isCancelled = true
    // A right click reports once per hand; the off-hand pass would double every lookup.
    if (!left && event.hand != EquipmentSlot.HAND) return null
    return aimed(event.player, left, event.player.gameMode == GameMode.SPECTATOR)?.also { event.isCancelled = true }
}

// Our own ray rather than the event's block: a spectator inside terrain gets the block that holds the eye from the
// vanilla one, and may produce only AIR actions at all.
private fun aimed(player: Player, left: Boolean, spectator: Boolean): Pair<Block, Choice>? {
    val hit = sight(player)
    val block = hit?.hitBlock ?: return null
    val kind = when {
        block.state is Container -> HitKind.CONTAINER
        answersRightClick(block.type) -> HitKind.INTERACTABLE
        else -> HitKind.OTHER
    }
    val choice = choose(left, spectator, kind)
    val face = hit.hitBlockFace
    val target = if (!choice.inFront) block else face?.let(block::getRelative)
    return target?.let { it to choice }
}

// A spectator sees through the block the camera is in, so the ray starts where it leaves that one block;
// the next solid block, a chest against the wall, is what they look at.
private fun sight(player: Player): RayTraceResult? {
    val direction = player.eyeLocation.direction
    val start = player.eyeLocation.clone()
    var travelled = 0.0
    val inside = start.block
    if (!inside.isPassable) {
        while (start.block == inside && travelled < TARGET_RANGE) {
            start.add(direction.clone().multiply(STEP))
            travelled += STEP
        }
    }
    return player.world.rayTraceBlocks(start, direction, TARGET_RANGE - travelled, FluidCollisionMode.NEVER, false)
}

/**
 * A block a hand works by a right click and which is less than a full cube: a statue, a door, a lever, a sign. It is
 * asked about itself, for the place in front of it holds none of that. A full cube is the ground and the walls too,
 * where a right click asks about what stood on it, and the cube itself is a left click away: a crafting table or a
 * note block keeps asking about the place in front.
 *
 * Paper calls its reading inexact, since it only sees whether the block's class takes a click at all: a pumpkin
 * answers only shears, and is a full cube anyway.
 */
@Suppress("DEPRECATION") // isInteractable, deprecated as inexact: see above
internal fun answersRightClick(type: Material): Boolean {
    val block = type.asBlockType() ?: return false
    return block.isInteractable && !block.isOccluding
}

enum class HitKind { CONTAINER, INTERACTABLE, OTHER }

/** What a click asks about: the block hit or the place in front of its face, and which part of it. */
data class Choice(val inFront: Boolean, val part: Part)

fun choose(left: Boolean, spectator: Boolean, kind: HitKind): Choice = when {
    left -> Choice(false, if (kind == HitKind.CONTAINER) Part.BLOCK else Part.ALL)
    spectator -> Choice(false, Part.ALL)
    kind == HitKind.CONTAINER -> Choice(false, Part.CONTENTS)
    kind == HitKind.INTERACTABLE -> Choice(false, Part.ALL)
    else -> Choice(true, Part.ALL)
}
