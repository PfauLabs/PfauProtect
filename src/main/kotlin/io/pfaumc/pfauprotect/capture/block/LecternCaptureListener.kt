package io.pfaumc.pfauprotect.capture.block

import io.papermc.paper.event.player.PlayerLecternPageChangeEvent
import io.pfaumc.pfauprotect.capture.item.positionOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import net.minecraft.core.component.DataComponents
import org.bukkit.Bukkit
import org.bukkit.block.Block
import org.bukkit.block.Lectern
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.LecternInventory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private fun pagesOf(book: ItemStack): Int {
    val item = CraftItemStack.asNMSCopy(book)
    val pages = item.get(DataComponents.WRITTEN_BOOK_CONTENT)?.pages() ?: item.get(DataComponents.WRITABLE_BOOK_CONTENT)?.pages()
    return pages?.size ?: 0
}

/**
 * The page a book on a lectern stands open at, by whoever turned it. A link inside a book jumps to its page with no event
 * of its own, so the page is looked at again with the next turn, the taking of the book and the shutting of it.
 */
class LecternCaptureListener(
    private val logs: BlockLogs,
    // Whether this thread may read the lectern: none may while the server stops, and the books open then are shut all the same.
    private val owned: (Inventory) -> Boolean = { it.location?.let(Bukkit::isOwnedByCurrentRegion) == true },
) : Listener {
    // A book somebody looks into: where it was open when last seen, and who has it open.
    private class Opened(@Volatile var page: Int) {
        val readers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    }

    private val opened = ConcurrentHashMap<WorldBlock, Opened>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        // Its holder is a copy of the whole block, and every chest there is comes through here.
        val lectern = (event.inventory as? LecternInventory)?.holder ?: return
        // In one step: with no reader yet, a book shut in another region meanwhile would take it off the list.
        opened.compute(positionOf(lectern.block)) { _, book -> (book ?: Opened(lectern.page)).also { it.readers += event.player.uniqueId } }
    }

    // Raised before the page is set, with the page asked for: past the last one the lectern stays where it is.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPageTurn(event: PlayerLecternPageChangeEvent) {
        val block = event.lectern?.block ?: return
        jumped(block, event.oldPage)
        turned(block, event.oldPage, event.newPage.coerceIn(0, maxOf(pagesOf(event.book) - 1, 0)), event.player.uniqueId)
    }

    // Put back on its lectern a book opens at the first page: where it was open when taken, only this says.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTake(event: PlayerTakeLecternBookEvent) {
        val lectern = event.lectern ?: return
        jumped(lectern.block, lectern.page)
        turned(lectern.block, lectern.page, 0, event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        if (event.inventory !is LecternInventory) return
        // Broken under its reader, it is no lectern any more by the time their book is shut: they read none of them now.
        if (owned(event.inventory)) (event.inventory.holder as? Lectern)?.let { jumped(it.block, it.page) }
        for (at in opened.keys) {
            opened.computeIfPresent(at) { _, book ->
                book.readers -= event.player.uniqueId
                book.takeIf { it.readers.isNotEmpty() }
            }
        }
    }

    // Which of several readers followed the link nothing tells.
    // ponytail: a page a rollback turned under an open book reads as the reader's own; a row more, and undone it changes nothing.
    private fun jumped(block: Block, page: Int) {
        val book = opened[positionOf(block)] ?: return
        turned(block, book.page, page, book.readers.singleOrNull())
    }

    private fun turned(block: Block, from: Int, to: Int, by: UUID?) {
        if (from == to) return
        opened[positionOf(block)]?.page = to
        val state = block.blockData.asString
        logs.get(block.world.uid)?.submit(
            BlockChange(
                block.x, block.y, block.z, state, state, Cause.BLK_LECTERN_PAGE,
                actor = by, payloadBefore = pagePayload(from), payloadAfter = pagePayload(to),
            ),
        )
    }
}
