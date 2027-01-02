package io.pfaumc.pfauprotect.capture.item
import io.papermc.paper.event.entity.EntityDamageItemEvent
import io.pfaumc.pfauprotect.capture.block.SPAWN_REACH
import io.pfaumc.pfauprotect.capture.block.SpawnOrigins
import io.pfaumc.pfauprotect.capture.block.Spot
import io.pfaumc.pfauprotect.capture.block.TickCoalescer
import io.pfaumc.pfauprotect.capture.block.firedBy
import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.block.spotOf
import io.pfaumc.pfauprotect.capture.block.toWorldBlock
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.craftbukkit.CraftEquipmentSlot
import org.bukkit.craftbukkit.inventory.CraftInventory
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.AbstractArrow
import org.bukkit.entity.AbstractHorse
import org.bukkit.entity.AbstractNautilus
import org.bukkit.entity.Allay
import org.bukkit.entity.Armadillo
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Boat
import org.bukkit.entity.Cat
import org.bukkit.entity.Chicken
import org.bukkit.entity.Entity
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.Goat
import org.bukkit.entity.Item
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Minecart
import org.bukkit.entity.Piglin
import org.bukkit.entity.Player
import org.bukkit.entity.Sniffer
import org.bukkit.entity.SulfurCube
import org.bukkit.entity.Turtle
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockDispenseLootEvent
import org.bukkit.event.block.BlockShearEntityEvent
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDropItemEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntitySpawnEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.EntityUnleashEvent
import org.bukkit.event.entity.PiglinBarterEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerHarvestBlockEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerShearEntityEvent
import org.bukkit.event.vehicle.VehicleCreateEvent
import org.bukkit.inventory.InventoryHolder
import org.bukkit.persistence.PersistentDataType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.world.entity.EquipmentSlot as NmsEquipmentSlot
import org.bukkit.inventory.EquipmentSlot as BukkitEquipmentSlot
import org.bukkit.inventory.ItemStack as BukkitItemStack

// A mob's drops scatter around where it died, and a big one is wider than a block.
private const val DEATH_REACH = 3.0

// Where a vault or a trial spawner throws its reward, a little in front of the block.
private const val REWARD_REACH = 3.0

// The slots of a mob the ledger booked an item into, each with the form it booked. Kept on the entity
// for the same reason an arrow keeps its mark: a zombie holding a picked-up sword is saved with its
// chunk, and what it drops after the next start still has to come out of the slot it went into.
// The form and not the count. A mob picks up one stack into one slot and gives it up whole.
private val HELD_KEYS = Array(ENTITY_ITEM_SLOT + 1) { NamespacedKey("pfauprotect", "held_$it") }

// The item an entity was placed from — a boat, a stand, a frame — kept apart from anything it wears.
internal const val ENTITY_ITEM_SLOT = 16

// A horse's window numbers its own slots — saddle, body armour, then the chest of a donkey or a llama —
// while a saddle put on with a click is booked by its equipment slot. The window is turned into the
// equipment numbering so both name one slot, and the chest goes above the entity's own item slot.
internal fun horseSlot(window: Int): Int = when (window) {
    0 -> NmsEquipmentSlot.SADDLE.ordinal
    1 -> NmsEquipmentSlot.BODY.ordinal
    else -> ENTITY_ITEM_SLOT + window - 1
}

/** A horse or a nautilus: its window shows what it wears, and a horse's its chest too. */
internal fun hasMountWindow(entity: Entity) = entity is AbstractHorse || entity is AbstractNautilus

internal fun slotIndex(slot: BukkitEquipmentSlot): Int = CraftEquipmentSlot.getNMS(slot).ordinal

// How many of the form an equipment slot holds right now; nothing for a slot that is not equipment,
// such as the item a stand was placed from.
internal fun ItemFormCodec.holding(mob: LivingEntity, slot: Int, form: ByteArray): Int? {
    val equipped = NmsEquipmentSlot.entries.getOrNull(slot)?.let(CraftEquipmentSlot::getSlot) ?: return null
    val live = encodeOrNull(mob.equipment?.getItem(equipped)) ?: return null
    return live.count.takeIf { live.form.contentEquals(form) }
}

private val HELD_SLOTS = 0..ENTITY_ITEM_SLOT

internal fun bookHeld(entity: Entity, slot: Int, form: ByteArray) {
    entity.persistentDataContainer.set(HELD_KEYS[slot], PersistentDataType.BYTE_ARRAY, form)
}

internal fun heldBy(entity: Entity): Map<Int, ByteArray> {
    val data = entity.persistentDataContainer
    if (data.isEmpty) return emptyMap()
    return HELD_SLOTS.mapNotNull { slot -> data.get(HELD_KEYS[slot], PersistentDataType.BYTE_ARRAY)?.let { slot to it } }
        .toMap()
}

/** What an entity saved on an older game was booked with is compared with the items of this one. */
internal fun renewHeld(entity: Entity, current: (ByteArray) -> ByteArray) {
    for ((slot, form) in heldBy(entity)) current(form).let { if (!it.contentEquals(form)) bookHeld(entity, slot, it) }
}

internal fun unbookHeld(entity: Entity, slot: Int) {
    entity.persistentDataContainer.remove(HELD_KEYS[slot])
}

// Laid, dug up, shed or brought as a present: the animal made it, nobody put it in.
internal fun giftFrom(entity: Entity) =
    entity is Chicken || entity is Cat || entity is Sniffer || entity is Armadillo || entity is Turtle || entity is Goat

// Takes what a player hands it as its own to keep, rather than wearing it as gear.
internal fun takesHandedItem(entity: Entity) = entity is Allay || entity is Piglin || entity is SulfurCube

/**
 * Whether wear of this much breaks the item. A mob's own gear wears down only where the game makes it,
 * as wolf armour does under the hits the wolf would have taken, and breaks away with no drop and no
 * event of its own.
 */
internal fun wornThrough(item: BukkitItemStack, damage: Int): Boolean {
    val stack = CraftItemStack.unwrap(item)
    return stack.isDamageableItem && stack.damageValue + damage >= stack.maxDamage
}

internal fun heldSlotOf(held: Map<Int, ByteArray>, form: ByteArray): Int? = held.entries.firstOrNull { it.value.contentEquals(form) }?.key

/**
 * Whether a dying mob's drop of a booked form is what the slot held. Its own loot can be that form too
 * and falls before its equipment; when a later drop of the form has the count the slot still holds,
 * that one is the slot's.
 */
internal fun heldDrop(need: Int, holding: Int?, later: List<Int>): Boolean = holding == null || holding == need || holding !in later

/**
 * The slot a dropped form comes out of: what the entity still books, or, once it has been removed,
 * what it booked when it went. A slot taken from the removed entity's list is gone from it, so the
 * rest can be written off afterwards as what nothing dropped.
 */
internal fun claimHeld(live: Map<Int, ByteArray>, gone: MutableMap<Int, ByteArray>?, form: ByteArray): Int? =
    heldSlotOf(live, form) ?: gone?.let { removed -> heldSlotOf(removed, form)?.also { removed.remove(it) } }

// A drop by a player, an arrow or a falling block already broken on landing is booked by another capture.
private fun bookedElsewhere(entity: Entity) = entity is Player || entity is AbstractArrow || entity is FallingBlock && !entity.isValid

// A death as its drops are expected under it: who died, where it fell and who killed it.
private class Death(val mob: LivingEntity, val spot: Spot, val killer: UUID?)

// What falls out of a living mob that is not dying, and everything that falls out of one that is. The
// drops of a death never pass through the drop event — they are handed out after the death event — so
// the death has to leave its notes by where the mob fell.
class MobItemListener(
    private val codec: ItemFormCodec,
    private val pending: TickCoalescer,
    private val origins: SpawnOrigins,
    private val inventories: MobInventories,
    // Runs a task on the region of the location a tick later.
    private val later: (Location, () -> Unit) -> Unit,
) : Listener {
    // A boat, a minecart, a frame is removed before it drops what it was made of: what it booked
    // stays here for that drop until the next tick. Touched on the region that owns the entity.
    private val removed = ConcurrentHashMap<UUID, MutableMap<Int, ByteArray>>()

    // Shearing and bartering throw their results through the same drop event as anything else a mob
    // lets go of, inside the same call as their own event. Marked for the tick it happened in.
    private class Marked(val entity: UUID, val tick: Int, val actor: UUID? = null)

    private val sheared = ThreadLocal<Marked?>()
    private val bartered = ThreadLocal<Marked?>()
    private val unleashed = ThreadLocal<Marked?>()

    private fun ThreadLocal<Marked?>.current(entity: Entity): Marked? =
        get()?.takeIf { it.entity == entity.uniqueId && it.tick == Bukkit.getCurrentTick() }

    private fun ThreadLocal<Marked?>.now(entity: Entity) = current(entity) != null

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onShear(event: PlayerShearEntityEvent) {
        sheared.set(Marked(event.entity.uniqueId, Bukkit.getCurrentTick(), event.player.uniqueId))
    }

    // Whoever is at a mob with an item in hand when it throws something out in the same call: shears
    // taking off a saddle, armour or a harness raise no shear event of their own, a brush on an
    // armadillo knocks off a scute.
    private val handled = ThreadLocal<Marked?>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHandled(event: PlayerInteractEntityEvent) {
        val mark = Marked(event.rightClicked.uniqueId, Bukkit.getCurrentTick(), event.player.uniqueId)
        handled.set(mark)
        if (event.player.inventory.getItem(event.hand).type == Material.SHEARS) sheared.set(mark)
    }

    // A mob put into a bucket takes what it holds into the bucket with it, and brings it back out when
    // it is let go: the ledger books it out with the capture and back with the release.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketed(event: PlayerBucketEntityEvent) {
        val mob = event.entity
        for ((slot, form) in heldBy(mob)) {
            unbookHeld(mob, slot)
            pending.add(EntitySlot(mob.uniqueId, slot), Void, Cause.BUCKET_CAPTURE_MOB, ItemKey(form, null), 1, event.player.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDispenserShear(event: BlockShearEntityEvent) {
        sheared.set(Marked(event.entity.uniqueId, Bukkit.getCurrentTick()))
    }

    // The gold was taken off the ground into the piglin's hand and is spent here.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBarter(event: PiglinBarterEvent) {
        val piglin = event.entity
        bartered.set(Marked(piglin.uniqueId, Bukkit.getCurrentTick()))
        val key = codec.encodeOrNull(event.input)?.key ?: return
        val slot = heldSlotOf(heldBy(piglin), key.form) ?: return
        unbookHeld(piglin, slot)
        pending.add(EntitySlot(piglin.uniqueId, slot), Void, Cause.PIGLIN_BARTER, key, 1)
    }

    // The item is gone from the slot it was booked into, the way a player's broken tool is.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onWornThrough(event: EntityDamageItemEvent) {
        val mob = event.entity as? LivingEntity ?: return
        if (mob is Player || !wornThrough(event.item, event.damage)) return
        val gear = mob.equipment ?: return
        val slot = BukkitEquipmentSlot.entries.firstOrNull { mob.canUseEquipmentSlot(it) && gear.getItem(it) == event.item } ?: return
        val index = slotIndex(slot)
        val form = heldBy(mob)[index] ?: codec.encodeOrNull(event.item)?.form ?: return
        unbookHeld(mob, index)
        val damager = (mob.lastDamageCause as? EntityDamageByEntityEvent)?.damager?.let(::firedBy)
        pending.add(EntitySlot(mob.uniqueId, index), Void, Cause.DURABILITY_BREAK, ItemKey(form, null), 1, (damager as? Player)?.uniqueId)
    }

    // A frame or a painting drops what it holds without the drop event every other entity raises, so
    // the hit that knocks the item out and the break leave the notes themselves, while the frame still
    // books what it held.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameHit(event: EntityDamageEvent) {
        val frame = event.entity as? ItemFrame ?: return
        if (frame.isFixed) return
        // An arrow knocks the item out for whoever shot it, as the frame's own row says.
        val actor = ((event as? EntityDamageByEntityEvent)?.damager?.let(::firedBy) as? Player)?.uniqueId
        expectOut(frame, listOf(0), Cause.CONTAINER_REMOVE, actor)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHangingBreak(event: HangingBreakEvent) {
        val actor = ((event as? HangingBreakByEntityEvent)?.remover as? Player)?.uniqueId
        val entity = event.entity
        // A frame or a painting nobody put down from an item — summoned, older than the plugin, or the world's
        // own — books no item of itself, so what lands by it is its own item, not a birth nobody explained.
        if (ENTITY_ITEM_SLOT !in heldBy(entity)) {
            origins.expectAny(Void, Cause.ENTITY_BREAK_DROP, spotOf(entity.location), actor, tag = entity.uniqueId)
        }
        expectOut(entity, listOf(0, ENTITY_ITEM_SLOT), Cause.ENTITY_BREAK_DROP, actor)
    }

    // The mark goes now, so a second hit or the removal after the break finds nothing left to book;
    // what no spawn claims by the next tick was not dropped and is written off.
    private fun expectOut(entity: Entity, slots: List<Int>, cause: Cause, actor: UUID?) {
        val held = heldBy(entity).filterKeys { it in slots }
        if (held.isEmpty()) return
        val spot = spotOf(entity.location)
        val framed = (entity as? ItemFrame)?.item?.let { codec.encodeOrNull(it)?.key }
        val claims = held.map { (slot, form) ->
            unbookHeld(entity, slot)
            val from = EntitySlot(entity.uniqueId, slot)
            // The item in a frame may be worn, and a spawn is matched on its damage as well.
            val key = framed?.takeIf { slot == 0 && it.form.contentEquals(form) } ?: ItemKey(form, null)
            Triple(from, key, origins.expect(from, cause, key, spot, 1, actor, tag = entity.uniqueId))
        }
        later(entity.location) {
            for ((from, key, claimed) in claims) {
                if (claimed() < 1) pending.add(from, Void, cause, key, 1, actor)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDrop(event: EntityDropItemEvent) {
        val entity = event.entity
        // A player's drop is the capture's; an arrow's is the projectile listener's. A falling block
        // that broke on landing is removed before it drops itself, and the block capture expects that
        // drop out of the position it fell from; one that timed out in the air drops while still here.
        if (bookedElsewhere(entity)) return
        val item = event.itemDrop
        val encoded = codec.encodeOrNull(item.itemStack) ?: return
        // A villager sharing food, an allay handing over what it collected: out of the pocket, which
        // has already given it up. Asked first, because an allay goes on holding the item it was given
        // while it hands over the same kind out of its pocket.
        val pocket = inventories.thrown(entity, encoded.form)
        val slot = if (pocket != null) null else claimHeld(heldBy(entity), removed[entity.uniqueId], encoded.form)
        val booked = slot?.let {
            unbookHeld(entity, it)
            EntitySlot(entity.uniqueId, it)
        }
        val (from, cause) = when {
            // A frame, a boat, a minecart: broken, it falls out as what it was made of and what it held.
            entity !is LivingEntity -> (booked ?: Void) to Cause.ENTITY_BREAK_DROP
            sheared.now(entity) -> if (booked != null) booked to Cause.SHEAR_MOB else Void to Cause.SHEARING_DROP
            unleashed.now(entity) -> Void to Cause.LEASH_DROP
            bartered.now(entity) -> Void to Cause.PIGLIN_BARTER
            booked != null -> booked to Cause.MOB_THROW_ITEM
            pocket != null -> pocket to Cause.MOB_THROW_ITEM
            giftFrom(entity) -> Void to Cause.GIFT_DROP
            else -> Void to Cause.MOB_THROW_ITEM
        }
        // A living mob throwing what nothing booked into it and that it does not make itself: the
        // equipment it spawned with, or a way in nothing caught. The birth is real, where it came from
        // is a guess, and the uncovered tally is where a guess belongs.
        val guessed = entity is LivingEntity && from == Void && cause == Cause.MOB_THROW_ITEM
        val confidence = if (guessed) Confidence.INFERRED else Confidence.FACT
        val actor = handled.current(entity)?.actor
        origins.expect(item.uniqueId, from, cause, encoded.key, encoded.count, actor, confidence, tag = entity.uniqueId)
    }

    /**
     * An entity a command summoned with things on it: armour and a sword, a chest cart's load, a frame's
     * item. Conjured from nothing and booked where the entity will give them back from. A pocket is
     * left to its own first reading.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSummoned(event: EntitySpawnEvent) {
        dispensed(event.entity)
        summoned(event.entity)
    }

    // A boat or a minecart joins the world under an event of its own.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicle(event: VehicleCreateEvent) {
        dispensed(event.vehicle)
        summoned(event.vehicle)
    }

    // A cart, a boat or an armour stand a dispenser put down: the server names no reason for it but the default, the one
    // a hand's has too, and what ties it to the dispenser is the note left there for the item to come out
    // of its slot. Taken by the entity, the item is held on it as a hand's is, and the dispenser counts it
    // gone out rather than spent.
    private fun dispensed(entity: Entity) {
        if (entity !is Minecart && entity !is Boat && entity !is ArmorStand) return
        val encoded = codec.encodeOrNull(entity.pickItemStack) ?: return
        val held = EntitySlot(entity.uniqueId, ENTITY_ITEM_SLOT)
        if (origins.claimInto(held, spotOf(entity.location), encoded.key)) bookHeld(entity, ENTITY_ITEM_SLOT, encoded.form)
    }

    private fun summoned(entity: Entity) {
        if (entity is Item) return
        // Let out of a bucket, a mob brings back what it held when it went in.
        val cause = when (entity.entitySpawnReason) {
            CreatureSpawnEvent.SpawnReason.COMMAND -> Cause.CMD_SUMMON_ITEMS
            CreatureSpawnEvent.SpawnReason.BUCKET -> Cause.BUCKET_RELEASE_MOB
            else -> return
        }
        // The entity itself is on no record, so where it stood and who called it are for the rows of its things to say.
        val at = if (cause == Cause.CMD_SUMMON_ITEMS) entity.location else null
        val by = at?.let { CommandBirths.at(it.world.uid, it.x, it.y, it.z)?.actor }
        val book = { slot: Holder, key: ItemKey, n: Int -> pending.add(Void, slot, cause, key, n, by, spot = at?.toWorldBlock()) }
        val carried = carriedBy(entity, cause)
        for ((slot, stack) in carried) {
            val encoded = codec.encodeOrNull(stack) ?: continue
            bookHeld(entity, slot, encoded.form)
            book(EntitySlot(entity.uniqueId, slot), encoded.key, encoded.count)
        }
        // The window of a mount shows the saddle and the armour it wears too, booked already. A cart's own item is no such slot.
        val worn = if (hasMountWindow(entity)) carried else emptyList()
        bookInventory(entity, worn.mapTo(HashSet()) { (slot, _) -> EntitySlot(entity.uniqueId, slot) }, book)
    }

    // The gear, a frame's item and a cart's own item, by the slot each is booked into.
    private fun carriedBy(entity: Entity, cause: Cause): List<Pair<Int, BukkitItemStack>> {
        val booked = ArrayList<Pair<Int, BukkitItemStack>>()
        (entity as? LivingEntity)?.equipment?.let { gear ->
            for (slot in BukkitEquipmentSlot.entries) {
                if (!entity.canUseEquipmentSlot(slot)) continue
                val stack = gear.getItem(slot)
                if (!stack.isEmpty) booked += slotIndex(slot) to stack
            }
        }
        (entity as? ItemFrame)?.item?.takeIf { !it.isEmpty }?.let { booked += 0 to it }
        // A cart or a boat gives itself back when broken, as one put down by hand does. A summoned stand,
        // frame or painting can drop something other than what picking it names, and is left alone.
        if (cause == Cause.CMD_SUMMON_ITEMS && (entity is Minecart || entity is Boat)) {
            booked += ENTITY_ITEM_SLOT to entity.pickItemStack
        }
        return booked
    }

    // Loot still to be rolled is booked when it is: read here, it would be rolled, and booked by its event as well.
    private fun bookInventory(entity: Entity, worn: Set<Holder>, book: (Holder, ItemKey, Int) -> Unit) {
        val inventory = (entity as? InventoryHolder)?.inventory
        if (inventory == null || carriesInventory(entity) || lootWaits((inventory as? CraftInventory)?.inventory)) return
        val holders = containerHolders(inventory) ?: return
        for (slot in 0 until inventory.size) {
            val holder = holders(slot)
            val encoded = codec.encodeOrNull(inventory.getItem(slot))
            if (encoded != null && holder !in worn) book(holder, encoded.key, encoded.count)
        }
    }

    // The lead comes off the mob as an item in the same call. A player's unleashing has no handler list
    // of its own, so it arrives here as well.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnleash(event: EntityUnleashEvent) {
        if (event.isDropLeash) unleashed.set(Marked(event.entity.uniqueId, Bukkit.getCurrentTick()))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDeath(event: EntityDeathEvent) {
        val mob = event.entity
        // The player's death is written by the capture, slot by slot.
        if (mob is Player) return
        val held = heldBy(mob).toMutableMap()
        val spot = spotOf(mob.location)
        val killer = mob.killer?.uniqueId
        // A horse, a donkey or a llama spills its own inventory — saddle, armour, chest — slot by slot,
        // and those slots are the ones its window booked.
        val inventory = (mob as? InventoryHolder)?.takeIf { hasMountWindow(mob) }?.inventory?.contents
        val left = IntArray(inventory?.size ?: 0) { inventory?.get(it)?.amount ?: 0 }
        // A piglin spills its pocket and a villager keeps it; either way the pocket booked is what
        // went, since a piglin's is already empty by the time this is raised.
        val pockets = inventories.booked(mob)
        val pocketLeft = IntArray(pockets.size) { pockets[it].count }
        val drops = event.drops.map { codec.encodeOrNull(it) }
        // The game clears a dying mob's equipment only after this event, so the slots still hold it.
        val holding = held.mapNotNull { (slot, form) -> codec.holding(mob, slot, form)?.let { slot to it } }.toMap()

        val death = Death(mob, spot, killer)
        for ((index, dropped) in event.drops.withIndex()) {
            val encoded = drops[index] ?: continue
            var need = spend(encoded.count, left, { inventory?.get(it)?.isSimilar(dropped) == true }) { slot, qty ->
                val booked = horseSlot(slot)
                // A saddle put on with a click is booked on the mob as well; it has fallen out here.
                held.remove(booked)
                expectFallen(death, EntitySlot(mob.uniqueId, booked), Cause.CONTAINER_BREAK_DROP, encoded.key, qty)
            }
            need = spend(need, pocketLeft, { pockets[it].key.form.contentEquals(encoded.form) }) { slot, qty ->
                expectFallen(death, pocketSlot(mob, pockets[slot].slot), Cause.CONTAINER_BREAK_DROP, encoded.key, qty)
            }
            if (need > 0) {
                val later = drops.subList(index + 1, drops.size)
                    .mapNotNull { it?.takeIf { d -> d.form.contentEquals(encoded.form) }?.count }
                val slot = heldSlotOf(held, encoded.form)?.takeIf { heldDrop(need, holding[it], later) }
                if (slot != null) held.remove(slot)
                expectFromBody(death, slot, encoded.key, need)
            }
        }
        writeOffUndropped(death, held, holding, pockets, pocketLeft)
    }

    // Takes what a drop still needs out of each slot that fits, as far as what is left in it goes,
    // and answers what none of them covered.
    private fun spend(need: Int, left: IntArray, fits: (Int) -> Boolean, take: (slot: Int, qty: Int) -> Unit): Int {
        var rest = need
        for (slot in left.indices) {
            // Once nothing is needed, neither `fits` nor `take` is asked any more: `take` may unbook a slot.
            if (rest > 0 && left[slot] > 0 && fits(slot)) {
                val qty = minOf(rest, left[slot])
                left[slot] -= qty
                rest -= qty
                take(slot, qty)
            }
        }
        return rest
    }

    private fun expectFallen(death: Death, from: Holder, cause: Cause, key: ItemKey, qty: Int) {
        origins.expect(from, cause, key, death.spot, qty, death.killer, DEATH_REACH, tag = death.mob.uniqueId)
    }

    // What no window and no pocket gave up came out of an equipment slot, or is the mob's own loot.
    private fun expectFromBody(death: Death, slot: Int?, key: ItemKey, qty: Int) {
        if (slot == null) {
            expectFallen(death, Void, Cause.MOB_DROP, key, qty)
        } else {
            // A stand broken gives back the stand it was placed from, out of the slot that booked it.
            val cause = if (slot == ENTITY_ITEM_SLOT) Cause.ENTITY_BREAK_DROP else Cause.MOB_EQUIPMENT_DROP
            expectFallen(death, EntitySlot(death.mob.uniqueId, slot), cause, key, qty)
        }
    }

    // Equipment drops by chance; what the ledger booked and the death did not drop went with it.
    private fun writeOffUndropped(death: Death, held: Map<Int, ByteArray>, holding: Map<Int, Int>, pockets: List<Pocket>, left: IntArray) {
        val mob = death.mob
        for ((slot, form) in held) {
            val from = EntitySlot(mob.uniqueId, slot)
            pending.add(from, Void, Cause.MOB_EQUIPMENT_LOST, ItemKey(form, null), holding[slot] ?: 1, death.killer)
        }
        for (slot in HELD_SLOTS) unbookHeld(mob, slot)
        pockets.forEachIndexed { index, pocket ->
            val from = pocketSlot(mob, pocket.slot)
            pending.add(from, Void, Cause.MOB_EQUIPMENT_LOST, pocket.key, left[index], death.killer)
        }
        inventories.forget(mob)
    }

    // A pocket that leaves the world other than by death or with its chunk: a villager struck into a
    // witch, a plugin removing a piglin. Nothing carries it on.
    private fun pocketGone(entity: Entity) {
        for (pocket in inventories.booked(entity)) {
            val from = pocketSlot(entity, pocket.slot)
            pending.add(from, Void, Cause.MOB_EQUIPMENT_LOST, pocket.key, pocket.count)
        }
        inventories.forget(entity)
    }

    // A mob that despawns takes what it held with it. One that picked something up is kept alive for
    // it, so this is rare — but a plugin removing it is not.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onRemove(event: EntityRemoveEvent) {
        val entity = event.entity
        if (entity is Player || writtenElsewhere(event.cause, entity is LivingEntity)) return
        val living = entity is LivingEntity
        if (living) pocketGone(entity)
        val held = heldBy(entity)
        if (held.isEmpty()) return
        for (slot in held.keys) unbookHeld(entity, slot)
        val id = entity.uniqueId
        if (living) {
            writtenOff(id, held, Cause.MOB_EQUIPMENT_LOST)
        } else {
            // Broken, it drops what it was right after this; what no drop took by the next tick is gone.
            removed[id] = held.toMutableMap()
            later(entity.location) { removed.remove(id)?.let { writtenOff(id, it, Cause.ENTITY_BREAK_DROP) } }
        }
    }

    // Saved with the chunk, or already written by the death or the drop that ended it.
    private fun writtenElsewhere(cause: EntityRemoveEvent.Cause, living: Boolean) = when (cause) {
        EntityRemoveEvent.Cause.UNLOAD, EntityRemoveEvent.Cause.PLAYER_QUIT, EntityRemoveEvent.Cause.DROP,
        EntityRemoveEvent.Cause.TRANSFORMATION, EntityRemoveEvent.Cause.PICKUP, EntityRemoveEvent.Cause.MERGE,
        -> true
        EntityRemoveEvent.Cause.DEATH -> living
        else -> false
    }

    private fun writtenOff(entity: UUID, held: Map<Int, ByteArray>, cause: Cause) {
        for ((slot, form) in held) pending.add(EntitySlot(entity, slot), Void, cause, ItemKey(form, null), 1)
    }

    // A zombie drowning, a villager struck by lightning: a new entity with a new id takes over what
    // the old one was holding.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTransform(event: EntityTransformEvent) {
        val old = event.entity
        pocketGone(old)
        val held = heldBy(old)
        if (held.isEmpty()) return
        val heir = event.transformedEntity
        for ((slot, form) in held) {
            pending.add(EntitySlot(old.uniqueId, slot), EntitySlot(heir.uniqueId, slot), Cause.MOB_TRANSFORM, ItemKey(form, null), 1)
            bookHeld(heir, slot, form)
            unbookHeld(old, slot)
        }
    }

    // The catch exists before the event and joins the world after it, so it can be named by its id.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFish(event: PlayerFishEvent) {
        if (event.state != PlayerFishEvent.State.CAUGHT_FISH) return
        val caught = event.caught as? Item ?: return
        val encoded = codec.encodeOrNull(caught.itemStack) ?: return
        origins.expect(caught.uniqueId, Void, Cause.FISHING_CATCH, encoded.key, encoded.count, event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onReward(event: BlockDispenseLootEvent) {
        val block = event.block
        val cause = if (block.type == Material.VAULT) Cause.VAULT_REWARD else Cause.TRIAL_SPAWNER_REWARD
        expectOutOf(block, event.dispensedLoot, cause, event.player?.uniqueId, REWARD_REACH)
    }

    // Berries, glow berries: picked off the block, which stays where it is.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHarvest(event: PlayerHarvestBlockEvent) {
        expectOutOf(event.harvestedBlock, event.itemsHarvested, Cause.BLOCK_INTERACT_DROP, event.player.uniqueId)
    }

    private fun expectOutOf(block: Block, stacks: List<BukkitItemStack>, cause: Cause, actor: UUID?, reach: Double = SPAWN_REACH) {
        val spot = spotOf(block.location.add(0.5, 0.5, 0.5))
        for (stack in stacks) {
            val encoded = codec.encodeOrNull(stack) ?: continue
            origins.expect(Void, cause, encoded.key, spot, encoded.count, actor, reach)
        }
    }
}
