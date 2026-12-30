package io.pfaumc.pfauprotect.capture.block

import io.papermc.paper.event.player.PlayerLecternPageChangeEvent
import io.papermc.paper.event.player.PlayerLecternPageChangeEvent.PageChangeDirection
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.playerStub
import io.pfaumc.pfauprotect.rollback.pageOf
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.stub
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.core.component.DataComponents
import net.minecraft.server.network.Filterable
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.WritableBookContent
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.bukkit.block.Block
import org.bukkit.block.Lectern
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.LecternInventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID
import net.minecraft.world.item.ItemStack as NmsItemStack

@ExtendWith(Vanilla::class)
class LecternCaptureTest : BothPlanes() {
    override val world: UUID = UUID.fromString("00000000-0000-4000-8000-000000000002")

    private var stopping = false
    private val listener by lazy { LecternCaptureListener(logs) { !stopping } }

    // Where the book on the lectern stands open.
    private var page = 0

    // Air where it stood: a book still open then is shut with nothing to hold it.
    private var broken = false

    private val lectern by lazy {
        val state = Blocks.LECTERN.defaultBlockState().setValue(BlockStateProperties.HAS_BOOK, true).asBlockData()
        val at = mapOf("getWorld" to worldStub(world), "getX" to 9, "getY" to 70, "getZ" to 9, "getBlockData" to state)
        val pageNow = { _: Array<out Any?> -> page }
        stub(Lectern::class.java, mapOf("getBlock" to stub(Block::class.java, at), "getPage" to pageNow))
    }
    private val inventory by lazy {
        val holder = { _: Array<out Any?> -> lectern.takeUnless { broken } }
        stub(LecternInventory::class.java, mapOf("getHolder" to holder))
    }

    private fun view(reader: UUID) =
        stub(InventoryView::class.java, mapOf("getTopInventory" to inventory, "getPlayer" to playerStub(reader)))

    private fun turn(by: UUID, to: Int) {
        val book = NmsItemStack(Items.WRITABLE_BOOK)
        book.set(DataComponents.WRITABLE_BOOK_CONTENT, WritableBookContent(List(3) { Filterable.passThrough("page $it") }))
        val way = if (to > page) PageChangeDirection.RIGHT else PageChangeDirection.LEFT
        val item = CraftItemStack.asBukkitCopy(book)
        listener.onPageTurn(PlayerLecternPageChangeEvent(playerStub(by), inventory, lectern, item, way, page, to))
        page = to.coerceIn(0, 2)
    }

    private fun rows(): List<BlockRow> {
        shared.drain()
        log.drain()
        return log.at(9, 70, 9, 0, Long.MAX_VALUE, limit = 100, reverse = false)
    }

    private fun told() = rows().map { row ->
        Triple(row.actor, pageOf(shared.payload(row.payloadBefore!!)), pageOf(shared.payload(row.payloadAfter!!)))
    }

    // The server asks for the page past the last one too, and the lectern stays where it is. The book itself is kept out
    // of the row: put back from it, a book taken since would be there twice.
    @ParameterizedTest
    @CsvSource("0, 1, 1", "2, 1, 1", "2, 3, ", "0, -1, ")
    fun `a page turned on a lectern is filed on whoever turned it`(from: Int, asked: Int, to: Int?) {
        page = from
        turn(bob, asked)

        assertEquals(listOfNotNull(to).map { Triple(bob, from, it) }, told())
        val row = rows().singleOrNull() ?: return
        assertEquals(Cause.BLK_LECTERN_PAGE, row.cause)
        assertEquals(row.stateBefore, row.stateAfter)
        assertEquals(setOf("Page"), nbtOf(shared.payload(row.payloadAfter!!)!!).keySet())
    }

    // Put back by a rollback, the book opens at the first page unless a row says where it lay.
    @Test
    fun `a book taken off tells where it was open`() {
        page = 2
        listener.onTake(PlayerTakeLecternBookEvent(playerStub(bob), inventory, lectern))
        assertEquals(listOf(Triple(bob, 2, 0)), told())
    }

    // The server says nothing of a link followed: it shows at the next turn, and at the latest when the book is shut.
    @Test
    fun `a page a link led to is filed on the reader`() {
        listener.onOpen(InventoryOpenEvent(view(bob)))
        page = 2
        turn(bob, 1)
        page = 0
        listener.onClose(InventoryCloseEvent(view(bob)))
        assertEquals(listOf(Triple(bob, 0, 2), Triple(bob, 2, 1), Triple(bob, 1, 0)), told())
    }

    @Test
    fun `a page a link led to is on nobody while two read`() {
        for (reader in listOf(alice, bob)) listener.onOpen(InventoryOpenEvent(view(reader)))
        page = 1
        listener.onClose(InventoryCloseEvent(view(bob)))
        page = 2
        listener.onClose(InventoryCloseEvent(view(alice)))
        // Nobody has it open now: what is turned meanwhile is not looked for.
        page = 0
        listener.onOpen(InventoryOpenEvent(view(bob)))
        listener.onClose(InventoryCloseEvent(view(bob)))
        assertEquals(listOf(Triple(null, 0, 1), Triple(alice, 1, 2)), told())
    }

    // The server shuts every book as it stops, on a thread that may not read a block.
    @Test
    fun `a book shut where the lectern may not be read leaves nothing for the next one there`() {
        listener.onOpen(InventoryOpenEvent(view(bob)))
        page = 2
        stopping = true
        listener.onClose(InventoryCloseEvent(view(bob)))
        stopping = false
        listener.onOpen(InventoryOpenEvent(view(alice)))
        listener.onClose(InventoryCloseEvent(view(alice)))
        assertTrue(told().isEmpty())
    }

    // Another lectern put there since opens at a page of its own, and nobody turned it.
    @Test
    fun `a lectern broken under its reader leaves nothing for the next one there`() {
        listener.onOpen(InventoryOpenEvent(view(bob)))
        turn(bob, 1)
        broken = true
        listener.onClose(InventoryCloseEvent(view(bob)))
        broken = false
        page = 0
        listener.onOpen(InventoryOpenEvent(view(alice)))
        listener.onClose(InventoryCloseEvent(view(alice)))
        assertEquals(listOf(Triple(bob, 0, 1)), told())
    }
}
