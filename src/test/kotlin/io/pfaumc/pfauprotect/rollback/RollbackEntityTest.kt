package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.boxAround
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.world
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

@ExtendWith(Vanilla::class)
class RollbackEntityTest : BothPlanes() {
    // An allay robbed of its item and then handed another flies off after the thief: the first row is the change,
    // the leading comes after it, and the rollback still brings it home from where the first row found it.
    @Test
    fun `an entity changed and then led away goes back home`() {
        val nbt = bytesOf(CompoundTag())
        fun row(x: Int, kind: EntityKind, cause: Cause, uuid: UUID, at: Long): EntityChange {
            val after = nbt.takeIf { kind == EntityKind.CHANGED }
            return EntityChange(x, 64, 3, kind, cause, "minecraft:allay", uuid, at, actor = alice, before = nbt, after = after)
        }
        val robbed = UUID.randomUUID()
        val renamed = UUID.randomUUID()
        log.submit(listOf(row(6, EntityKind.CHANGED, Cause.ENTITY_CHANGED, robbed, T0)))
        log.submit(listOf(row(6, EntityKind.MOVED, Cause.ENTITY_LED, robbed, T0 + 5)))
        log.submit(listOf(row(7, EntityKind.CHANGED, Cause.ENTITY_CHANGED, renamed, T0)))
        // A rollback that led a tamed horse home and untamed it writes both, and undoing it does both again.
        val undone = UUID.randomUUID()
        log.submit(listOf(EntityKind.MOVED, EntityKind.CHANGED).map { row(8, it, Cause.ROLLBACK, undone, T0) })
        log.drain()

        fun plans(query: LookupQuery): Map<UUID, EntityPlan> {
            val filter = RowFilter(shared, query, listOf(setOf(alice)), rollback = true)
            val planned = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, filter) as Planned
            return planned.chunks.flatMap { it.positions }.flatMap { it.entities }.associateBy { it.uuid }
        }
        val plans = plans(LookupQuery())
        assertEquals(EntityKind.CHANGED, plans.getValue(robbed).oldest.kind)
        assertTrue(plans.getValue(robbed).led)
        assertTrue(plans.getValue(robbed).changed)
        assertFalse(plans.getValue(renamed).led)
        val undoing = plans(LookupQuery(causes = setOf(Cause.ROLLBACK))).getValue(undone)
        assertTrue(undoing.led && undoing.changed)
    }

    // Alice fills a frame and changes the item; what she left is compared with what hangs there now.
    @Test
    fun `a frame somebody else filled since is left alone`() {
        fun holding(item: String?) = bytesOf(CompoundTag().apply { item?.let { put("Item", CompoundTag().apply { putString("id", it) }) } })
        val frame = UUID.randomUUID()
        fun change(before: String?, after: String?, at: Long) = EntityChange(
            6, 64, 3, EntityKind.CHANGED, Cause.ENTITY_CHANGED, "minecraft:item_frame", frame, at,
            actor = alice, before = holding(before), after = holding(after),
        )
        log.submit(listOf(change(null, "minecraft:dirt", T0)))
        log.submit(listOf(change("minecraft:dirt", "minecraft:emerald", T0 + 5)))
        log.drain()

        val filter = RowFilter(shared, LookupQuery(), listOf(setOf(alice)), rollback = true)
        val planned = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, filter) as Planned
        val left = planned.chunks.flatMap { it.positions }.flatMap { it.entities }.single().left
        assertFalse(refilled(left, holding("minecraft:emerald")))
        assertTrue(refilled(left, holding("minecraft:diamond")), "another's item")
        assertTrue(refilled(left, holding(null)), "hers taken out by another")
        assertFalse(refilled(null, holding("minecraft:diamond")), "no such payload, or no frame")
    }
}
