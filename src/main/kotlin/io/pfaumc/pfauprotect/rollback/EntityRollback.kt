package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.entity.LIKED
import io.pfaumc.pfauprotect.capture.entity.OWN_KEYS
import io.pfaumc.pfauprotect.capture.entity.TOUCHED
import io.pfaumc.pfauprotect.capture.entity.VOLATILE
import io.pfaumc.pfauprotect.capture.entity.keepingOthersMarks
import io.pfaumc.pfauprotect.capture.entity.likedOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.entity.seatsOf
import io.pfaumc.pfauprotect.capture.entity.snapshotOf
import io.pfaumc.pfauprotect.capture.item.ENTITY_ITEM_SLOT
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.EntityChange
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos.blockToSectionCoord
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.IntArrayTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.BlockTags
import net.minecraft.util.ProblemReporter
import net.minecraft.world.entity.EntityProcessor
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntitySpawnRequest
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.level.storage.TagValueInput
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import kotlin.math.abs
import net.minecraft.world.entity.Leashable as NmsLeashable
import net.minecraft.world.entity.LivingEntity as NmsLivingEntity

// What a dead entity carries that a living one must not: it would die again on its first tick. And how
// it first came into the world: a stand summoned by a command would read as summoned again, and have what
// it holds booked to it a second time on top of what the rollback gives back.
private val DYING = listOf(
    "DeathTime", "HurtTime", "HurtByTimestamp", "Fire", "fire", "FallDistance", "fall_distance", "Paper.SpawnReason",
    // Snapshots from before passengers were left out of them.
    "Passengers",
)

// How far a mob that lived may stand from what it sat in and still be seated in it again.
private const val SEAT_REACH = 8.0

// The numbers a place is written down in.
private const val COORDINATES = 3

// Health is kept in floats: less than this apart is the same.
private const val HEALTH_SLACK = 0.01

/** The world an entity's snapshot was taken in, as the server saves it beside the entity; null for none. */
internal fun worldOf(tag: CompoundTag): UUID? {
    if (!tag.contains("WorldUUIDMost") || !tag.contains("WorldUUIDLeast")) return null
    return UUID(tag.getLongOr("WorldUUIDMost", 0), tag.getLongOr("WorldUUIDLeast", 0))
}

/** [merged] with the brain it has now, but following whoever an allay followed in [before], or nobody. */
internal fun followingAsBefore(merged: CompoundTag, before: CompoundTag) {
    val liked = likedOf(before)
    val brain = merged.getCompound("Brain").orElse(null) ?: if (liked == null) return else CompoundTag().also { merged.put("Brain", it) }
    val memories = brain.getCompound("memories").orElse(null) ?: CompoundTag().also { brain.put("memories", it) }
    if (liked == null) memories.remove(LIKED) else memories.put(LIKED, liked.copy())
}

/**
 * Whether a frame holds another item than the undone changes [left] in it: going back would take that one away. An empty
 * one has nothing to lose, whoever emptied it.
 */
internal fun refilled(left: ByteArray?, now: ByteArray): Boolean {
    val held = nbtOf(now).get("Item")
    return left != null && held != null && held != nbtOf(left).get("Item")
}

// Only what brought an entity into the world has nothing before it, and a rollback of that takes it away.
private fun EntityPlan.nbt(): ByteArray = checkNotNull(before) { "$type $uuid has nothing to go back to" }

private fun EntityPlan.snapshot(): CompoundTag = nbtOf(nbt())

/** What a rollback does to entities: beside the chunk's blocks at first, and on each live entity's own thread after. */
class EntityRollback(
    private val plugin: Plugin,
    private val logs: BlockLogs,
    private val sink: (List<Transfer>) -> Unit,
    // The ledger's forms, from memory: nothing here may read the database.
    private val formOf: (Long) -> ByteArray?,
    private val hold: EntityHold,
    // Tells the entity capture that a removal is the rollback's own and written by it, or that one is back and may go again.
    private val forget: (UUID, gone: Boolean) -> Unit,
) {
    /**
     * Each entity goes by what its oldest row in the window says it was before: brought back if
     * it went, taken away if a player brought it in, changed back or brought back to where it stood. One
     * that is already as it should be is left alone, so a second rollback does nothing twice. A live
     * entity may stand in another region by now, so what is done to it waits in `tally` for its own thread.
     */
    fun run(level: ServerLevel, plans: List<EntityPlan>, actor: UUID?, apply: Boolean, tally: Tally) =
        Pass(level, actor, apply, tally).run(plans)

    private inner class Pass(val level: ServerLevel, val actor: UUID?, val apply: Boolean, val tally: Tally) {
        val seats = ArrayList<Pair<UUID, UUID>>()
        val aboard = ArrayList<Pair<UUID, UUID>>()
        val brought = HashSet<UUID>()

        fun run(plans: List<EntityPlan>) {
            plans.forEach(::undo)
            // A standing vehicle's riders are seated only when this run brought them back: one taken out of the
            // cart since stays out on a second run of the same rollback.
            seat(seats + aboard.filter { it.first in brought })
        }

        private fun undo(plan: EntityPlan) {
            val alive = Bukkit.getEntity(plan.uuid)?.takeIf { it.isValid }
            val kind = plan.oldest.kind
            // Gone, or changed or led away and then killed or broken in the same window: brought back as it was
            // before the first change.
            val went = kind == EntityKind.REMOVED || kind != EntityKind.CREATED && plan.removed
            when {
                alive == null && went -> {
                    if (apply) {
                        bringBack(plan)
                    } else {
                        tally.entitiesBack++
                        tally.follow(plan) { formOf(it) != null }
                        tally.back(plan)
                    }
                }
                kind == EntityKind.CREATED -> undoAppearance(alive, plan)
                kind == EntityKind.REMOVED -> {
                    tally.entitiesAlready++
                    // Back already, from an earlier rollback: a cart `action:explosion` brought back without the
                    // golem killed in it. Who sat in it is on the cart's snapshot alone, taken before the blast
                    // threw the golem out, so a golem this run brings back finds its seat through it.
                    if (apply) aboard += seatsOf(plan.uuid, plan.snapshot())
                }
                alive == null -> tally.entitiesGoneSince++
                else -> {
                    // Whether it already is what it was can only be read on its own thread, so the preview asks
                    // there too, and one already as it was is neither counted nor written again.
                    tally.jobs += EntityJob(alive) { total -> changeBack(alive, plan, total) }
                }
            }
        }

        private fun undoAppearance(alive: Entity?, plan: EntityPlan) {
            if (alive != null) {
                if (apply) {
                    tally.jobs += EntityJob(alive) { total -> takeAway(alive, plan, total) }
                } else {
                    tally.goneAlong += EntitySlot(plan.uuid, ENTITY_ITEM_SLOT)
                    tally.entitiesTaken++
                    tally.undid += plan.undid
                }
                return
            }
            // Gone already, but what fell out of it lies there: wool and mutton of a sheep the griefer let
            // loose on a roof, which fell off it and died.
            tally.entitiesAlready++
            tally.piles += plan.fallen
        }

        // On the region that owns the place it went from.
        private fun bringBack(plan: EntityPlan) {
            val tag = plan.snapshot()
            for (key in DYING) tag.remove(key)
            seats += seatsOf(plan.uuid, tag)
            val entity = EntityType.loadEntityRecursive(tag, level, EntitySpawnRequest(EntitySpawnReason.LOAD, true), EntityProcessor.NOP)
            (entity as? NmsLivingEntity)?.let { it.health = it.maxHealth }
            if (entity == null || !level.tryAddFreshEntityWithPassengers(entity, CreatureSpawnEvent.SpawnReason.CUSTOM)) {
                tally.failed++
                plugin.logger.warning("a rollback could not bring back ${plan.type} ${plan.uuid}")
                return
            }
            forget(plan.uuid, false)
            hold.keeping(entity.bukkitEntity, plan.moves.others, actor, back = null)
            val at = System.currentTimeMillis()
            slotsBack(plan, tally, at)
            tally.back(plan)
            tally.entitiesBack++
            brought += plan.uuid
            // As what it was brought back: the rows undone are told by it.
            file(listOf(rowOf(plan, EntityKind.CREATED, after = plan.before, at = at)))
        }

        // On the entity's own thread. What others put into it is laid on the ground first: brought back by an undoing, it comes
        // without that, as it lies where it lay.
        private fun takeAway(entity: Entity, plan: EntityPlan, total: Tally) {
            val now = System.currentTimeMillis()
            // One nobody opened yet holds nothing but the table its loot is still to be rolled from, and laying it out drops that.
            val handle = (entity as CraftEntity).handle
            val unopened = if (lootWaits(handle)) snapshotOf(entity) else null
            if (unopened != null) (handle as ContainerEntity).setContainerLootTable(null)
            hold.layOut(entity, actor, now, plan.put)
            val before = unopened ?: snapshotOf(entity)
            forget(entity.uniqueId, true)
            // From the moment of its own row on: undoing this puts them back as that has them. What an earlier rollback gave
            // its slots counts as given back no more, and the next one asks for it again.
            hold.empty(entity, actor, now + 1, plan.slots.filter { it.cause == Cause.ROLLBACK })
            entity.remove()
            synchronized(total) {
                // Only now: broken before its turn, it left its item to somebody.
                total.goneAlong += EntitySlot(plan.uuid, ENTITY_ITEM_SLOT)
                total.entitiesTaken++
                total.undid += plan.undid
            }
            // After what it was emptied of, which undoing this leaves be.
            file(listOf(rowOf(plan, EntityKind.REMOVED, before = before, at = now + 1)))
        }

        // On the entity's own thread, against the tally of the whole rollback.
        private fun changeBack(entity: Entity, plan: EntityPlan, total: Tally) {
            val done = asItWas(entity, plan, level.world)
            val stopped = !done && snapshotOf(entity)?.let { refilled(plan.left, it) } == true
            if (!done && !stopped) {
                // Only led, it keeps what its slots came to on the way.
                val slotsToo = !plan.healOnly && (!plan.led || plan.changed)
                if (apply) revert(entity, plan, total) else if (slotsToo) total.follow(plan) { formOf(it) != null }
            }
            synchronized(total) {
                if (done) total.entitiesAlready++
                if (stopped) total.entitiesStopped++
                if (!done && !stopped) {
                    total.entitiesReverted++
                    total.piles += plan.fallen
                    total.undid += plan.undid
                }
            }
        }

        // What a hand changed goes back, and a mob led away goes back to where it
        // stood, in the world it stood in: one taken through a portal is in another by now. What changes by
        // itself stays as it is now.
        private fun revert(entity: Entity, plan: EntityPlan, total: Tally) {
            val now = checkNotNull(snapshotOf(entity)) { "${plan.type} ${plan.uuid} is not one to be saved" }
            // Read before anything else and set only once the rest is loaded: the load puts back health as `now` has it.
            val health = healthBack(entity, plan)
            val heal = { if (health != null) (entity as LivingEntity).health = health }
            if (plan.led && !plan.healOnly) {
                return leadBack(entity, plan, now, total, heal)
            }
            if (!plan.healOnly) hold.keeping(entity, plan.moves.others, actor) { putBack(entity, now, plan.snapshot(), plan.commanded) }
            heal()
            val at = System.currentTimeMillis()
            if (!plan.healOnly) slotsBack(plan, total, at)
            file(listOf(rowOf(plan, EntityKind.CHANGED, before = now, after = snapshotOf(entity), at = at)))
        }

        private fun leadBack(entity: Entity, plan: EntityPlan, now: ByteArray, total: Tally, heal: () -> Unit) {
            entity.leaveVehicle()
            // The one who rode it off gets off here; a teleport would carry them back along with it.
            entity.eject()
            (entity as? LivingEntity)?.setLeashHolder(null)
            val before = plan.snapshot()
            // What a hand changed on the way goes back with it: a horse tamed by riding it off, an allay handed an
            // item to follow its thief, a saddle taken off. Read again once let go, or the load ties it up again.
            val loose = snapshotOf(entity)?.takeIf { plan.changed && plan.differs(it) }
            val at = System.currentTimeMillis()
            if (loose != null) {
                hold.keeping(entity, plan.moves.others, actor) { putBack(entity, loose, before, plan.commanded) }
                slotsBack(plan, total, at)
            }
            heal()
            val changedBack = rowOf(plan, EntityKind.CHANGED, before = now, after = snapshotOf(entity), at = at)
            // Two rows of one event when it was changed back as well: the move and the change, so undoing this
            // rollback, by its event too, finds both and does both again, as a led and changed story does. No move
            // where it did not get home, or undoing it would plan one; what was done there is a change.
            Home(before, level.world).bring(plugin, entity) { arrived ->
                val moved = rowOf(plan, EntityKind.MOVED, before = now, at = at).takeIf { arrived }
                file(listOfNotNull(moved, changedBack.takeIf { loose != null || !arrived }))
            }
        }

        // What the entity's own slots did after the moment it went back to: the NBT already holds them as
        // they were, so here they are only written, and what left is followed to whoever has it. [at] is the moment of the
        // entity's row: undoing this reads the slots from there on.
        private fun slotsBack(plan: EntityPlan, into: Tally, at: Long) {
            into.follow(plan) { formOf(it) != null }
            val moves = plan.slots.mapNotNull { posting ->
                val form = formOf(posting.itemFormId) ?: return@mapNotNull null
                val qty = -posting.qty
                Transfer(
                    Cause.ROLLBACK, if (qty > 0) Void else posting.holder, if (qty > 0) posting.holder else Void,
                    form, posting.damage, abs(qty), at, actor = actor, reverts = listOf(posting.ref),
                )
            }
            if (moves.isNotEmpty()) sink(moves)
        }

        private fun file(rows: List<EntityChange>) {
            logs.get(level.world.uid)?.submit(rows)
        }

        private fun rowOf(
            plan: EntityPlan,
            kind: EntityKind,
            before: ByteArray? = null,
            after: ByteArray? = null,
            at: Long = System.currentTimeMillis(),
        ) = EntityChange(
            plan.at.x, plan.at.y, plan.at.z, kind, Cause.ROLLBACK, plan.type, plan.uuid, at,
            actor = actor, before = before, after = after,
        )
    }
}

// Every key a hand can change, and every one a command did, as [before] has it; what changes by itself as [now] has it.
internal fun restored(now: CompoundTag, before: CompoundTag, commanded: Set<String>): CompoundTag {
    val merged = now.copy()
    val wanted = keepingOthersMarks(before, merged)
    fun goesBack(key: String) = key !in VOLATILE || key in commanded
    for (key in wanted.keySet()) if (goesBack(key)) wanted.get(key)?.let { merged.put(key, it.copy()) }
    for (key in merged.keySet().toList()) if (goesBack(key) && !wanted.contains(key)) merged.remove(key)
    followingAsBefore(merged, before)
    return merged
}

private fun putBack(entity: Entity, now: ByteArray, before: CompoundTag, commanded: Set<String>) {
    val merged = restored(nbtOf(now), before, commanded)
    val handle = (entity as CraftEntity).handle
    // Loading only adds to the marks: a note of what is in a slot, made since, would outlive what it speaks of.
    val marks = merged.getCompoundOrEmpty("BukkitValues")
    val data = entity.persistentDataContainer
    for (key in data.keys) if (key.toString().startsWith(OWN_KEYS) && key != TOUCHED && !marks.contains(key.toString())) data.remove(key)
    handle.load(TagValueInput.create(ProblemReporter.DISCARDING, handle.registryAccess(), merged))
}

// On the entity's own thread: every key a hand can change as it was, and one led away back where it stood,
// let go and seated as it sat.
private fun asItWas(entity: Entity, plan: EntityPlan, world: World): Boolean {
    if (healthBack(entity, plan) != null) return false
    val home = plan.healOnly || !plan.led || Home(plan.snapshot(), world).holds(entity)
    // Only led: its NBT is left as it is, and what ticks on by itself in it says nothing.
    val left = plan.healOnly || plan.led && !plan.changed
    return home && (left || snapshotOf(entity)?.let { plan.differs(it) } != true)
}

// The health a struck mob had before the blows, where it has less now; health is otherwise left as it is.
private fun healthBack(entity: Entity, plan: EntityPlan): Double? {
    val living = entity as? LivingEntity ?: return null
    val was = (plan.health ?: return null).toDouble().coerceAtMost(living.getAttribute(Attribute.MAX_HEALTH)?.value ?: 0.0)
    return was.takeIf { it > living.health + HEALTH_SLACK }
}

/**
 * Once the chunk's entities are back, a mob goes back into what it sat in, whichever of the two came back:
 * a cart blown up under a golem, or a golem killed in a cart that stood. One that lived is seated again
 * only from close by, and only where nothing else took its seat. A player is never seated, and nothing is
 * seated beside one: the player's ride would lead it off under their name.
 */
private fun seat(seats: List<Pair<UUID, UUID>>) {
    fun here(id: UUID) = Bukkit.getEntity(id)?.takeIf { it.isValid && Bukkit.isOwnedByCurrentRegion(it) }
    for ((riderId, vehicleId) in seats) {
        val rider = here(riderId)
        val vehicle = here(vehicleId)
        if (rider != null && vehicle != null && seatable(rider, vehicle)) vehicle.addPassenger(rider)
    }
}

private fun seatable(rider: Entity, vehicle: Entity): Boolean {
    if (rider is Player || rider.isInsideVehicle || vehicle.passengers.any { it is Player }) return false
    return rider.location.distanceSquared(vehicle.location) <= SEAT_REACH * SEAT_REACH
}

/** Where a mob led away stood in the snapshot [before], what it sat in and the fence it was tied to. */
internal class Home(private val before: CompoundTag, private val world: World) {
    // In the world the snapshot was taken in: undoing a rollback that brought an entity back through a portal sends it
    // back beyond, where the rollback found it. A world it names that is not loaded is no home to go to, and its
    // coordinates are no place in this one.
    private val place: Location? by lazy {
        val pos = before.getListOrEmpty("Pos")
        val saved = worldOf(before)
        val named = if (saved == null || saved == world.uid) world else Bukkit.getWorld(saved)
        if (pos.size != COORDINATES || named == null) {
            null
        } else {
            Location(named, pos.getDoubleOr(0, 0.0), pos.getDoubleOr(1, 0.0), pos.getDoubleOr(2, 0.0))
        }
    }

    // The fence it stood tied to: a lead on a knot is kept as the knot's block.
    private val knot: BlockPos? =
        (before.get("leash") as? IntArrayTag)?.asIntArray?.takeIf { it.size == COORDINATES }?.let { BlockPos(it[0], it[1], it[2]) }

    // Home, it gets back into what it sat in: a cow in a boat the griefer rode off. Whichever of the two gets home
    // second seats them, the other is not there yet. One that did not get home stays out. One let go from a fence is
    // tied to it again. [then] is told whether it got home, once that is known: a teleport may be refused.
    // The answer may be there before it is asked for, and is then heard on the thread of the region the mob left: what
    // is done to it at home waits for its own thread there.
    fun bring(plugin: Plugin, entity: Entity, then: (Boolean) -> Unit) {
        val at = place ?: return then(false)
        entity.teleportAsync(at).whenComplete { answer, _ ->
            val arrived = answer == true
            then(arrived)
            if (arrived) {
                entity.scheduler.run(plugin, { _ ->
                    seat(seatsOf(entity.uniqueId, before))
                    knot?.let { tieBack(entity, it) }
                }, null)
            }
        }
    }

    // Where it stood, let go and seated as it sat.
    fun holds(entity: Entity): Boolean {
        // A home that cannot be reached, in a world that is not loaded, leaves it as it can be, as a fence that is gone does.
        val pos = place ?: return true
        val at = entity.location
        val near = listOf(at.x - pos.x, at.y - pos.y, at.z - pos.z).all { abs(it) < 1 }
        return entity.world == pos.world && near && seatedAsBefore(entity) && !leashed(entity)
    }

    private fun seatedAsBefore(entity: Entity): Boolean {
        // A player aboard is never in the snapshot, so one still riding it is not as it was.
        val below = entity.vehicle?.let { entity.uniqueId to it.uniqueId }
        val seated = listOfNotNull(below) + entity.passengers.map { it.uniqueId to entity.uniqueId }
        return seated.toSet() == seatsOf(entity.uniqueId, before).toSet()
    }

    // By anybody but the fence it stood tied to, or by nobody where that one stands.
    private fun leashed(entity: Entity): Boolean {
        val tied = ((entity as CraftEntity).handle as? NmsLeashable)?.leashHolder
        // A fence that is gone cannot be tied to again, and a mob let go there is as it can be.
        val fence = knot?.takeIf { fenceAt(entity, it) } ?: return tied != null
        return (tied as? LeashFenceKnotEntity)?.pos != fence
    }

    // Only to a fence that stands: one broken with the knot is back by now if the same rollback put it back.
    private fun tieBack(entity: Entity, fence: BlockPos) {
        val handle = (entity as CraftEntity).handle
        val level = handle.level() as? ServerLevel ?: return
        if (handle !is NmsLeashable || !fenceAt(entity, fence)) return
        handle.setLeashedTo(LeashFenceKnotEntity.getOrCreateKnot(level, fence), true)
    }

    // Read only where this thread owns it.
    private fun fenceAt(entity: Entity, fence: BlockPos): Boolean =
        Bukkit.isOwnedByCurrentRegion(entity.world, blockToSectionCoord(fence.x), blockToSectionCoord(fence.z)) &&
            (entity as CraftEntity).handle.level().getBlockState(fence).`is`(BlockTags.FENCES)
}
