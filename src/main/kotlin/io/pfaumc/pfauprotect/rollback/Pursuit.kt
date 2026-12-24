package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.capture.item.Intent
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.namedContents
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.hasStash
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.rewriteStash
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.stashContents
import io.pfaumc.pfauprotect.storage.EncodedItem
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.tr
import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.component.ItemContainerContents
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.UUID
import kotlin.jvm.optionals.getOrNull
import net.minecraft.world.item.ItemStack as NmsItemStack

/**
 * Takes what is owed from wherever it is: a player's hands first, then the containers they put it into, the
 * shulker boxes they left lying, and last what they made of it.
 *
 * [taken] hears of every amount actually taken, or owed by a player who will hand it over on joining; [gone], of
 * what was there at the read and could not be taken: a pile gone since, or what a player no longer holds and put
 * nowhere it could be followed.
 */
internal class Pursuit(
    private val tools: Tools,
    private val giving: Giving,
    private val order: Order,
    private val gone: (Long, Int) -> Unit = { _, _ -> },
    private val taken: (Long, Int) -> Unit = { _, _ -> },
) {
    private val plugin = tools.plugin
    private val ledger = tools.ledger

    fun take(owed: List<Owed>) {
        for ((taker, all) in owed.groupBy { it.taker }) {
            when (taker) {
                is Carrier -> fromCarrier(taker.player, all)
                is Lying -> fromLying(taker.entity, all)
                is Stored -> for (item in all) {
                    fromStashes(Owed(taker, item.formId, item.qty, Trail(stashes = listOf(taker.at))), item.qty)
                }
                is Vanished -> Unit
            }
        }
    }

    private fun fromCarrier(carrier: UUID, all: List<Owed>) {
        val oweAll = {
            for (item in all) {
                ledger.owe(carrier, item.formId, item.qty, order.actor, item.since)
                taken(item.formId, item.qty)
            }
        }
        val player = Bukkit.getPlayer(carrier) ?: return oweAll()
        tools.onPlayer(player, { tools.offThread(oweAll) }) { fromPlayer(player, all) }
    }

    /** What they hold no more is looked for in what they put it into. On the player's own thread. */
    fun fromPlayer(player: Player, owed: List<Owed>) {
        val direct = ArrayList<Transfer>()
        val now = System.currentTimeMillis()
        for (item in owed) {
            val form = ledger.form(item.formId)
            if (form == null) {
                gone(item.formId, item.qty)
                continue
            }
            val haul = Haul(tools.codec, form, item.qty, order.actor, now)
            haul.outOf(player)
            direct += haul.rows
            if (haul.seen > 0) {
                tools.capture.intend(player, Intent(Cause.ROLLBACK, to = Void, form = form, qty = haul.seen, actor = order.actor))
            }
            if (haul.got > 0) taken(item.formId, haul.got)
            tools.tell(order, tookBack(player.name, item, tools.name(item.formId), haul.got))
            // Nowhere else to look: gone, which a restitution gives out of nothing.
            if (haul.left > 0) if (item.trail.leads) fromStashes(item, haul.left) else gone(item.formId, haul.left)
        }
        if (direct.isNotEmpty()) tools.sink(direct)
    }

    // Out of the containers a carrier put it into since, newest first, each on its own region's thread.
    private fun fromStashes(item: Owed, need: Int) {
        val form = ledger.form(item.formId) ?: return gone(item.formId, need)
        val stashes = item.trail.stashes.toMutableList()
        fun next(left: Int) {
            if (left <= 0) return
            val stash = stashes.removeFirstOrNull() ?: return fromBoxes(item, left)
            val world = Bukkit.getWorld(stash.world) ?: return next(left)
            val at = Location(world, stash.x.toDouble(), stash.y.toDouble(), stash.z.toDouble())
            Bukkit.getRegionScheduler().execute(plugin, at) {
                val level = (world as CraftWorld).handle
                val haul = Haul(tools.codec, form, left, order.actor)
                slotsOf(level.getBlockEntity(BlockPos(stash.x, stash.y, stash.z)))?.let { haul.outOf(it, stash) }
                settle(item.formId, haul, at) { got, place ->
                    tr(
                        "  took back $got from the container at $place it was put into.",
                        "  изъято $got из контейнера $place, куда их положили.",
                    )
                }
                next(haul.left)
            }
        }
        next(need)
    }

    // Out of the shulker boxes a carrier packed it into and left lying, each on the thread of the region it lies
    // in; then what they made of it.
    private fun fromBoxes(item: Owed, need: Int) {
        val form = ledger.form(item.formId) ?: return gone(item.formId, need)
        val boxes = item.trail.boxes.toMutableList()
        fun next(left: Int) {
            if (left <= 0) return
            val box = boxes.removeFirstOrNull() ?: return fromConversions(item, left)
            onPile(box, { next(left) }) { pile ->
                val haul = Haul(tools.codec, form, left, order.actor)
                haul.outOfBox(pile.itemStack) { pile.itemStack = it }
                settle(item.formId, haul, pile.location) { got, place ->
                    tr(
                        "  took back $got out of a shulker box lying at $place.",
                        "  изъято $got из шалкерового ящика, лежащего на $place.",
                    )
                }
                next(haul.left)
            }
        }
        next(need)
    }

    private fun settle(formId: Long, haul: Haul, at: Location, message: (got: String, place: String) -> String) {
        if (haul.got == 0) return
        tools.sink(haul.rows)
        taken(formId, haul.got)
        val place = placeText(at.world.uid, at.blockX, at.blockY, at.blockZ, Places.hidden(order.sender))
        order.sender?.sayNamed(message("${haul.got} ${tools.name(formId)}", place))
    }

    // What a carrier made of the item, taken in its place: as many results as cover what is still owed,
    // and what one result stood for beyond that given back to them as the item itself.
    private fun fromConversions(item: Owed, need: Int) {
        val player = (item.taker as? Carrier)?.player?.let(Bukkit::getPlayer)
        val conversion = item.trail.conversions.firstOrNull()
        if (player == null || conversion == null) {
            val name = tools.name(item.formId)
            order.sender?.sayNamed(tr("  $need $name are beyond reach.", "  $need $name недосягаемы."))
            gone(item.formId, need)
            return
        }
        val results = Math.ceilDiv(need, conversion.inputsEach)
        // A carrier who leaves first keeps what they made: a debt names only the item, and their next join would take
        // whatever of it they hold then instead of the result. Gone, which a restitution gives out of nothing.
        tools.onPlayer(player, { gone(item.formId, need) }) {
            // On this thread the read is done when it returns, so what was found is known right after.
            var got = 0
            Pursuit(tools, giving, order, taken = { _, n -> got = n })
                .fromPlayer(player, listOf(Owed(item.taker, conversion.made, results)))
            val covered = got * conversion.inputsEach
            if (covered > need) giving.give(player.uniqueId, Gift(item.formId, covered - need), order)
            if (covered > 0) taken(item.formId, minOf(covered, need))
            val rest = need - covered
            if (rest > 0) {
                val others = Trail(conversions = item.trail.conversions.drop(1))
                fromConversions(Owed(item.taker, item.formId, rest, others, item.since), rest)
            }
        }
    }

    private fun fromLying(entity: UUID, all: List<Owed>) {
        val missing = { all.forEach { gone(it.formId, it.qty) } }
        val absent = {
            goneSince(all.sumOf { it.qty }, all.first().formId)
            missing()
        }
        onPile(entity, missing, absent) { pile -> all.forEach { fromPile(pile, it) } }
    }

    // On the thread of the region the pile lies in.
    private fun fromPile(pile: Item, owed: Owed) {
        if (!pile.isValid) {
            goneSince(owed.qty, owed.formId)
            gone(owed.formId, owed.qty)
            return
        }
        val stack = pile.itemStack
        val encoded = tools.codec.encodeOrNull(stack) ?: return gone(owed.formId, owed.qty)
        val n = minOf(owed.qty, stack.amount)
        if (n < owed.qty) gone(owed.formId, owed.qty - n)
        val now = System.currentTimeMillis()
        fun row(from: Holder, item: EncodedItem, qty: Int) =
            Transfer(Cause.ROLLBACK, from, Void, item.form, item.damage, qty, now, actor = order.actor)
        val rows = arrayListOf(row(ItemEntityRef(pile.uniqueId), encoded, n))
        if (n == stack.amount) {
            // The removal is written here, contents and all, and the capture of item ends stands aside.
            for ((inside, child) in namedContents(CraftItemStack.asNMSCopy(stack), tools.codec)) rows += row(inside, child, child.count)
            tools.items.forgetEnd(pile.uniqueId)
            pile.remove()
        } else {
            pile.itemStack = stack.clone().apply { amount -= n }
        }
        tools.sink(rows)
        taken(owed.formId, n)
        val name = tools.name(owed.formId)
        order.sender?.sayNamed(tr("  took back $n $name lying in the world.", "  изъято $n $name, лежавших в мире."))
    }

    private fun goneSince(qty: Int, formId: Long) {
        val name = tools.name(formId)
        order.sender?.sayNamed(
            tr("  $qty $name were lying in the world and are gone since.", "  $qty $name лежали в мире и с тех пор пропали."),
        )
    }

    // `missing` when the pile goes before its own thread gets to it, `absent` when it was not there to begin with.
    // Looking an entity up by its uuid is a tick thread's business, and the pile may lie in any
    // region; the global one may ask, and the pile's own scheduler does the rest.
    private fun onPile(entity: UUID, missing: () -> Unit, absent: () -> Unit = missing, action: (Item) -> Unit) {
        Bukkit.getGlobalRegionScheduler().execute(plugin) {
            val pile = Bukkit.getEntity(entity) as? Item ?: return@execute absent()
            pile.scheduler.run(plugin, { action(pile) }, missing) ?: missing()
        }
    }
}

// What a take from one player reports: all of it, or how much they held and where the rest is looked for.
private fun tookBack(player: String, item: Owed, form: String, got: Int): Phrase = when {
    got == item.qty -> Phrase("  took back $got $form from $player.", "  изъято $got $form у $player.")
    item.trail.leads -> Phrase(
        "  $player held only $got of ${item.qty} $form; the rest is looked for where they put it and what they made of it.",
        "  у $player было только $got из ${item.qty} $form; " +
            "остальное ищется там, куда он это положил, и в том, что он из этого сделал.",
    )
    else -> Phrase(
        "  $player held only $got of ${item.qty} $form; the rest is beyond reach.",
        "  у $player было только $got из ${item.qty} $form; остальное недосягаемо.",
    )
}

// A run of a player's slots. `filedUnder` names each to the ledger when nothing else writes down what is taken
// out of it; null when the player's own pass sees the change.
private class Pocket(
    val size: Int,
    val get: (Int) -> ItemStack?,
    val put: (Int, ItemStack?) -> Unit,
    val filedUnder: ((Int) -> Holder)? = null,
)

private fun pocketOf(inventory: Inventory, filedUnder: ((Int) -> Holder)? = null) =
    Pocket(inventory.size, inventory::getItem, inventory::setItem, filedUnder)

/**
 * Up to `want` of one form taken out of slot after slot. `rows` are what the taking has to write itself, `seen`
 * how many the player's pass will find missing and has to be given a reason for.
 */
internal class Haul(
    private val codec: ItemFormCodec,
    private val form: ByteArray,
    private val want: Int,
    private val actor: UUID?,
    private val now: Long = System.currentTimeMillis(),
) {
    val rows = ArrayList<Transfer>()
    var got = 0
        private set
    var seen = 0
        private set
    val left: Int get() = want - got

    private fun matching(stack: ItemStack?) = codec.encodeOrNull(stack)?.takeIf { it.form.contentEquals(form) }

    private fun took(n: Int, from: Holder?, damage: Int?) {
        got += n
        if (from == null) seen += n else rows += Transfer(Cause.ROLLBACK, from, Void, form, damage, n, now, actor = actor)
    }

    /** Out of the player's hands and ender chest, then out of the shulker boxes among them. On the player's own thread. */
    fun outOf(player: Player) {
        // While a creative stash stands the survival items are in it and the slots hold worthless copies of
        // the creative set: the stash is drained, and its rows are written directly (the pass sees no slots).
        val stash = if (hasStash(player)) stashContents(player).toMutableList() else null
        val carried = if (stash == null) {
            pocketOf(player.inventory)
        } else {
            Pocket(stash.size, stash::get, { slot, stack -> stash[slot] = stack }) { CreativeStash(player.uniqueId, it) }
        }
        val cursor = Pocket(1, { player.itemOnCursor }, { _, stack -> player.setItemOnCursor(stack) })
        // The pass reads an ender chest only while it is open; shut, nothing would write this.
        val enderOpen = player.openInventory.topInventory.type == InventoryType.ENDER_CHEST
        val ender = pocketOf(player.enderChest, if (enderOpen) null else { slot -> PlayerEnder(player.uniqueId, slot) })
        outOf(carried)
        if (stash == null) outOf(cursor)
        outOf(ender)
        for (pocket in listOf(carried, ender)) {
            for (slot in 0 until pocket.size) outOfBox(pocket.get(slot)) { pocket.put(slot, it) }
        }
        if (stash != null) rewriteStash(player, stash)
    }

    private fun outOf(pocket: Pocket) {
        for (slot in 0 until pocket.size) {
            if (left == 0) break
            val stack = pocket.get(slot)
            val encoded = matching(stack)
            if (stack != null && encoded != null) {
                val n = minOf(left, stack.amount)
                pocket.put(slot, if (n == stack.amount) null else stack.clone().apply { amount -= n })
                took(n, pocket.filedUnder?.invoke(slot), encoded.damage)
            }
        }
    }

    /** Out of the slots of a block, on the thread of its region: written here, as a rollback writes a container it refills. */
    fun outOf(slots: Slots, at: Container) {
        for (slot in 0 until slots.size) {
            if (left == 0) break
            val here = slots.get(slot)
            val encoded = if (here.isEmpty) null else codec.encode(here).takeIf { it.form.contentEquals(form) }
            if (encoded != null) {
                val n = minOf(left, here.count)
                slots.set(slot, if (n == here.count) NmsItemStack.EMPTY else here.copyWithCount(here.count - n))
                took(n, at.copy(slot = slot), encoded.damage)
            }
        }
        if (got > 0) slots.changed()
    }

    /**
     * Out of a shulker box as an item, which is handed to `put` without what was taken. Its contents are filed
     * under the box's own name, not the slot, and its form leaves them out, so the pass sees no change there.
     */
    fun outOfBox(stack: ItemStack?, put: (ItemStack) -> Unit) {
        if (left == 0 || stack == null) return
        val box = CraftItemStack.asNMSCopy(stack)
        val owner = NestedItems.ownerOf(box)
        val contents = box.get(DataComponents.CONTAINER)
        if (owner == null || contents == null) return
        val items = NonNullList.withSize(contents.items.size, NmsItemStack.EMPTY)
        for ((index, slot) in contents.items.withIndex()) slot.getOrNull()?.let { items[index] = it.create() }
        val before = got
        for ((index, child) in items.withIndex()) {
            if (left == 0) break
            val encoded = if (child.isEmpty) null else matching(CraftItemStack.asBukkitCopy(child))
            if (encoded != null) {
                val n = minOf(left, child.count)
                child.shrink(n)
                took(n, Nested(owner, index), encoded.damage)
            }
        }
        if (got == before) return
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(items))
        put(CraftItemStack.asBukkitCopy(box))
    }
}
