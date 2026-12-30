package io.pfaumc.pfauprotect.capture.entity

import io.pfaumc.pfauprotect.attribution.typeOf
import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.block.rollLoot
import io.pfaumc.pfauprotect.capture.block.slotRow
import io.pfaumc.pfauprotect.capture.block.toWorldBlock
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.Pocket
import io.pfaumc.pfauprotect.capture.item.bookHeld
import io.pfaumc.pfauprotect.capture.item.carriesInventory
import io.pfaumc.pfauprotect.capture.item.containerHolders
import io.pfaumc.pfauprotect.capture.item.hasMountWindow
import io.pfaumc.pfauprotect.capture.item.heldBy
import io.pfaumc.pfauprotect.capture.item.pocketShifts
import io.pfaumc.pfauprotect.capture.item.pocketSlot
import io.pfaumc.pfauprotect.capture.item.slotIndex
import io.pfaumc.pfauprotect.capture.item.unbookHeld
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import net.minecraft.nbt.CompoundTag
import org.bukkit.Bukkit
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.LivingEntity
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import java.util.UUID
import net.minecraft.world.entity.Entity as NmsEntity

// Where an entity is and what its mind holds: moving it is `/tp`'s kind of thing, and its memories tick on.
private val NOT_COMMANDED = setOf("Pos", "Motion", "OnGround", "Brain", "Spigot.ticksLived", VEHICLE, RIDERS)

/** The keys a command changed between two snapshots: they go back, also those [VOLATILE] would leave as they are. */
internal fun commandedKeys(before: CompoundTag, after: CompoundTag): List<String> =
    (before.keySet() + after.keySet()).filter { it !in NOT_COMMANDED && before.get(it) != after.get(it) }

/**
 * What a command did to an entity, from a reading before and after on the entity's own thread: a row of what it was and is,
 * and under the command's cause whatever its slots gave up or took, with the notes the captures keep on it brought along.
 */
class CommandEdits(
    private val logs: BlockLogs,
    private val codec: ItemFormCodec,
    private val inventories: MobInventories,
    private val sink: (List<Transfer>) -> Unit,
    // Of the region that runs this thread.
    private val currentTick: () -> Int = Bukkit::getCurrentTick,
    // A mob a command was used on is one whose death has to be written.
    private val touch: (Entity) -> Unit,
) {
    // [known]: the ledger has it there; what a mob spawned wearing it never had, and is not taken out of it. [noted]: the
    // slot keeps a note on the entity.
    private class Slot(val key: ItemKey, val count: Int, val known: Boolean, val noted: Boolean)

    private class Reading(val snapshot: ByteArray?, val slots: Map<Holder, Slot>, val pockets: List<Pocket>, val tick: Int) {
        val timestamp = System.currentTimeMillis()
    }

    // Within one tick nobody but the command was here; over several the entity ticked on too, and that is not its doing.
    private fun rewritten(rows: List<Transfer>, was: ByteArray, now: ByteArray, atOnce: Boolean) = rows.isNotEmpty() ||
        (if (atOnce) !was.contentEquals(now) else commandedKeys(nbtOf(was), nbtOf(now)).any { it !in VOLATILE })

    private class By(val cause: Cause, val actor: UUID?, val at: WorldBlock)

    /** Reads [handle] as it is; what this returns files what has changed since. Both on the entity's own thread. */
    fun reading(handle: NmsEntity, cause: Cause, actor: UUID?): () -> Unit {
        val entity = handle.bukkitEntity
        touch(entity)
        // It waits only in a chest that rides, which then holds nothing else.
        if (cause == Cause.CMD_LOOT && rollLoot(handle)) {
            val now = System.currentTimeMillis()
            sink(slotsOf(entity).map { (at, slot) -> slotRow(true, at, Void, slot.key, slot.count, Cause.LOOT_GENERATE, now) })
        }
        // What the pocket did unseen up to now is not the command's: written before it is read.
        val pockets = inventories.caughtUp(entity)
        val before = Reading(snapshotOf(handle), slotsOf(entity), pockets, currentTick())
        val at = entity.location
        val world = entity.world.uid
        return {
            val rows = moved(entity, before, By(cause, actor, at.toWorldBlock()))
            val was = before.snapshot
            // Read after the notes are made: a rollback goes between two snapshots that each carry their own. What fell to
            // the ground has no story of its own to roll back; the item plane has its count.
            val after = snapshotOf(handle).takeUnless { entity is Item }
            val atOnce = currentTick() == before.tick
            if (was != null && after != null && rewritten(rows, was, after, atOnce)) {
                logs.get(world)?.submit(
                    EntityChange(
                        at.blockX, at.blockY, at.blockZ, EntityKind.CHANGED, Cause.ENTITY_COMMAND, typeOf(entity),
                        entity.uniqueId, before.timestamp, actor = actor, before = was, after = after,
                    ),
                )
            }
            if (rows.isNotEmpty()) sink(rows)
        }
    }

    // Whether something came into the slot or went out of it, what, and how many. What the ledger never had there does not go.
    private fun changeOf(was: Slot?, come: Slot?): List<Triple<Boolean, Slot, Int>> {
        val same = was?.key == come?.key
        val gone = (was?.count ?: 0) - (if (same) come?.count ?: 0 else 0)
        val got = (come?.count ?: 0) - (if (same) was?.count ?: 0 else 0)
        return listOfNotNull(
            was?.takeIf { gone > 0 && it.known }?.let { Triple(false, it, gone) },
            come?.takeIf { got > 0 }?.let { Triple(true, it, got) },
        )
    }

    private fun moved(entity: Entity, before: Reading, by: By): List<Transfer> {
        val rows = ArrayList<Transfer>()
        val now = slotsOf(entity)
        for (holder in before.slots.keys + now.keys) {
            val was = before.slots[holder]
            val come = now[holder]
            for ((gain, slot, qty) in changeOf(was, come)) {
                rows += slotRow(gain, holder, Void, slot.key, qty, by.cause, before.timestamp, actor = by.actor, spot = by.at)
            }
            // More of what nobody had filed makes the whole stack known: what was there first came with nobody's doing.
            if (was?.known == false && come?.key == was.key && come.count > was.count) {
                val found = Cause.ITEM_SPAWN
                rows += slotRow(true, holder, Void, was.key, was.count, found, before.timestamp, confidence = Confidence.INFERRED)
            }
            note(entity, holder, was, come)
        }
        // A pocket is saved without slot numbers, so a load moves its stacks down: moves, not a loss and a gain.
        val (shifted, changed) = pocketShifts(before.pockets, inventories.rebook(entity))
        for ((from, to) in shifted) {
            rows += Transfer(
                cause = by.cause, from = pocketSlot(entity, from.slot), to = pocketSlot(entity, to.slot), key = to.key,
                qty = to.count, timestamp = before.timestamp, actor = by.actor,
            )
        }
        for (change in changed) {
            val slot = pocketSlot(entity, change.slot)
            rows += slotRow(change.gain, slot, Void, change.key, change.qty, by.cause, before.timestamp, actor = by.actor, spot = by.at)
        }
        return rows
    }

    // The captures tell what a slot holds from the ledger by these: left stale, a death would write off what a command took.
    private fun note(entity: Entity, holder: Holder, was: Slot?, come: Slot?) {
        if (holder !is EntitySlot || (was ?: come)?.noted != true) return
        if (come == null) {
            unbookHeld(entity, holder.slot)
        } else if (was == null || was.key != come.key || come.count > was.count) {
            bookHeld(entity, holder.slot, come.key.form)
        }
    }

    // Every slot the ledger names on an entity but its pocket, which is read against its own note.
    private fun slotsOf(entity: Entity): Map<Holder, Slot> {
        val out = LinkedHashMap<Holder, Slot>()
        val held = heldBy(entity)
        fun put(at: Holder, stack: ItemStack?, note: Int? = null) {
            val found = codec.encodeOrNull(stack) ?: return
            // The window of a mount books what is put into its saddle and armour slots, with no note.
            val known = note == null || hasMountWindow(entity) || held[note]?.contentEquals(found.form) == true
            out.putIfAbsent(at, Slot(found.key, found.count, known, note != null))
        }
        if (entity is Item) put(ItemEntityRef(entity.uniqueId), entity.itemStack)
        if (entity is ItemFrame) put(EntitySlot(entity.uniqueId, 0), entity.item, note = 0)
        if (entity is LivingEntity) {
            for (slot in EquipmentSlot.entries.filter(entity::canUseEquipmentSlot)) {
                put(EntitySlot(entity.uniqueId, slotIndex(slot)), entity.equipment?.getItem(slot), note = slotIndex(slot))
            }
        }
        val unread = carriesInventory(entity) || lootWaits((entity as? CraftEntity)?.handle)
        val inventory = (entity as? InventoryHolder)?.takeUnless { unread }?.inventory ?: return out
        containerHolders(inventory)?.let { at -> for (slot in 0 until inventory.size) put(at(slot), inventory.getItem(slot)) }
        return out
    }
}
