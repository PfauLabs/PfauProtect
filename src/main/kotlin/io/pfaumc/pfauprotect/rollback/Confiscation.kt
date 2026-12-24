package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import io.pfaumc.pfauprotect.capture.item.Intent
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.capture.item.withContents
import io.pfaumc.pfauprotect.command.itemKey
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.hasStash
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.rewriteStash
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.stashContents
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.tr
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Level

// A joining player's slots are taken as the starting point of their first pass on the join itself, and
// what is taken back has to come after that or the pass reads it as nothing having happened.
private const val JOIN_DELAY_TICKS = 2L

/**
 * Takes back what a rollback put back from whoever carried it off. A player's slots are
 * written only by their pass, so what is taken from them leaves a reason for it, the way a `/clear`
 * does; an ender chest nobody has open is not something the pass reads, and is written directly. A
 * player who is offline owes it until they join. A pile still lying is taken where it lies.
 */
class Confiscations(
    private val plugin: Plugin,
    journal: Journal,
    codec: ItemFormCodec,
    captures: Captures,
    private val sink: (List<Transfer>) -> Unit,
) : Listener {
    private val ledger = journal.ledger
    private val capture = captures.slots
    private val tools = Tools(plugin, ledger, codec, captures, sink)
    private val giving = Giving(tools)
    internal val reach = Reach(plugin, journal.blocks)

    // Players one by one; piles together, since there can be dozens of them and none has a name.
    fun describe(owed: List<Owed>, hide: Boolean = false): String {
        val players = owed.filter { it.taker is Carrier }.groupBy { it.taker as Carrier }.map { (taker, all) ->
            val offline = tr(" (offline, at their next join)", " (не в сети, при следующем входе)")
            val who = nameOrId(taker.player) + if (Bukkit.getPlayer(taker.player) == null) offline else ""
            "$who: ${amounts(all)}"
        }
        val (chests, carried) = owed.filter { it.taker is Stored }.groupBy { (it.taker as Stored).at }.toList()
            .partition { (at, _) -> at is Container }
        val stored = chests.map { (at, all) ->
            val place = (at as Container).let { placeText(it.world, it.x, it.y, it.z, hide) }
            tr("container at $place: ${amounts(all)}", "контейнер в $place: ${amounts(all)}")
        }
        val held = if (carried.isEmpty()) {
            emptyList()
        } else {
            val all = amounts(carried.flatMap { it.second })
            listOf(tr("${carried.size} entities carrying it: $all", "сущности, у которых это лежит (${carried.size}): $all"))
        }
        val piles = owed.filter { it.taker is Lying }
        val gone = owed.filter { it.taker is Vanished }
        val lying = if (piles.isEmpty()) {
            emptyList()
        } else {
            val n = piles.map { it.taker }.distinct().size
            listOf(tr("$n items lying in the world: ${amounts(piles)}", "предметов в мире ($n): ${amounts(piles)}"))
        }
        val vanished = if (gone.isEmpty()) {
            emptyList()
        } else {
            listOf(tr("gone for good: ${amounts(gone)}", "пропало насовсем: ${amounts(gone)}"))
        }
        return (players + stored + held + lying + vanished).joinToString("; ")
    }

    /** Takes away what came into a player's hands, its postings marked as given back. */
    fun takeAway(owed: List<Owed>, marks: List<PostingRef>, actor: UUID?, sender: CommandSender) {
        take(owed, actor, sender)
        mark(owed, marks, actor)
    }

    // Nothing moves, so no posting is written: only the mark.
    private fun mark(owed: List<Owed>, marks: List<PostingRef>, actor: UUID?) {
        val form = owed.firstNotNullOfOrNull { ledger.form(it.formId) } ?: return
        if (marks.isEmpty()) return
        sink(listOf(Transfer(Cause.ROLLBACK, Void, Void, form, null, 1, System.currentTimeMillis(), actor = actor, reverts = marks)))
    }

    private fun amounts(owed: List<Owed>) =
        owed.groupBy { it.formId }.entries.joinToString(", ") { (form, all) -> "${all.sumOf { it.qty }} ${name(form)}" }

    /**
     * Gives a player back what left them: taken from whoever has it, as it is taken, and what is gone for good
     * out of nothing.
     */
    internal fun restore(move: HandMove, actor: UUID?, sender: CommandSender) {
        val order = Order(actor, sender)
        // What went between the read and the take (a pile no longer there, what its taker used up and put
        // nowhere to be found) is gone for good like a burned pile, and given out of nothing the same way,
        // so every posting marked below was given back one way or the other.
        val back = { formId: Long, n: Int ->
            giving.give(move.player, Gift(formId, n, move.origin.slots[formId].orEmpty(), move.origin.at), order)
        }
        val (vanished, held) = move.owed.partition { it.taker is Vanished }
        Pursuit(tools, giving, order, gone = back, taken = back).take(held)
        for (item in vanished) back(item.formId, item.qty)
        mark(move.owed, move.marks, actor)
    }

    /** Takes one form from a player and gives as much of another back: a bucket with a mob for the one it was. */
    fun exchange(player: UUID, take: Long, give: Long, actor: UUID?, sender: CommandSender) {
        val order = Order(actor, sender)
        Pursuit(tools, giving, order, taken = { _, n -> giving.give(player, Gift(give, n), order) })
            .take(listOf(Owed(Carrier(player), take, 1)))
    }

    fun take(owed: List<Owed>, actor: UUID?, sender: CommandSender) = Pursuit(tools, giving, Order(actor, sender)).take(owed)

    /** What was owed by a player while they were offline, taken on their join. */
    // Whatever the take fails with is logged by name, and the debt stays for the next join.
    @Suppress("TooGenericExceptionCaught")
    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        if (!plugin.isEnabled) return
        Bukkit.getAsyncScheduler().runNow(plugin) {
            val owedItems = ledger.owedBy(player.uniqueId)
            if (owedItems.isEmpty()) return@runNow
            // Read here, off the player's thread.
            val trails = trailsOf(ledger, player.uniqueId, owedItems)
            val hold = reach.hold(trails.values.toList())
            if (hold == null) {
                plugin.logger.warning("what ${player.name} owes a rollback stays owed: the chunks it lies in did not load")
                return@runNow
            }
            Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { hold.release() }, HOLD_LINGER_TICKS)
            // A debt this build cannot name, or whose contents could not be read, stays owed for the next join.
            val failed = unnamed(ledger, owedItems).toHashSet()
            for (item in failed) plugin.logger.warning("still between ${player.name} and a rollback: no item form ${item.formId}")
            val madeFor = owedItems.filter { debt -> debt.qty < 0 && debt !in failed }
                .associateWith { debt -> giving.madeOwed(debt) { failed += debt } }
            // After the join's reconciliation read the ledger, like the stash swap: rows filed before that read would be
            // booked against the slots as they stood before them.
            player.scheduler.runDelayed(plugin, {
                capture.afterJoinRead(player) {
                    val forgive = { done: List<OwedItem> -> tools.offThread { ledger.forgive(done) } }
                    try {
                        settleEach((owedItems - failed).sortedBy { it.qty < 0 }, forgive) { item ->
                            val order = Order(item.actor, sender = null)
                            val made = madeFor[item]
                            if (made == null) {
                                Pursuit(tools, giving, order).fromPlayer(player, listOf(trails.getValue(item)))
                            } else {
                                giving.toPlayer(player, Gift(item.formId, -item.qty, item.slots, item.since), made, order)
                            }
                        }
                    } catch (failure: Exception) {
                        plugin.logger.log(Level.SEVERE, "taking back what ${player.name} owed a rollback failed", failure)
                    }
                }
            }, null, JOIN_DELAY_TICKS)
        }
    }

    fun name(formId: Long): String = tools.name(formId)
}

/** The debts whose item this ledger has no form for: nothing can be found or made by them. */
internal fun unnamed(ledger: RocksItemLog, owed: List<OwedItem>): List<OwedItem> = owed.filter { ledger.form(it.formId) == null }

/** Settles debt after debt, and forgives those settled also where a later one fails: kept, they would be settled again. */
internal fun settleEach(owed: List<OwedItem>, forgive: (List<OwedItem>) -> Unit, settle: (OwedItem) -> Unit) {
    val settled = ArrayList<OwedItem>()
    try {
        for (item in owed) {
            settle(item)
            settled += item
        }
    } finally {
        if (settled.isNotEmpty()) forgive(settled)
    }
}

/** The captures a taking back goes past: each is told of what it writes itself. */
class Captures(internal val slots: ContainerCaptureListener, internal val items: WorldItemListener, internal val pockets: MobInventories)

/** Whose word a take or a give goes by, and who hears of it: nobody, on the join of a player who owed it. */
internal class Order(val actor: UUID?, val sender: CommandSender?)

/** What taking from players and giving to them work with. */
internal class Tools(
    val plugin: Plugin,
    val ledger: RocksItemLog,
    val codec: ItemFormCodec,
    val captures: Captures,
    val sink: (List<Transfer>) -> Unit,
) {
    val capture get() = captures.slots
    val items get() = captures.items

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

    /**
     * Runs `action` on the entity's own thread, `missing` when it goes before that, and `absent` when it was not there to
     * begin with. Looking an entity up by its uuid is a tick thread's business, and it may be in any region; the global
     * one may ask, and the entity's own scheduler does the rest.
     */
    inline fun <reified T : Entity> onEntity(
        entity: UUID,
        noinline missing: () -> Unit,
        noinline absent: () -> Unit = missing,
        crossinline action: (T) -> Unit,
    ) {
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            val found = Bukkit.getEntity(entity) as? T
            if (found == null) absent() else found.scheduler.run(plugin, { action(found) }, missing) ?: missing()
        }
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
        val form = checkNotNull(ledger.form(item.formId)) { "no item form ${item.formId}" }
        if (item.since > 0) withContents(ledger, codec, form, 1, null, item.since) else Made(codec.decode(form, 1, null))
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
