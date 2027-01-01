package io.pfaumc.pfauprotect.capture.block
import com.google.errorprone.annotations.CanIgnoreReturnValue
import io.papermc.paper.block.TileStateInventoryHolder
import io.papermc.paper.event.block.BlockPreDispenseEvent
import io.papermc.paper.event.block.CompostItemEvent
import io.papermc.paper.event.block.PlayerShearBlockEvent
import io.papermc.paper.event.entity.EntityCompostItemEvent
import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.attribution.Energy
import io.pfaumc.pfauprotect.attribution.EntityOrigins
import io.pfaumc.pfauprotect.attribution.carryOrigin
import io.pfaumc.pfauprotect.attribution.culprit
import io.pfaumc.pfauprotect.attribution.energyAt
import io.pfaumc.pfauprotect.capture.item.Intent
import io.pfaumc.pfauprotect.capture.item.Stack
import io.pfaumc.pfauprotect.capture.item.bookHeld
import io.pfaumc.pfauprotect.capture.item.containerAt
import io.pfaumc.pfauprotect.capture.item.equipmentSlotOf
import io.pfaumc.pfauprotect.capture.item.positionOf
import io.pfaumc.pfauprotect.capture.item.stackOf
import io.pfaumc.pfauprotect.capture.item.unpackShulker
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.itemTypeIdOf
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.ProjectileItem
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.Campfire
import org.bukkit.block.Furnace
import org.bukkit.block.ShulkerBox
import org.bukkit.block.data.Brushable
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Levelled
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Boat
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.Minecart
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockCookEvent
import org.bukkit.event.block.BlockDispenseArmorEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.CrafterCraftEvent
import org.bukkit.event.entity.EntitySpawnEvent
import org.bukkit.event.inventory.BrewEvent
import org.bukkit.event.inventory.BrewingStandFuelEvent
import org.bukkit.event.inventory.FurnaceBurnEvent
import org.bukkit.event.vehicle.VehicleCreateEvent
import org.bukkit.projectiles.BlockProjectileSource
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.floor
import net.minecraft.world.item.ItemStack as NmsItemStack
import org.bukkit.block.Container as ContainerBlock
import org.bukkit.inventory.ItemStack as BukkitItemStack

private const val FURNACE_INPUT_SLOT = 0
private const val FURNACE_FUEL_SLOT = 1
private const val FURNACE_RESULT_SLOT = 2
private const val BREWING_BOTTLES = 3
private const val BREWING_INGREDIENT_SLOT = 3
private const val BREWING_FUEL_SLOT = 4

// The scale runs to seven; the eighth state is the composter already turned into bone meal.
private const val COMPOSTER_FULL_LEVEL = 7

// An item entity that appears next to the block it came out of, and no further than a dispenser
// throws.
internal const val SPAWN_REACH = 2.0

// A tick, for a note that may only take what falls in the call that made it.
private const val SAME_TICK_MILLIS = 50L

data class Spot(val world: UUID, val x: Double, val y: Double, val z: Double)

internal fun spotOf(at: Location) = Spot(at.world.uid, at.x, at.y, at.z)

internal fun Spot.toWorldBlock() = WorldBlock(world, floor(x).toInt(), floor(y).toInt(), floor(z).toInt())

internal fun Location.toWorldBlock() = WorldBlock(world.uid, blockX, blockY, blockZ)

// A two-position block is paid for once, on the half the placement event names, and the debit belongs
// where the credit is whichever half the breaker struck; otherwise one half keeps a block that is gone
// and the other gives up one it never got, which only the cross-check between the planes would notice.
internal fun paidHalf(struck: WorldBlock, partner: WorldBlock?, remembered: (WorldBlock) -> ByteArray?): WorldBlock =
    partner?.takeIf { remembered(struck) == null && remembered(it) != null } ?: struck

// The block alone answers with the bare item, so what was put down is remembered and trusted only while
// the position still holds that item; a block pushed or grown in would be given back as what stood there
// before. One with no item form of its own (a potted plant, a candle cake) still gives back what was put
// down, or its credit stays behind for ever.
internal fun gaveBack(remembered: ByteArray?, shell: ByteArray?): ByteArray? {
    if (remembered == null) return shell
    if (shell == null) return remembered
    return if (itemTypeIdOf(remembered) == itemTypeIdOf(shell)) remembered else shell
}

// How long the items that came out of an event are kept for the event's row to name them.
private const val WITNESS_MILLIS = 10_000L

// How long a note waits for its spawn at the least, whatever the sweeps say.
private const val NOTE_MILLIS = 1_000L

// A block that puts an item into the world explains itself before that item exists: the event
// carrying the reason fires first and the entity carrying the uuid appears inside the same call. A
// note bridges the two, and a note nobody claims is dropped rather than guessed at.
class SpawnOrigins(private val pending: TickCoalescer, private val clock: () -> Long = System::currentTimeMillis) {
    // What a claimed note books. `from` is null when the movement is written by whoever filed the note:
    // a break already names both ends in one transaction, and the birth that follows must not be booked twice.
    // `tag` is the event the drop comes out of (a dead mob, a broken frame, a block position), under which
    // the items that take the note are remembered so the event's own row can name them.
    private class Booking(
        val from: Holder?,
        val cause: Cause,
        val actor: UUID?,
        val tag: Any?,
        val confidence: Confidence = Confidence.FACT,
    )

    private sealed class Note(val booking: Booking, val key: ItemKey?, var qty: Int) {
        var swept: Long? = null

        // A note made from a roll of the block's loot is not used up: carrots, seeds and the like come out
        // in another count each roll, so it takes whatever of its form lands near it until it is swept.
        open val rolled: Boolean get() = false
    }

    // Most notes can only be matched by where they landed, within `reach` of `at`.
    private sealed class Landed(booking: Booking, key: ItemKey?, qty: Int, val at: Spot, val reach: Double) : Note(booking, key, qty)

    private class Placed(booking: Booking, key: ItemKey, at: Spot, reach: Double, qty: Int) : Landed(booking, key, qty, at, reach)

    // Asked only after every exact note has had its turn.
    private class Rolled(booking: Booking, key: ItemKey, at: Spot, reach: Double, qty: Int) : Landed(booking, key, qty, at, reach) {
        override val rolled: Boolean get() = true
    }

    // For any form, made at `made`: what falls by the block in a later tick is not its drop.
    private class Anything(booking: Booking, at: Spot, reach: Double, val made: Long) : Landed(booking, null, 0, at, reach) {
        override val rolled: Boolean get() = true
    }

    // A break builds its entities before the event, so the note can name the one it means and distance
    // never enters into it.
    private class OfEntity(val entity: UUID, booking: Booking, key: ItemKey?, qty: Int) : Note(booking, key, qty)

    // Matched by who threw the item rather than by where it landed, and kept until a moment rather than
    // for two sweeps: a command's drop lands wherever its player is by the time it runs.
    private class Thrown(val thrower: UUID, booking: Booking, key: ItemKey, qty: Int, val until: Long) : Note(booking, key, qty)

    private val notes = ConcurrentLinkedQueue<Note>()

    private class Witnessed(val items: MutableSet<UUID>, val at: Long)

    // Which item entities came out of which event. A rollback that puts the event back takes these back
    // from whoever has them, and only these: what else lies around does not belong to it.
    private val witnessed = ConcurrentHashMap<Any, Witnessed>()

    /**
     * The items that came out of an event so far, taken once. Its notes go with it: the event is over, and a
     * note of it left standing took the piles of the next blast along the street under a name nobody would
     * ask about again, and they lay there after the rollback.
     */
    @Synchronized
    fun droppedFor(tag: Any): List<UUID> {
        notes.removeIf { it.booking.tag == tag }
        return witnessed.remove(tag)?.items?.toList().orEmpty()
    }

    // A shulker box that falls out of a block no hand broke has to carry the name its contents were filed
    // under, before its spawn reads its form. Matched by the item and what it holds, so two boxes blown up
    // side by side cannot trade names, and by nothing else: a stale name from earlier use must not stop it.
    private class Box(val stack: NmsItemStack, val owner: UUID, val at: Spot) {
        var swept: Long? = null
    }

    private val boxes = ConcurrentLinkedQueue<Box>()

    val isEmpty: Boolean get() = notes.isEmpty() && boxes.isEmpty()

    fun expectBox(stack: NmsItemStack, owner: UUID, at: Spot) {
        boxes += Box(stack.copy(), owner, at)
    }

    @Synchronized
    fun ownerFor(stack: NmsItemStack, at: Spot): UUID? {
        val box = boxes.firstOrNull { near(it.at, at) && sameBox(it.stack, stack) } ?: return null
        boxes.remove(box)
        return box.owner
    }

    // `reach` is how far from its block the item may land: an explosion drops one pile per kind where the
    // first block of that kind stood, so its notes reach across the crater. The answer is how much of the
    // note spawns have taken so far, to tell an item that came out as an entity from one spent otherwise.
    @CanIgnoreReturnValue
    fun expect(
        from: Holder,
        cause: Cause,
        key: ItemKey,
        at: Spot,
        qty: Int,
        actor: UUID? = null,
        reach: Double = SPAWN_REACH,
        rolled: Boolean = false,
        tag: Any? = null,
    ): () -> Int {
        if (qty <= 0) return { 0 }
        val booking = Booking(from, cause, actor, tag)
        val note = if (rolled) Rolled(booking, key, at, reach, qty) else Placed(booking, key, at, reach, qty)
        notes += note
        return { qty - note.qty }
    }

    fun expect(
        entity: UUID,
        from: Holder,
        cause: Cause,
        key: ItemKey,
        qty: Int,
        actor: UUID? = null,
        confidence: Confidence = Confidence.FACT,
        tag: Any? = null,
    ) {
        if (qty <= 0) return
        notes += OfEntity(entity, Booking(from, cause, actor, tag, confidence), key, qty)
    }

    /**
     * Whatever lands by a block the world destroyed in a form no other note names. A drop left to chance
     * is rolled again by the server and can bring what the note's roll did not (a vine, a sapling out of
     * leaves, flint out of gravel). Asked after every other note, so it takes only what nothing else explains.
     */
    fun expectAny(from: Holder, cause: Cause, at: Spot, actor: UUID?, reach: Double = SPAWN_REACH, tag: Any? = null) {
        notes += Anything(Booking(from, cause, actor, tag), at, reach, clock())
    }

    fun expectThrown(thrower: UUID, from: Holder, cause: Cause, key: ItemKey, qty: Int, until: Long) {
        if (qty <= 0) return
        notes += Thrown(thrower, Booking(from, cause, null, null), key, qty, until)
    }

    /** Writes a birth that was [accounted] for at first: out of [from], or for null as one nothing explains. */
    fun born(entity: UUID, from: Holder?, key: ItemKey, qty: Int, tag: Any) {
        val sure = if (from == null) Confidence.INFERRED else Confidence.FACT
        expect(entity, from ?: Void, if (from == null) Cause.ITEM_SPAWN else Cause.CONTAINER_BREAK_DROP, key, qty, null, sure, tag)
        take(ItemEntityRef(entity), key, qty) { it is OfEntity && it.entity == entity }
    }

    /** The birth of this entity is written by its own transaction, so the spawn must stay silent. */
    fun accounted(entity: UUID, qty: Int) {
        if (qty <= 0) return
        notes += OfEntity(entity, Booking(null, Cause.ITEM_SPAWN, null, null), null, qty)
    }

    // Locked because a note sits at a block and a spawn is judged by distance, so two regions either side of
    // a chunk border can reach the same note and hand out its quantity twice. Returns how much of the spawn
    // a note accounted for; the rest is a birth nobody explained, which the caller books as such.
    fun claim(entity: UUID, at: Spot, key: ItemKey, count: Int, thrower: UUID? = null): Int =
        if (notes.isEmpty()) 0 else claimNoted(entity, at, key, count, thrower)

    @Synchronized
    private fun claimNoted(entity: UUID, at: Spot, key: ItemKey, count: Int, thrower: UUID?): Int {
        val into = ItemEntityRef(entity)
        val now = clock()
        // A note that names the entity is exact, so it goes first: a note left at the same block for
        // some other reason must not take the quantity out from under it.
        var left = count
        left -= take(into, key, left) { it is OfEntity && it.entity == entity }
        if (thrower != null) {
            left -= take(into, key, left) { it is Thrown && it.thrower == thrower && it.key == key && now <= it.until }
        }
        left -= take(into, key, left) { placedFor(it, at, key) }
        left -= take(into, key, left) { it is Rolled && it.key == key && near(it.at, at, it.reach) }
        left -= take(into, key, left) { it is Anything && now - it.made <= SAME_TICK_MILLIS && near(it.at, at, it.reach) }
        return count - left
    }

    /**
     * An item a dispenser puts down as an entity of another kind (a cart on a rail, a boat on water),
     * claimed by that entity into the slot it holds the item in, from the note the dispenser left. Only a
     * note naming the item at that spot will do: a block's drop is never a cart.
     */
    @Synchronized
    fun claimInto(into: Holder, at: Spot, key: ItemKey): Boolean = take(into, key, 1) { placedFor(it, at, key) } == 1

    private fun placedFor(note: Note, at: Spot, key: ItemKey) = note is Placed && note.key == key && near(note.at, at, note.reach)

    private inline fun take(into: Holder, key: ItemKey, count: Int, matches: (Note) -> Boolean): Int {
        var left = count
        val notes = notes.iterator()
        while (notes.hasNext() && left > 0) {
            val note = notes.next()
            if (!matches(note)) continue
            val qty = if (note.rolled) left else minOf(left, note.qty)
            val booking = note.booking
            if (booking.from != null) {
                // Only a player's own loss is found by where it happened; a block's drop has the block.
                val spot = if (booking.from is PlayerHolder) (note as? Landed)?.at?.toWorldBlock() else null
                pending.add(booking.from, into, booking.cause, key, qty, booking.actor, booking.confidence, spot)
            }
            if (booking.tag != null && into is ItemEntityRef) {
                witnessed.computeIfAbsent(booking.tag) { Witnessed(ConcurrentHashMap.newKeySet(), clock()) }
                    .items += into.uuid
            }
            left -= qty
            if (!note.rolled) {
                note.qty -= qty
                if (note.qty <= 0) notes.remove()
            }
        }
        return count - left
    }

    // Two passes before dropping: a note a region thread writes while this runs would otherwise go before the
    // spawn that follows it. And NOTE_MILLIS after the first: the sweep ticks on the global region, and a crater
    // of a few hundred blocks takes its own region over two ticks to break before the drops spawn.
    @Synchronized
    fun sweep() {
        val now = clock()
        notes.removeIf { note ->
            if (note is Thrown) return@removeIf now > note.until
            sweptLongAgo(note.swept, now) { note.swept = it }
        }
        boxes.removeIf { box -> sweptLongAgo(box.swept, now) { box.swept = it } }
        // Asked for a tick after the event; one nobody asks about is gone well before it could matter.
        witnessed.values.removeIf { now - it.at > WITNESS_MILLIS }
    }

    private fun sweptLongAgo(swept: Long?, now: Long, mark: (Long) -> Unit): Boolean {
        if (swept == null) mark(now)
        return swept != null && now - swept >= NOTE_MILLIS
    }

    private fun sameBox(expected: NmsItemStack, spawned: NmsItemStack) = NmsItemStack.isSameItem(expected, spawned) &&
        expected.get(DataComponents.CONTAINER) == spawned.get(DataComponents.CONTAINER)
}

private fun near(origin: Spot, spawn: Spot, reach: Double = SPAWN_REACH) = origin.world == spawn.world &&
    abs(origin.x - spawn.x) <= reach &&
    abs(origin.y - spawn.y) <= reach &&
    abs(origin.z - spawn.z) <= reach

// Which bottles the brew actually changed. A stand runs with slots empty and with bottles the recipe
// has nothing to say about, and the results list is only as long as the game made it, so a slot counts
// only when it held something before, holds something after, and the two are not the same thing.
internal fun brewed(before: List<ItemKey?>, after: List<ItemKey?>): List<Triple<Int, ItemKey, ItemKey>> =
    before.indices.mapNotNull { slot ->
        val was = before[slot] ?: return@mapNotNull null
        val became = after.getOrNull(slot) ?: return@mapNotNull null
        if (was == became) null else Triple(slot, was, became)
    }

// A shulker keeps what it held inside the item it drops, and that move is written elsewhere.
// A jukebox, a bookshelf, a pot, a lectern, a shelf and a campfire spill what they hold just as a
// chest does, and their slots are the ones a click filled.
internal fun spilled(state: BlockState?): Array<BukkitItemStack?> = when (state) {
    is ShulkerBox -> emptyArray()
    // One half of a double chest: the inventory of a live chest is both halves together.
    is TileStateInventoryHolder -> state.snapshotInventory.contents
    is Campfire -> Array(state.size) { state.getItem(it) }
    else -> emptyArray()
}

// A dispense spawns what it spawns inside its own call, a tick at most after the pre-dispense event,
// and in front of the dispenser. Counted in ticks: the call itself can outlast a tick's 50 ms, the first
// egg after a start or under a GC pause, and a mob spawned then was nobody's.
private const val DISPENSE_TICKS = 1
private const val DISPENSE_REACH = 2.5

internal class SlotChange(val slot: Int, val key: ItemKey, val qty: Int, val gain: Boolean)

internal fun slotRow(
    gain: Boolean,
    slot: Holder,
    other: Holder,
    key: ItemKey,
    qty: Int,
    cause: Cause,
    timestamp: Long,
    kind: Kind = Kind.TRANSFER,
    confidence: Confidence = Confidence.FACT,
    actor: UUID? = null,
    spot: WorldBlock? = null,
) = Transfer(
    cause = cause,
    from = if (gain) other else slot,
    to = if (gain) slot else other,
    key = key,
    qty = qty,
    timestamp = timestamp,
    kind = kind,
    confidence = confidence,
    actor = actor,
    spot = spot,
)

/**
 * A dispense that put its item down as the block in front of it (a shulker box, a carved pumpkin, a skull):
 * one item gone from the slot, nothing gained, the block in front now one that places as that item. A
 * bucket emptied gains a bucket back and is a mutation, and a pumpkin that became a golem left no block.
 */
internal fun placedInFront(changes: List<SlotChange>, frontBefore: String, frontNow: String, placesAs: Material?, spent: Material) =
    changes.size == 1 && !changes[0].gain && changes[0].qty == 1 && frontBefore != frontNow && placesAs == spent

// What a dispense did to the dispenser beyond what came out of it as an entity: the slot it fired from is
// one short or holds something else (a bucket filled), and a transformation that leaves a remainder puts
// the product in another slot as a new form. A hopper feeding the same dispenser in the same tick with a
// new form is read as part of the dispense: telling them apart needs the move event's slot, which it lacks.
internal fun dispenseChanges(before: List<Stack?>, after: List<Stack?>, slot: Int, ejected: Int): List<SlotChange> {
    val was = before.getOrNull(slot) ?: return emptyList()
    val now = after.getOrNull(slot)
    val changes = ArrayList<SlotChange>()
    val same = now != null && now.key.form.contentEquals(was.key.form)
    val lost = (if (same) was.count - now!!.count else was.count) - ejected
    if (lost > 0) changes += SlotChange(slot, was.key, lost, gain = false)
    if (now != null && !same) changes += SlotChange(slot, now.key, now.count, gain = true)
    for (other in after.indices) {
        if (other == slot) continue
        val gained = after[other] ?: continue
        val held = before.getOrNull(other)
        if (gained.key.form.contentEquals(was.key.form)) continue
        val qty = if (held != null && held.key.form.contentEquals(gained.key.form)) gained.count - held.count else gained.count
        if (qty > 0) changes += SlotChange(other, gained.key, qty, gain = true)
    }
    return changes
}

class BlockMechanismListener(
    private val codec: ItemFormCodec,
    private val pending: TickCoalescer,
    private val origins: SpawnOrigins,
    private val placed: PlacedForms,
    private val sink: (List<Transfer>) -> Unit,
    private val energy: Energy = Energy(),
    private val entities: EntityOrigins = EntityOrigins(),
    private val owners: RocksItemLog,
    // Leaves a reason for the next pass over a player's slots, which are the pass's alone to write.
    private val intend: (Player, Intent) -> Unit,
    private val later: (Block, () -> Unit) -> Unit,
    // Told of what a dispenser put down, and who set it going.
    private val putDown: (Entity, Attributed?) -> Unit = { _, _ -> },
) : Listener {

    // A break and the drops it causes are one synchronous call on one thread. This is not a cache: it is
    // the only thing that tells that call apart from a player brushing suspicious sand, which raises the
    // drop event with no break behind it. The other half and what the block held are taken here too: by
    // the drop event both halves are gone (a partner lookup finds air) and the state it carries has the
    // inventory of a jukebox, a bookshelf, a pot, a shelf or a campfire already empty.
    private class Broken(
        val at: WorldBlock,
        val partner: WorldBlock?,
        val contents: Array<BukkitItemStack?>,
        val rolled: RolledAhead?,
    )

    private val breaking = ThreadLocal<Broken?>()

    // The dispense event is no anchor on its own: the default behaviour splits the item off its slot before
    // raising it, so the last one leaves no slot to find, and a block the sulfur cube could swallow raises it
    // twice. The pre-dispense event comes once, before anything moved, with the slot; the dispense after takes it.
    private class Loaded(val at: WorldBlock, val slot: Int, val before: List<Stack?>, val actor: UUID?)

    private val loaded = ThreadLocal<Loaded?>()

    // Whoever set the dispenser going, for the entities its behaviour spawns inside the same call: an
    // item thrown out, primed TNT, an arrow, a boat. None of them names anybody on its own. `loaded` is what the
    // dispenser has let go of, until it is seen as an entity, one put down or the item itself.
    private class Dispensing(val at: WorldBlock, val by: Attributed?, val tick: Int) {
        var loaded: Material? = null
    }

    private val dispensing = ThreadLocal<Dispensing?>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPreDispense(event: BlockPreDispenseEvent) {
        val block = event.block
        val before = contentsOf(block) ?: return
        val at = positionOf(block)
        val by = energyAt(block, energy)
        by?.let { energy.note(at, it) }
        loaded.set(Loaded(at, event.slot, before, by.culprit()))
        dispensing.set(Dispensing(at, by, Bukkit.getCurrentTick()))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSpawn(event: EntitySpawnEvent) {
        val entity = event.entity
        val source = dispensingBeside(event.location) ?: return
        if (entity is ArmorStand) stoodUp(entity, source) else if (entity is Item) source.loaded = null
        val by = source.by ?: return
        entities.appeared(entity.uniqueId, by.actor, by.confidence)
        // Kept on the entity only for the shot this dispenser fired, which the server names as its shooter
        // before the launch event: a skeleton's arrow in the same tick nearby would carry the guess for good.
        val shot = entity as? Projectile
        val from = (shot?.shooter as? BlockProjectileSource)?.block
        if (shot != null && from != null && positionOf(from) == source.at) carryOrigin(shot, by)
    }

    // A boat or a minecart joins the world under an event of its own.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicle(event: VehicleCreateEvent) {
        val vehicle = event.vehicle
        if (vehicle is Minecart || vehicle is Boat) dispensingBeside(vehicle.location)?.let { stoodUp(vehicle, it) }
    }

    // The item goes back into the dispenser by the item plane, so without a row of the entity a rollback has both of
    // them. One a hand puts down beside it in the same tick has an event of its own, and is told apart by the item.
    private fun stoodUp(entity: Entity, source: Dispensing) {
        if (entity.pickItemStack.type != source.loaded) return
        source.loaded = null
        source.by?.let { entities.appeared(entity.uniqueId, it.actor, it.confidence) }
        putDown(entity, source.by)
    }

    private fun dispensingBeside(location: Location): Dispensing? {
        // Below zero in a region that began to count later than the dispenser's.
        val source = dispensing.get()?.takeIf { Bukkit.getCurrentTick() - it.tick in 0..DISPENSE_TICKS }
        if (source == null) dispensing.remove()
        return source?.takeIf { near(Spot(it.at.world, it.at.x + 0.5, it.at.y + 0.5, it.at.z + 0.5), spotOf(location), DISPENSE_REACH) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val block = event.block
        val item = event.item
        val key = key(item) ?: return
        val at = positionOf(block)
        // As another plugin may have changed it. A dropper only ever throws.
        if (block.type == Material.DISPENSER) dispensing.get()?.takeIf { it.at == at }?.loaded = item.type
        // A carved pumpkin and a skull raise the plain event first and then, from inside the same call,
        // the armour event when they end up on a head. The second takes over the dispense the first
        // began, and the first's reading of the dispenser a tick later stands down.
        val begun = if (event is BlockDispenseArmorEvent) dispensed.get()?.takeIf { it.at == at } else null
        begun?.equipped = true
        val load = begun?.load ?: loaded.get()?.takeIf { it.at == at } ?: return
        loaded.remove()
        val slot = load.slot
        val from = containerAt(block, slot)
        if (event is BlockDispenseArmorEvent) {
            val target = event.targetEntity
            // Armour put on a player lands in a slot of the player's own, written by the pass.
            if (target is Player) {
                intend(target, Intent(Cause.DISPENSER_BEHAVIOR, from = from, form = key.form, qty = item.amount, actor = load.actor))
                return
            }
            val equipped = EntitySlot(target.uniqueId, equipmentSlotOf(target, item))
            bookHeld(target, equipped.slot, key.form)
            pending.add(from, equipped, Cause.DISPENSER_BEHAVIOR, key, item.amount, load.actor)
            return
        }
        // An item that turns into an entity is claimed by its spawn. Everything else a dispenser does —
        // bone meal, a boat, TNT, a bucket filled, an arrow fired — spends or changes what it holds,
        // and the only way to know which is to look at the dispenser once the behaviour has run.
        val cause = if (block.type == Material.DROPPER) Cause.DROPPER_EJECT else Cause.DISPENSER_EJECT
        val ejected = origins.expect(from, cause, key, spotOf(block.location), item.amount, load.actor)
        val stack = CraftItemStack.asNMSCopy(item)
        val projectile = stack.item is ProjectileItem
        val front = (block.blockData as? Directional)?.facing?.let(block::getRelative)
        val frontBefore = front?.blockData?.asString
        val started = Dispensed(at, load)
        dispensed.set(started)
        later(block) {
            if (started.equipped) return@later
            settleDispense(block, load, ejected(), projectile, front, frontBefore, stack)
        }
    }

    private class Dispensed(val at: WorldBlock, val load: Loaded) {
        @Volatile var equipped = false
    }

    private val dispensed = ThreadLocal<Dispensed?>()

    private fun settleDispense(
        block: Block,
        load: Loaded,
        ejected: Int,
        projectile: Boolean,
        front: Block?,
        frontBefore: String?,
        spent: NmsItemStack,
    ) {
        val after = contentsOf(block) ?: return
        val changes = dispenseChanges(load.before, after, load.slot, ejected)
        val actor = load.actor
        if (changes.isEmpty()) return
        if (front != null && frontBefore != null) {
            val now = front.blockData
            val material = CraftItemStack.asBukkitCopy(spent).type
            if (placedInFront(changes, frontBefore, now.asString, now.placementMaterial, material)) {
                return placedFromDispenser(block, changes.single(), front, spent, actor)
            }
        }
        // One item spent is a movement; one turned into another is a mutation of both sides together.
        val mutated = changes.any { it.gain }
        val cause = if (projectile && !mutated) Cause.DISPENSED_PROJECTILE else Cause.DISPENSER_BEHAVIOR
        val timestamp = System.currentTimeMillis()
        val kind = if (mutated) Kind.MUTATE else Kind.TRANSFER
        sink(
            changes.map { change ->
                slotRow(change.gain, containerAt(block, change.slot), Void, change.key, change.qty, cause, timestamp, kind, actor = actor)
            },
        )
    }

    private fun placedFromDispenser(block: Block, change: SlotChange, front: Block, spent: NmsItemStack, actor: UUID?) {
        val at = positionOf(front)
        val timestamp = System.currentTimeMillis()
        placed.setFormAt(at, change.key.form)
        val slot = containerAt(block, change.slot)
        val moves = arrayListOf(slotRow(false, slot, at, change.key, 1, Cause.DISPENSER_BEHAVIOR, timestamp, actor = actor))
        if (Tag.SHULKER_BOXES.isTagged(front.type)) {
            unpackShulker(owners, front, spent) { from, to, child ->
                val encoded = codec.encode(child)
                moves += slotRow(false, from, to, encoded.key, encoded.count, Cause.CONTAINER_PLACE_UNPACK, timestamp, actor = actor)
            }
        }
        sink(moves)
    }

    private fun contentsOf(block: Block): List<Stack?>? {
        val inventory = (block.getState(false) as? ContainerBlock)?.inventory ?: return null
        return List(inventory.size) { codec.stackOf(inventory.getItem(it)) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        val block = event.block
        // The capture of blocks has its row by now. Another plugin may only be asking whether the block may be broken, and leaves
        // it standing: then its loot waits as before.
        val rolled = if (brokenRefused(event)) null else rolledAhead(block, codec, event.player.uniqueId, sink)
        if (rolled != null) later(block) { rolled.shut(entityOf(block)) }
        // Copies: the stacks read here mirror the live slots, which the break empties before the drop.
        val contents = spilled(block.getState(false)).map { it?.clone() }.toTypedArray()
        breaking.set(Broken(positionOf(block), otherHalfOf(block)?.let(::positionOf), contents, rolled))
    }

    // What spilled is read slot by slot from the break, while the entities carrying it already exist.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDrop(event: BlockDropItemEvent) {
        val block = event.block
        val broken = brokeHere(block) ?: return revealed(event)
        broken.rolled?.shut(standing = null)
        val state = event.blockState
        val actor = event.player.uniqueId
        val timestamp = System.currentTimeMillis()
        // A break conserves nothing (stone answers with cobblestone, grass with seeds or nothing), so the shell
        // that goes and the items that arrive are not two ends of one movement and neither may name the other.
        // Both face Void, and the shared tx_id is the only thing that carries a walk of the graph across.
        val transaction = ArrayList<Transfer>(event.items.size + 1)
        // Taken here because no other way for a block to leave says so, and from both halves because
        // a half left alone would go on naming a block that stands nowhere. One batched read: this is
        // the region thread, on every break.
        val held = placed.takeFormsAt(listOfNotNull(broken.at, broken.partner))
        val position = paidHalf(broken.at, broken.partner, held::get)
        gaveBack(held[position], codec.shellOf(state.blockData))?.let {
            transaction += moved(position, Void, it, Cause.BLOCK_DROP, Attributed(actor), timestamp)
        }
        // Read once: every getItem call builds a fresh mirror of the slot, and the inner loop runs
        // for each dropped entity.
        val contents = broken.contents
        val left = IntArray(contents.size) { contents[it]?.amount ?: 0 }
        for (dropped in event.items) {
            val stack = dropped.itemStack
            val key = key(stack) ?: continue
            val entity = ItemEntityRef(dropped.uniqueId)
            var unspilled = stack.amount
            for (slot in contents.indices) {
                if (unspilled <= 0 || left[slot] <= 0 || contents[slot]?.isSimilar(stack) != true) continue
                val qty = minOf(unspilled, left[slot])
                left[slot] -= qty
                unspilled -= qty
                pending.add(containerAt(block, slot), entity, Cause.CONTAINER_BREAK_DROP, key, qty, actor)
            }
            if (unspilled > 0) {
                transaction += slotRow(true, entity, Void, key, unspilled, Cause.BLOCK_DROP, timestamp, actor = actor)
            }
            // The birth of each of these is written right here, so the spawn that follows inside this
            // same call has nothing left to say.
            origins.accounted(dropped.uniqueId, stack.amount)
        }
        sink(transaction)
    }

    // Brushing raises the drop event with no break behind it: the find comes out of the loot table and
    // the block turns plain. The entities already exist, so their births are written here.
    private fun revealed(event: BlockDropItemEvent) {
        if (event.blockState.blockData !is Brushable) return
        for (dropped in event.items) {
            val key = key(dropped.itemStack) ?: continue
            val amount = dropped.itemStack.amount
            pending.add(Void, ItemEntityRef(dropped.uniqueId), Cause.BRUSHABLE_REVEAL, key, amount, event.player.uniqueId)
            origins.accounted(dropped.uniqueId, amount)
        }
    }

    // A furnace eats its fuel outright, and a bucket of lava leaves the empty bucket in its place.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnaceBurn(event: FurnaceBurnEvent) {
        if (!event.isBurning || !event.willConsumeFuel()) return
        val fuel = event.fuel
        val key = key(fuel) ?: return
        val slot = containerAt(event.block, FURNACE_FUEL_SLOT)
        pending.add(slot, Void, Cause.FURNACE_FUEL_CONSUME, key, 1)
        if (fuel.amount != 1) return
        val remainder = CraftItemStack.asNMSCopy(fuel).item.craftingRemainder?.create() ?: return
        val encoded = codec.encode(remainder)
        pending.add(Void, slot, Cause.FURNACE_FUEL_REMAINDER, encoded.key, remainder.count)
    }

    // The ingredient is spent outright, while each bottle comes back as something else in its slot. Both halves
    // of every bottle are readable here (the event carries the stand as it was and the results), and the whole
    // brew is one transaction, so a potion traced back names the water bottle it was made from and the brew.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBrew(event: BrewEvent) {
        val block = event.block
        key(event.contents.ingredient)?.let {
            pending.add(containerAt(block, BREWING_INGREDIENT_SLOT), Void, Cause.BREWING_INGREDIENT_CONSUME, it, 1)
        }
        val timestamp = System.currentTimeMillis()
        val transaction = ArrayList<Transfer>(BREWING_BOTTLES * 2)
        val before = List(BREWING_BOTTLES) { key(event.contents.getItem(it)) }
        val after = List(BREWING_BOTTLES) { slot -> event.results.getOrNull(slot)?.let { key(it) } }
        for ((slot, was, became) in brewed(before, after)) {
            val bottle = containerAt(block, slot)
            transaction += slotRow(false, bottle, Void, was, 1, Cause.BREW, timestamp, Kind.MUTATE)
            transaction += slotRow(true, bottle, Void, became, 1, Cause.BREW, timestamp, Kind.MUTATE)
        }
        if (transaction.isNotEmpty()) sink(transaction)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBrewingFuel(event: BrewingStandFuelEvent) {
        if (!event.isConsuming) return
        val key = key(event.fuel) ?: return
        pending.add(containerAt(event.block, BREWING_FUEL_SLOT), Void, Cause.BREWING_FUEL_CONSUME, key, 1)
    }

    // Every occupied slot of a crafter gives up exactly one item per craft, and the result it hands
    // out is written where it lands, by the mechanism listener.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCrafterCraft(event: CrafterCraftEvent) {
        val block = event.block
        val contents = contentsOf(block) ?: return
        for ((slot, stack) in contents.withIndex()) {
            val key = stack?.key ?: continue
            pending.add(containerAt(block, slot), Void, Cause.CRAFTER_CONSUME, key, 1)
        }
    }

    // This event covers furnaces as well, and a furnace turning ore into an ingot is a transformation
    // rather than a mechanism; only the campfire drops its result into the world.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCook(event: BlockCookEvent) {
        val block = event.block
        val campfire = block.getState(false) as? Campfire ?: return smelted(event)
        val source = event.source
        val slot = (0 until campfire.size).firstOrNull { campfire.getItem(it)?.isSimilar(source) == true } ?: return
        key(source)?.let { pending.add(containerAt(block, slot), Void, Cause.CAMPFIRE_COOK_DROP, it, source.amount) }
        val result = event.result
        key(result)?.also { origins.expect(Void, Cause.CAMPFIRE_COOK_DROP, it, spotOf(block.location), result.amount) }
    }

    // No pass counts a smelt and no intent waits for it, so both halves are written here, facing the
    // Void in one transaction: that is what says the ingot became of the ore.
    private fun smelted(event: BlockCookEvent) {
        val block = event.block
        if (block.getState(false) !is Furnace) return
        val source = key(event.source) ?: return
        val result = key(event.result) ?: return
        val timestamp = System.currentTimeMillis()
        sink(
            listOf(
                // The event carries a mirror of the whole input slot, while the smelt takes exactly one
                // item out of it. Booking the stack would write a loss of sixty-four every time a full
                // furnace finished a single ingot.
                slotRow(false, containerAt(block, FURNACE_INPUT_SLOT), Void, source, 1, Cause.SMELT, timestamp, Kind.MUTATE),
                slotRow(
                    true,
                    containerAt(block, FURNACE_RESULT_SLOT),
                    Void,
                    result,
                    event.result.amount,
                    Cause.SMELT,
                    timestamp,
                    Kind.MUTATE,
                ),
            ),
        )
    }

    // The composter destroys what it eats, and out of nothing makes bone meal once it fills up. The
    // filling item is what earns the bone meal, but the composter only turns it out a second later
    // and no event announces that, so the bone meal is booked against the item that paid for it.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onCompost(event: CompostItemEvent) {
        val block = event.block
        val slot = containerAt(block, 0)
        val actor = ((event as? EntityCompostItemEvent)?.entity as? Player)?.uniqueId
        key(event.item)?.let { pending.add(slot, Void, Cause.COMPOSTER_CONSUME, it, 1, actor) }
        if (!event.willRaiseLevel()) return
        if ((block.blockData as? Levelled)?.level != COMPOSTER_FULL_LEVEL - 1) return
        val bonemeal = key(BukkitItemStack(Material.BONE_MEAL)) ?: return
        pending.add(Void, slot, Cause.COMPOSTER_BONEMEAL, bonemeal, 1, actor)
    }

    // Shearing a pumpkin lands here too; only a hive or a nest is a harvest.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onShearBlock(event: PlayerShearBlockEvent) {
        val block = event.block
        val hive = Tag.BEEHIVES.isTagged(block.type)
        val cause = if (hive) Cause.BEEHIVE_HARVEST else Cause.BLOCK_INTERACT_DROP
        val actor = event.player.uniqueId
        for (drop in event.drops) {
            val key = key(drop) ?: continue
            origins.expect(Void, cause, key, spotOf(block.location), drop.amount, actor)
        }
    }

    private fun brokeHere(block: Block): Broken? {
        val broken = breaking.get()
        breaking.remove()
        return broken?.takeIf { it.at == positionOf(block) }
    }

    private fun key(stack: BukkitItemStack?): ItemKey? = codec.encodeOrNull(stack)?.key
}
