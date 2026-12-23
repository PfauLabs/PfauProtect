package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.storage.BlockChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** Rollbacks read from both planes into a plan. */
open class PlannedRollbacks : BothPlanes() {
    internal fun around(filter: RowFilter, from: Long = 0, column: Boolean = false, to: Long = Long.MAX_VALUE): Planned {
        val reading = RollbackReader(shared, logs).around(world, 0, 64, 0, 15, from, to, filter, column)
        return reading as? Planned ?: throw AssertionError((reading as Refused).reason)
    }

    internal fun rollbackFilter(vararg users: UUID, causes: Set<Cause>? = null) =
        RowFilter(shared, LookupQuery(causes = causes), users.map { setOf(it) }, rollback = true)

    internal fun positions(planned: Planned) = planned.chunks.flatMap { it.positions }

    internal fun steps(planned: Planned) = positions(planned).flatMap { it.steps }
}

/** What a position goes back to where the window opens, or closes, in the middle of what was done there. */
@ExtendWith(Vanilla::class)
class RollbackWindowTest : PlannedRollbacks() {
    // Alice put stone down before the window and blew it up inside; an earlier rollback had already put the
    // air back. From the window's start the position would get her stone again; it stands as before
    // her, so there is nothing to do. Where it does not, the window's start is still what it goes back to.
    @Test
    fun `a position standing as before the player first touched it is left alone`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_TNT, T0 + 100, actor = alice)))
        log.drain()

        val planned = around(rollbackFilter(alice), from = T0 + 50)
        val position = positions(planned).single()
        assertEquals(AIR, position.origin)
        assertNull(settle(AIR, position.steps, position.origin).back)
    }

    // Alice built a chest long ago and a creeper blew it up inside the window. A rollback of the place names
    // nobody, so there is no "before her" to stop at: the window is undone and the chest stands again.
    @Test
    fun `a rollback of a place puts back what stood at the window's start whoever built it`() {
        val chest = "minecraft:chest[facing=south,type=single,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, chest, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, chest, AIR, Cause.BLK_CREEPER, T0 + 100, Confidence.AGGRO, actor = bob)))
        log.drain()

        val position = positions(around(rollbackFilter(), from = T0 + 50)).single()
        assertNull(position.origin)
        assertEquals(chest, settle(AIR, position.steps, position.origin).back?.before)
    }

    // A row stamped with the window's very start is the window's: undone, and not also read as what the
    // position stood as before it, where Bob's stone would otherwise be taken for her beginning.
    @Test
    fun `a row at the window's start is in the window and not before it`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 100, actor = alice)))
        log.drain()

        val position = positions(around(rollbackFilter(alice), from = T0 + 100)).single()
        assertEquals(listOf(STONE to DIRT), position.steps.map { it.before to it.after })
        assertNull(position.origin)
    }

    // Alice burnt a leaf before the window; a command put it back inside it, and she burnt it again. Air stands
    // as before her first burning, but the window opens on the command's leaf, and that is what goes back.
    @Test
    fun `a position somebody else changed inside the window goes back to the window's start`() {
        val leaf = "minecraft:oak_leaves[distance=2,persistent=false,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, leaf, AIR, Cause.BLK_FIRE_BURN, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, leaf, Cause.BLK_COMMAND, T0 + 100)))
        log.submit(listOf(BlockChange(1, 64, 1, leaf, AIR, Cause.BLK_FIRE_BURN, T0 + 200, actor = alice)))
        log.drain()

        val planned = around(rollbackFilter(alice), from = T0 + 50)
        val position = positions(planned).single()
        assertNull(position.origin)
        assertEquals(leaf, settle(AIR, position.steps, position.origin).back?.before)
    }

    // A rewritten text leaves the state as it was, so only the log tells that what stands there is no longer hers.
    @Test
    fun `a sign somebody rewrote after the window keeps their text`() {
        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        fun rewritten(at: Long, actor: UUID, from: Byte, to: Byte) {
            val row = BlockChange(1, 64, 1, sign, sign, Cause.BLK_SIGN_EDIT, at, actor = actor)
            log.submit(listOf(row.copy(payloadBefore = byteArrayOf(from), payloadAfter = byteArrayOf(to))))
            log.drain()
        }

        fun decided(text: Byte): Decision {
            val position = positions(around(rollbackFilter(alice), from = T0 + 50, to = T0 + 150)).single()
            return decide(sign, byteArrayOf(text), { false }, position)
        }

        rewritten(T0, alice, 1, 2)
        rewritten(T0 + 100, alice, 2, 3)
        assertTrue(decided(3).retagged)
        rewritten(T0 + 200, bob, 3, 4)
        assertTrue(decided(4).settled.conflict)
        assertFalse(decided(4).retagged)
    }
}
