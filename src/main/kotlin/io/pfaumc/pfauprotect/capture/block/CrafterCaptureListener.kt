package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import net.minecraft.core.HolderLookup
import net.minecraft.server.MinecraftServer
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerListener
import net.minecraft.world.inventory.CrafterMenu
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.craftbukkit.inventory.CraftInventoryView
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.inventory.InventoryView
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val CHUNK_SHIFT = 4

/**
 * The slots of a crafter a player switches off and on. The server raises no event for it, but the open window hears of
 * every such change within a tick, so each window is listened to while it is open.
 */
class CrafterCaptureListener(
    private val logs: BlockLogs,
    private val registries: () -> HolderLookup.Provider = { MinecraftServer.getServer().registryAccess() },
    // Whether this thread may read the crafter: none may while the server stops, and the windows open then are shut all the same.
    private val owned: (CrafterBlockEntity) -> Boolean = { at ->
        at.level?.let { Bukkit.isOwnedByCurrentRegion(it.world, at.blockPos.x shr CHUNK_SHIFT, at.blockPos.z shr CHUNK_SHIFT) } == true
    },
) : Listener {
    // A crafter somebody looks into: which slots were off when last seen, who files a switch of them, and who has it open.
    private class Opened(val world: UUID, @Volatile var disabled: List<Int>, val look: (CrafterBlockEntity) -> Unit) {
        val viewers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    }

    private val watch = object : ContainerListener {
        override fun slotChanged(container: AbstractContainerMenu, slotIndex: Int, itemStack: ItemStack) = Unit

        override fun dataChanged(container: AbstractContainerMenu, id: Int, value: Int) {
            crafterOf(container)?.let(::look)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        // A spectator switches nothing, and counted in would only hide who does.
        if (event.player.gameMode == GameMode.SPECTATOR) return
        menuOf(event.view)?.let { opened(it, event.player.uniqueId, event.player.world.uid) }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        menuOf(event.view)?.let { closed(it, event.player.uniqueId) }
    }

    internal fun opened(menu: AbstractContainerMenu, viewer: UUID, world: UUID) {
        val crafter = crafterOf(menu) ?: return
        // What the one before switched in this very tick is theirs, and told of before there are two.
        look(crafter)
        // In one step: with no viewer yet, a window shut in another region meanwhile would take it off the list.
        opened.compute(crafter) { _, seen -> (seen ?: Opened(world, disabledIn(crafter), ::look)).also { it.viewers += viewer } }
        menu.addSlotListener(watch)
    }

    internal fun closed(menu: AbstractContainerMenu, viewer: UUID) {
        val crafter = crafterOf(menu) ?: return
        // Switched in the very tick the window shuts, a slot is told of to no window any more.
        if (owned(crafter)) look(crafter)
        opened.computeIfPresent(crafter) { _, seen ->
            seen.viewers -= viewer
            seen.takeIf { it.viewers.isNotEmpty() }
        }
    }

    // Which of several viewers switched it nothing tells.
    private fun look(crafter: CrafterBlockEntity) {
        val seen = opened[crafter] ?: return
        val (from, to) = seen.disabled to disabledIn(crafter)
        if (from == to || crafter.isRemoved) return
        seen.disabled = to
        val at = crafter.blockPos
        val state = crafter.blockState.asBlockData().asString
        val tag = crafter.saveWithoutMetadata(registries())
        logs.get(seen.world)?.submit(
            BlockChange(
                at.x, at.y, at.z, state, state, Cause.BLK_CRAFTER_SLOT,
                actor = seen.viewers.singleOrNull(), payloadBefore = slotsPayload(tag, from), payloadAfter = slotsPayload(tag, to),
            ),
        )
    }

    companion object {
        // By the block entity itself: another crafter put in the place of one broken under its viewer is not that one.
        private val opened = ConcurrentHashMap<CrafterBlockEntity, Opened>()

        /** Takes the slots as they are now for known: what a rollback switched in an open window is not its viewer's doing. */
        internal fun seen(crafter: CrafterBlockEntity) {
            opened[crafter]?.disabled = disabledIn(crafter)
        }

        /** The same of every open crafter that is [there], all this thread's own: a command has a row of its own for its switches. */
        internal fun seen(there: (CrafterBlockEntity) -> Boolean) = opened.keys.filter(there).forEach(::seen)

        /**
         * Files what the viewers of every open crafter that is [there] switched and no window has told of yet: ahead of a command
         * or a rollback, whose own switches are taken for [seen] after it.
         */
        internal fun told(there: (CrafterBlockEntity) -> Boolean) {
            for ((crafter, seen) in opened) if (there(crafter)) seen.look(crafter)
        }
    }
}

private fun menuOf(view: InventoryView): AbstractContainerMenu? = (view as? CraftInventoryView<*, *>)?.handle

private fun crafterOf(menu: AbstractContainerMenu): CrafterBlockEntity? = (menu as? CrafterMenu)?.container as? CrafterBlockEntity

internal fun disabledIn(crafter: CrafterBlockEntity): List<Int> = (0 until crafter.containerSize).filter(crafter::isSlotDisabled)
