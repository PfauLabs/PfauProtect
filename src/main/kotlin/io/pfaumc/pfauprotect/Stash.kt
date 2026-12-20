package io.pfaumc.pfauprotect

import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import io.pfaumc.pfauprotect.capture.item.playerHolders
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import org.bukkit.GameMode
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType

// Inventory indices 0..40 (storage, armour, offhand) and the cursor.
private const val CURSOR = 41
private const val STASH_SLOTS = CURSOR + 1
private val KEY = NamespacedKey("pfauprotect", "creative_stash")

fun hasStash(player: Player): Boolean = player.persistentDataContainer.has(KEY)

/**
 * Whether the creative rules bind this player now: while a stash stands, or in creative about to get one. A mode
 * switched from another region is stashed or unstashed a tick later, and in that tick the slots still hold
 * creative items (survival mode, stash not yet given back) or survival ones (creative, stash not yet made).
 */
fun restricted(player: Player): Boolean = hasStash(player) || (player.gameMode == GameMode.CREATIVE && stashPending(player))

/** In creative, owed a stash and not given it yet: the survival inventory is still in the slots. */
fun stashPending(player: Player): Boolean = Settings.creativeEnabled && !hasStash(player) && !player.hasPermission(UNRESTRICTED_PERMISSION)

/** The stashed stacks by index, empty when there is no stash. */
fun stashContents(player: Player): List<ItemStack?> {
    val bytes = player.persistentDataContainer.get(KEY, PersistentDataType.BYTE_ARRAY) ?: return emptyList()
    return ItemStack.deserializeItemsFromBytes(bytes).toList()
}

/** Replaces the stash with an edited list of the same shape, e.g. after a rollback took items out of it. */
fun rewriteStash(player: Player, items: List<ItemStack?>) {
    val bytes = ItemStack.serializeItemsAsBytes(items.map { it ?: ItemStack.empty() })
    player.persistentDataContainer.set(KEY, PersistentDataType.BYTE_ARRAY, bytes)
}

/** The survival inventory moves into the player's PDC on entering creative and back on leaving it. */
class Stash(private val capture: ContainerCaptureListener, private val codec: ItemFormCodec) {
    fun enter(player: Player) {
        // The grid and the cursor go back to the inventory through normal capture before it is emptied.
        player.closeInventory()
        capture.rewrite(player) {
            val held = carried(player)
            val rows = transfers(held, Cause.CREATIVE_STASH) { i -> own(player, i) to CreativeStash(player.uniqueId, i) }
            rewriteStash(player, held)
            player.inventory.clear()
            player.setItemOnCursor(null)
            rows
        }
    }

    fun leave(player: Player) {
        player.closeInventory()
        capture.rewrite(player) {
            val back = stashContents(player)
            val rows = transfers(carried(player), Cause.CREATIVE_SET) { i -> own(player, i) to Void } +
                transfers(back, Cause.CREATIVE_UNSTASH) { i -> CreativeStash(player.uniqueId, i) to own(player, i) }
            val inventory = player.inventory
            inventory.clear()
            for (i in 0 until CURSOR) inventory.setItem(i, back.getOrNull(i))
            player.setItemOnCursor(back.getOrNull(CURSOR))
            player.persistentDataContainer.remove(KEY)
            rows
        }
    }

    private fun carried(player: Player): List<ItemStack?> =
        List(STASH_SLOTS) { if (it == CURSOR) player.itemOnCursor.clone() else player.inventory.getItem(it)?.clone() }

    private fun own(player: Player, index: Int): Holder =
        if (index == CURSOR) PlayerCursor(player.uniqueId) else playerHolders(player.uniqueId, player.inventory)(index)

    // One row per non-empty stack, all at one moment: the swap is a single act.
    private fun transfers(stacks: List<ItemStack?>, cause: Cause, ends: (Int) -> Pair<Holder, Holder>): List<Transfer> {
        val now = System.currentTimeMillis()
        return stacks.mapIndexedNotNull { i, stack ->
            val item = codec.encodeOrNull(stack) ?: return@mapIndexedNotNull null
            val (from, to) = ends(i)
            Transfer(cause, from, to, item.key, item.count, now)
        }
    }
}
