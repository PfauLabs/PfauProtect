package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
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
        log.drain()

        val filter = RowFilter(shared, LookupQuery(), listOf(setOf(alice)), rollback = true)
        val planned = RollbackReader(shared, logs).around(world, 0, 64, 0, 15, 0, Long.MAX_VALUE, filter, false) as Planned
        val plans = planned.chunks.flatMap { it.positions }.flatMap { it.entities }.associateBy { it.uuid }
        assertEquals(EntityKind.CHANGED, plans.getValue(robbed).oldest.kind)
        assertTrue(plans.getValue(robbed).led)
        assertFalse(plans.getValue(renamed).led)
    }
}
