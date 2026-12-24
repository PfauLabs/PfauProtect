package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import io.pfaumc.pfauprotect.capture.item.Intent
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.capture.item.withContents
import io.pfaumc.pfauprotect.command.itemKey
import io.pfaumc.pfauprotect.hasStash
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.rewriteStash
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.stashContents
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID
import java.util.logging.Level
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin

/** Whose word a take or a give goes by, and who hears of it: nobody, on the join of a player who owed it. */
internal class Order(val actor: UUID?, val sender: CommandSender?)

/** What taking from players and giving to them work with. */
internal class Tools(
    val plugin: Plugin,
    val ledger: RocksItemLog,
    val codec: ItemFormCodec,
    val capture: ContainerCaptureListener,
    val items: WorldItemListener,
    val sink: (List<Transfer>) -> Unit,
) {
    fun name(formId: Long): String = itemKey(ledger, formId) ?: "item form $formId"

    fun offThread(action: () -> Unit) {
        Bukkit.getAsyncScheduler().runNow(plugin) { action() }
    }

    /**
     * Runs `action` on the player's own thread once their join is read. A player who leaves between the two gets
     * `left` instead, whether they left before the task was queued (a null task) or after.
     */
    fun onPlayer(player: Player, left: () -> Unit, action: () -> Unit) {
        player.scheduler.run(plugin, { capture.afterJoinRead(player, retired = left, action) }, left) ?: left()
    }

    fun tell(order: Order, message: Phrase) {
        if (order.sender != null) order.sender.sayNamed(message.text) else plugin.logger.info("rollback at join:$message")
    }
}

/**
 * So many of a form for a player, into the slots it left first. A box or a bundle among them comes back as it
 * was at `asOf`; at 0, which is also what a debt from before that moment was kept says, as its form alone.
 */
internal class Gift(val formId: Long, val qty: Int, val slots: List<Int> = emptyList(), val asOf: Long = 0)

/** Puts items out of nothing into players' hands, or on the list of what they are owed. */
internal class Giving(private val tools: Tools) {
    private val ledger = tools.ledger
    private val codec = tools.codec

    /**
     * What fits goes in now, through the pass as a reason for the gain; what does not, at their next join.
     */
    fun give(player: UUID, gift: Gift, order: Order) {
        val oweLater = { tools.offThread { owe(player, gift, order) } }
        val online = Bukkit.getPlayer(player)
        val form = ledger.form(gift.formId)
        if (online == null || form == null) {
            oweLater()
            return
        }
        val toThem = { made: Made -> tools.onPlayer(online, oweLater) { toPlayer(online, gift, made, order) } }
        val plain = codec.decode(form, 1, null)
        if (gift.asOf <= 0 || NestedItems.ownerOf(plain) == null) {
            toThem(Made(plain))
            return
        }
        // Only a container item waits for the ledger read; a failed one leaves it owed rather than lost.
        tools.offThread {
            val made = readHeld(gift.formId, "owed instead") { withContents(ledger, codec, form, 1, null, gift.asOf) }
            if (made == null) owe(player, gift, order) else toThem(made)
        }
    }

    /** What a debt to a player is given as; null, and `failed` told, when its contents could not be read. Off the region threads. */
    fun madeOwed(item: OwedItem, failed: () -> Unit): Made? = readHeld(item.formId, "still owed", failed) {
        ledger.form(item.formId)?.let { form ->
            if (item.since > 0) withContents(ledger, codec, form, 1, null, item.since) else Made(codec.decode(form, 1, null))
        }
    }

    // Whatever the read fails with, the item stays owed rather than being lost or given empty.
    @Suppress("TooGenericExceptionCaught")
    private inline fun readHeld(formId: Long, instead: String, failed: () -> Unit = {}, read: () -> Made?): Made? = try {
        read()
    } catch (failure: Exception) {
        tools.plugin.logger.log(Level.WARNING, "reading what ${tools.name(formId)} held failed; $instead", failure)
        failed()
        null
    }

    private fun owe(player: UUID, gift: Gift, order: Order) =
        ledger.owe(player, gift.formId, -gift.qty, order.actor, since = gift.asOf, slots = gift.slots)

    /** On the player's own thread. `made` is one of the form, made off it. */
    fun toPlayer(player: Player, gift: Gift, made: Made, order: Order) {
        val form = ledger.form(gift.formId) ?: return
        // While a creative stash stands the slots hold the creative set, which leaving creative throws away: what is
        // given goes into the stash instead, and its rows are written here (the pass sees no slot change).
        val stashed = hasStash(player)
        val left = if (stashed) toStash(player, made, gift, order.actor) else fill(player.inventory, made, gift)
        val added = gift.qty - left
        if (added > 0 && !stashed) {
            tools.capture.intend(player, Intent(Cause.ROLLBACK, from = Void, form = form, qty = added, actor = order.actor))
        }
        if (added > 0 && made.restock.isNotEmpty()) tools.sink(made.restock.map { it.row(System.currentTimeMillis(), order.actor) })
        if (left > 0) tools.offThread { owe(player.uniqueId, Gift(gift.formId, left, gift.slots, gift.asOf), order) }
        val name = tools.name(gift.formId)
        val message = if (left > 0) {
            Phrase(
                "  gave back $added $name to ${player.name}; $left more at their next join.",
                "  возвращено $added $name игроку ${player.name}; ещё $left при следующем входе.",
            )
        } else {
            Phrase("  gave back $added $name to ${player.name}.", "  возвращено $added $name игроку ${player.name}.")
        }
        tools.tell(order, message)
    }

    // Back where it was first, while that slot is empty, the rest wherever it fits. What did not fit.
    private fun fill(inventory: Inventory, made: Made, gift: Gift): Int {
        val free = { slot: Int -> slot in 0 until inventory.size && inventory.getItem(slot)?.type?.isAir != false }
        return addTo(inventory, made, intoFirstSlots(made, gift, free, inventory::setItem))
    }

    private fun addTo(inventory: Inventory, made: Made, qty: Int): Int {
        if (qty == 0) return 0
        return inventory.addItem(CraftItemStack.asBukkitCopy(made.stack.copyWithCount(qty))).values.sumOf { it.amount }
    }

    // Into the slots it was first in, while they are free. What is left.
    private fun intoFirstSlots(made: Made, gift: Gift, free: (Int) -> Boolean, put: (Int, ItemStack) -> Unit): Int {
        var rest = gift.qty
        for (slot in gift.slots.distinct()) {
            if (rest == 0) break
            if (free(slot)) {
                val n = minOf(rest, made.stack.maxStackSize)
                put(slot, CraftItemStack.asBukkitCopy(made.stack.copyWithCount(n)))
                rest -= n
            }
        }
        return rest
    }

    /**
     * [fill] for a stash: the slots it was first in, armour and off-hand included, then the stash's storage through a
     * stand-in filled the way the player's own storage would be. A row for what each stash slot gained. What did not fit.
     */
    private fun toStash(player: Player, made: Made, gift: Gift, actor: UUID?): Int {
        val before = stashContents(player)
        val after = before.toMutableList()
        val free = { slot: Int -> slot in 0 until player.inventory.size && after.getOrNull(slot)?.type?.isAir != false }
        var rest = intoFirstSlots(made, gift, free) { slot, stack -> after[slot] = stack }
        if (rest > 0) {
            val storage = Bukkit.createInventory(null, player.inventory.storageContents.size)
            for (i in 0 until storage.size) storage.setItem(i, after.getOrNull(i))
            rest = addTo(storage, made, rest)
            for (i in 0 until storage.size) after[i] = storage.getItem(i)
        }
        val now = System.currentTimeMillis()
        val rows = after.indices.mapNotNull { i ->
            val encoded = codec.encodeOrNull(after[i]) ?: return@mapNotNull null
            val gained = encoded.count - (codec.encodeOrNull(before.getOrNull(i))?.count ?: 0)
            if (gained <= 0) return@mapNotNull null
            Transfer(Cause.ROLLBACK, Void, CreativeStash(player.uniqueId, i), encoded.form, encoded.damage, gained, now, actor = actor)
        }
        if (rows.isNotEmpty()) {
            rewriteStash(player, after)
            tools.sink(rows)
        }
        return rest
    }
}
