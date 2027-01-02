package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.rollback.Setting
import io.pfaumc.pfauprotect.storage.BlockRow
import net.minecraft.core.BlockPos
import net.minecraft.world.entity.EntityEquipment
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

@ExtendWith(Vanilla::class)
class CrafterCaptureTest : BothPlanes() {
    private class Crafter : CrafterBlockEntity(BlockPos(9, 70, 9), Blocks.CRAFTER.defaultBlockState()) {
        // The window the server opens, with nobody's inventory under it: no player is needed for the slots.
        fun window(): AbstractContainerMenu = createMenu(1, NOBODYS)
    }

    private companion object {
        val NOBODYS: Inventory = Inventory::class.java.getConstructor(Player::class.java, EntityEquipment::class.java)
            .newInstance(null, EntityEquipment())
    }

    private val listener by lazy { CrafterCaptureListener(logs, { ServerRegistries.access }) { !stopping } }
    private var stopping = false
    private val crafter by lazy {
        ServerRegistries.access
        Crafter()
    }

    private fun open(viewer: UUID) = crafter.window().also { listener.opened(it, viewer, world) }

    private fun rows(): List<BlockRow> {
        drainBoth()
        return log.at(9, 70, 9, 0, Long.MAX_VALUE, limit = 100, reverse = false)
    }

    private fun disabled(payload: Long) = Setting.of(shared.payload(payload))?.disabled

    private fun told() = rows().map { row ->
        Triple(row.actor, disabled(row.payloadBefore!!), disabled(row.payloadAfter!!))
    }

    // What the server does with the packet of a click, and the window's own tick after it.
    @Test
    fun `a slot switched off and on is filed on whoever has the crafter open`() {
        crafter.setSlotState(2, false)
        crafter.setItem(0, ItemStack(Items.DIAMOND))
        val window = open(bob)
        crafter.setSlotState(5, false)
        window.broadcastChanges()
        window.broadcastChanges()
        crafter.setSlotState(2, true)
        window.broadcastChanges()

        assertEquals(listOf(Triple(bob, listOf(2), listOf(2, 5)), Triple(bob, listOf(2, 5), listOf(5))), told())
        val row = rows().first()
        assertEquals(Cause.BLK_CRAFTER_SLOT to row.stateBefore, row.cause to row.stateAfter)
        assertFalse("Items" in nbtOf(shared.payload(row.payloadAfter!!)!!), "put back from it, the diamond would be there twice")
    }

    @Test
    fun `a slot switched in the tick the window shuts is filed too, and nothing after it`() {
        val window = open(bob)
        crafter.setSlotState(5, false)
        listener.closed(window, bob)
        crafter.setSlotState(6, false)
        window.broadcastChanges()
        listener.closed(open(alice), alice)

        assertEquals(listOf(Triple(bob, emptyList<Int>(), listOf(5))), told())
    }

    @Test
    fun `a slot switched while two look is one row on nobody`() {
        val windows = listOf(open(alice), open(bob))
        crafter.setSlotState(5, false)
        windows.forEach { it.broadcastChanges() }
        listener.closed(windows[0], alice)
        crafter.setSlotState(5, true)
        windows[1].broadcastChanges()

        assertEquals(listOf(Triple(null, emptyList<Int>(), listOf(5)), Triple(bob, listOf(5), emptyList<Int>())), told())
    }

    @Test
    fun `a slot switched in the tick another opens the crafter is its switcher's`() {
        open(bob)
        crafter.setSlotState(5, false)
        open(alice)

        assertEquals(listOf(Triple(bob, emptyList<Int>(), listOf(5))), told())
    }

    // The server shuts every window as it stops, on a thread that may not read a block.
    @Test
    fun `a window shut where the crafter may not be read leaves nothing for the next one there`() {
        val window = open(bob)
        crafter.setSlotState(5, false)
        stopping = true
        listener.closed(window, bob)
        stopping = false
        listener.closed(open(alice), alice)

        assertTrue(told().isEmpty())
    }

    @Test
    fun `a slot a rollback switched in an open window is not its viewer's`() {
        val window = open(bob)
        crafter.setSlotState(5, false)
        CrafterCaptureListener.seen(crafter)
        window.broadcastChanges()
        crafter.setSlotState(6, false)
        window.broadcastChanges()

        assertEquals(listOf(Triple(bob, listOf(5), listOf(5, 6))), told())
    }

    @Test
    fun `a slot a command switched in an open window is not its viewer's`() {
        val window = open(bob)
        crafter.setSlotState(5, false)
        CrafterCaptureListener.seen { it.blockPos == crafter.blockPos }
        window.broadcastChanges()
        crafter.setSlotState(6, false)
        CrafterCaptureListener.seen { it.blockPos == BlockPos.ZERO }
        window.broadcastChanges()

        assertEquals(listOf(Triple(bob, listOf(5), listOf(5, 6))), told())
    }

    @Test
    fun `a slot switched in the tick of a command, ahead of it, is its viewer's`() {
        val window = open(bob)
        crafter.setSlotState(5, false)
        CrafterCaptureListener.told { it.blockPos == crafter.blockPos }
        crafter.setSlotState(6, false)
        CrafterCaptureListener.seen { it.blockPos == crafter.blockPos }
        window.broadcastChanges()

        assertEquals(listOf(Triple(bob, emptyList<Int>(), listOf(5))), told())
    }

    @Test
    fun `items moving through an open crafter are no switch`() {
        val window = open(bob)
        crafter.setItem(0, ItemStack(Items.DIAMOND))
        crafter.setTriggered(true)
        window.broadcastChanges()
        listener.closed(window, bob)

        assertTrue(told().isEmpty())
    }
}
