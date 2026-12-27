package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.item.ENTITY_ITEM_SLOT
import io.pfaumc.pfauprotect.capture.item.Intent
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.bookHeld
import io.pfaumc.pfauprotect.capture.item.carriesInventory
import io.pfaumc.pfauprotect.capture.item.containerHolders
import io.pfaumc.pfauprotect.capture.item.hasMountWindow
import io.pfaumc.pfauprotect.capture.item.heldBy
import io.pfaumc.pfauprotect.capture.item.pocketSlot
import io.pfaumc.pfauprotect.capture.item.returnsOnClose
import io.pfaumc.pfauprotect.capture.item.slotIndex
import io.pfaumc.pfauprotect.capture.item.unbookHeld
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.hasStash
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.wornOf
import io.pfaumc.pfauprotect.rewriteStash
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.stashContents
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.EncodedItem
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.tr
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.component.ItemContainerContents
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import net.minecraft.world.item.ItemStack as NmsItemStack

/**
 * Takes what is owed from wherever it is: a player's hands first, then the containers and the entities they put it into,
 * the shulker boxes they left lying, what they made of it, and last whoever has what they let go of.
 *
 * [taken] hears of every amount actually taken, and how worn it was, or owed by a player who will hand it over on joining;
 * [gone], of what was there at the read and could not be taken: a pile gone since, or what a player no longer holds and put
 * nowhere it could be followed. Not of what a container no longer has: somebody moved it on, and it still exists.
 * Where nobody listens for it, what a player turned out not to have is taken once the same rollback gives it to them.
 * [ended] is told once, when there is nowhere left to look and all of it is written, on whatever thread that was.
 */
internal class Pursuit(
    private val tools: Tools,
    private val giving: Giving,
    private val order: Order,
    gone: ((Long, Int) -> Unit)? = null,
    ended: () -> Unit = {},
    private val taken: (Long, Int, List<Int>) -> Unit = { _, _, _ -> },
) {
    private val ledger = tools.ledger
    private val steps = Steps(order.errands, ended)
    private val stashes = Stashes(tools, order, steps, taken)
    private val waits = gone == null
    private val gone: (Long, Int) -> Unit = gone ?: { _, _ -> }

    fun take(owed: List<Owed>) = steps.now {
        for ((taker, all) in owed.groupBy { it.taker }) {
            when (taker) {
                is Carrier -> {
                    val oweAll = { all.forEach { owe(taker.player, it) } }
                    val player = tools.plugin.server.getPlayer(taker.player)
                    if (player == null) {
                        tools.filing(steps.one(oweAll))
                    } else {
                        steps.onPlayer(tools, player, { tools.filing(steps.one(oweAll)) }) { fromPlayer(player, all) }
                    }
                }
                is Lying -> fromLying(taker.entity, all)
                is Stored -> for (item in all) {
                    val there = Trail(stashes = listOf(Stash(taker.at, item.qty, item.trail.inside)))
                    fromStashes(Owed(taker, item.formId, item.qty, there).answering(item.shares), item.qty)
                }
                is Vanished -> Unit
            }
        }
    }

    /** Leaves it to be taken on their next join. Off the region threads. */
    fun owe(carrier: UUID, item: Owed) {
        ledger.owe(carrier, Debt(item.formId, item.qty, order.actor, item.since, answer = order.answer(item)))
        taken(item.formId, item.qty, emptyList())
    }

    /** What they hold no more is looked for in what they put it into. On the player's own thread. */
    fun fromPlayer(player: Player, owed: List<Owed>) = steps.now {
        val direct = ArrayList<Transfer>()
        val now = System.currentTimeMillis()
        for (item in owed) {
            val form = ledger.form(item.formId)
            if (form == null) {
                gone(item.formId, item.qty)
                continue
            }
            val haul = Haul(tools.codec, form, item.qty, order.actor, now, item.trail.inside)
            haul.outOf(player)
            direct += haul.rows + haul.shifts
            if (haul.seen > 0) {
                tools.capture.intend(player, Intent(Cause.ROLLBACK, to = Void, form = form, qty = haul.seen, actor = order.actor))
            }
            if (haul.got > 0) {
                taken(item.formId, haul.got, haul.worn)
                val party = Party(PlayerInv(player.uniqueId, 0), item.since, now - 1, worn = haul.worn)
                tools.note(form, order.settle(item, haul.got, party))
            }
            tools.tell(order, tookBack(player.name, item, tools.name(item.formId), haul.got))
            // Nowhere else to look: gone, which a restitution gives out of nothing.
            when {
                haul.left == 0 -> Unit
                item.trail.leads -> fromStashes(item, haul.left)
                else -> lacks(player.uniqueId, item.of(haul.left))
            }
        }
        if (direct.isNotEmpty()) tools.sink(direct)
    }

    // A player has no more of it, but may still have to get some, with this rollback or for want of room with one before it:
    // that is taken once they have it.
    private fun lacks(player: UUID, item: Owed) {
        val later = if (waits) order.missing.short(player, Missed(this, item)) else 0
        tools.filing(
            steps.one {
                if (later > 0) owe(player, item.of(later))
                // One at a time: what the one before put down to be taken from there is not there for the next.
                val n = synchronized(order) {
                    val (own, others) = ledger.owedBy(player, unclaimed = true).filter { it.formId == item.formId }
                        .partition { it.debt.answer?.run == order.run }
                    val due = -others.sumOf { it.qty } - maxOf(0, own.sumOf { it.qty })
                    minOf(maxOf(due, 0), item.qty).also { n ->
                        if (waits) {
                            for (missed in order.missing.claim(player, item.formId, n)) missed.pursuit.owe(player, missed.item)
                        } else if (n > 0) {
                            owe(player, item.of(n))
                        }
                    }
                }
                if (!waits && n < item.qty) {
                    gone(item.formId, item.qty - n)
                    // Else it was said as they were found not to have it.
                    if (item.trail.leads && gone !== UNTOLD) tools.tell(order, beyond(tools.name(item.formId), item.qty - n))
                }
            },
        )
    }

    // Out of the places a carrier put it into since, newest first, each on its own thread.
    private fun fromStashes(item: Owed, need: Int) {
        val form = ledger.form(item.formId) ?: return gone(item.formId, need)
        val places = item.trail.stashes.toMutableList()
        fun next(left: Int) {
            if (left <= 0) return
            val stash = places.removeFirstOrNull() ?: return fromBoxes(item, left)
            val haul = Haul(tools.codec, form, stash.claim(left), order.actor, inside = stash.inside)
            val then = {
                stash.unused(haul.left)
                next(left - haul.got)
            }
            when (val at = stash.at) {
                is Container -> stashes.fromContainer(at, item, haul, then)
                is EntitySlot -> stashes.fromEntity(at, item, haul, then)
                else -> next(left)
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
            val haul = Haul(tools.codec, form, box.room.claim(left), order.actor)
            stashes.fromBox(box.pile.entity, item, haul) {
                box.room.unused(haul.left)
                next(left - haul.got)
            }
        }
        next(need)
    }

    // What a carrier made of the item, taken in its place wherever it is: as many results as cover what is still owed,
    // and what one result stood for beyond that given back to them as the item itself.
    private fun fromConversions(item: Owed, need: Int) {
        val player = (item.taker as? Carrier)?.player?.let(tools.plugin.server::getPlayer)
        val conversion = item.trail.conversions.firstOrNull()
        if (player == null || conversion == null) return fromPassed(item, need)
        // A carrier who leaves first keeps what they made: a debt names only the item, and their next join would take
        // whatever of it they hold then instead of the result. Gone, which a restitution gives out of nothing.
        steps.onPlayer(tools, player, { gone(item.formId, need) }) {
            // How worn each of the made ones taken was, wherever that was.
            val got = Collections.synchronizedList(ArrayList<Int>())
            val taking = { _: Long, n: Int, worn: List<Int> -> got += worn.ifEmpty { List(n) { 0 } } }
            val made = Owed(item.taker, conversion.made, conversion.outOf(need), conversion.trail, item.since)
            // Undone, a box comes back with what it held by now.
            val party = Party(PlayerInv(player.uniqueId, 0), item.since, System.currentTimeMillis() - 1)
            val covered = steps.one { covered(item, need, conversion, got.size, party.wearing(wornOf(got))) }
            Pursuit(tools, giving, order, gone = UNTOLD, taken = taking, ended = covered).fromPlayer(player, listOf(made))
        }
    }

    // [got] is how many of the made ones were taken, and [party] who gave them up, and how they were.
    private fun covered(item: Owed, need: Int, conversion: Conversion, got: Int, party: Party) {
        val carrier = (item.taker as Carrier).player
        val covered = conversion.standsFor(got)
        if (covered > need) giving.give(carrier, Gift(item.formId, covered - need), order)
        if (covered > 0) {
            val n = minOf(covered, need)
            taken(item.formId, n, party.worn.take(n))
            // Theirs, wherever it was: undone, it comes back into their hands.
            val swap = Swap(conversion.made, got, item.formId, covered - n, item.since)
            tools.note(ledger.form(item.formId), order.settle(item, n, party, swap))
        }
        val rest = need - covered
        if (rest > 0) {
            val others = Trail(conversions = item.trail.conversions.drop(1), passed = item.trail.passed)
            fromConversions(Owed(item.taker, item.formId, rest, others, item.since, item.shares), rest)
        }
    }

    // From whoever has what the carrier let go of, in the order they did.
    // ponytail: shared out by the ledger; what one of them turns out not to have is not asked of the next.
    private fun fromPassed(item: Owed, need: Int) {
        var left = need
        val next = item.trail.passed.mapNotNull { one ->
            val claimed = one.claim(minOf(one.qty, left))
            val n = claimed.sumOf { it.second }
            left -= n
            if (n > 0) Owed(one.taker, one.formId, n, one.trail, one.since, Shares(item.shares.take(n)).along(claimed)) else null
        }
        val carrier = (item.taker as? Carrier)?.player
        if (left > 0 && carrier != null && !waits) {
            lacks(carrier, item.of(left))
        } else if (left > 0) {
            if (item.taker !is Stored) gone(item.formId, left)
            // Their hands were looked into before all the rest was, and may have got some of it back meanwhile. What is not in
            // them then is said by that look.
            val player = carrier?.let(tools.plugin.server::getPlayer)
            val again = Owed(item.taker, item.formId, left, Trail(inside = item.trail.inside), item.since, item.shares)
            val lost = { tools.tell(order, beyond(tools.name(item.formId), left)) }
            if (player == null) lost() else steps.onPlayer(tools, player, { lost() }) { fromPlayer(player, listOf(again)) }
        }
        take(next)
    }

    private fun fromLying(entity: UUID, all: List<Owed>) {
        // Two piles side by side become one at any moment, also between the read that found them and this.
        val absent = {
            val into = tools.items.mergedInto.getIfPresent(entity)
            if (into != null) {
                fromLying(into, all)
            } else {
                if (!order.unreached) goneSince(tools, order, all.sumOf { it.qty }, all.first().formId)
                all.forEach { gone(it.formId, it.qty) }
            }
        }
        steps.onEntity<Item>(tools, entity, absent) { pile -> all.forEach { fromPile(pile, it) } }
    }

    // On the thread of the region the pile lies in.
    private fun fromPile(pile: Item, owed: Owed) {
        val stack = pile.itemStack
        // Another plugin may have made something else of the pile, which is nobody's loot.
        val encoded = tools.codec.encodeOrNull(stack)?.takeIf { pile.isValid && it.form.contentEquals(ledger.form(owed.formId)) }
        if (encoded == null) {
            goneSince(tools, order, owed.qty, owed.formId)
            gone(owed.formId, owed.qty)
            return
        }
        val n = minOf(owed.qty, stack.amount)
        if (n < owed.qty) gone(owed.formId, owed.qty - n)
        val now = System.currentTimeMillis()
        fun row(from: Holder, item: EncodedItem, qty: Int) =
            Transfer(Cause.ROLLBACK, from, Void, item.form, item.damage, qty, now, actor = order.actor)
        val at = pile.location
        val lay = WorldBlock(pile.world.uid, at.blockX, at.blockY, at.blockZ)
        val party = Party(ItemEntityRef(pile.uniqueId), at = now - 1, source = lay)
        val rows = ArrayList(order.answered(owed, listOf(row(ItemEntityRef(pile.uniqueId), encoded, n)), party))
        if (n == stack.amount) {
            // The removal is written here, and the capture of item ends stands aside. What a box holds stays on record under its
            // name, as where it is taken out of a chest or a hand: it is given back with those very rows.
            tools.items.forgetEnd(pile.uniqueId)
            pile.remove()
        } else {
            pile.itemStack = stack.clone().apply { amount -= n }
        }
        tools.sink(rows)
        taken(owed.formId, n, wornOf(listOf(encoded.damage)))
        val name = tools.name(owed.formId)
        order.sender?.sayNamed(tr("  took back $n $name lying in the world.", "  изъято $n $name, лежавших в мире."))
    }
}

// What was made of a loss and is nowhere is no news: the rest of that loss is looked for further.
private val UNTOLD = { _: Long, _: Int -> }

private fun goneSince(tools: Tools, order: Order, qty: Int, formId: Long) {
    val name = tools.name(formId)
    tools.tell(
        order,
        Phrase("  $qty $name were lying in the world and are gone since.", "  $qty $name лежали в мире и с тех пор пропали."),
    )
}

/** The steps of a [Pursuit], each on a thread of its own and many at once: the last of them to end says so. */
private class Steps(private val errands: Errands, private val ended: () -> Unit) {
    private val open = AtomicInteger()
    private val told = AtomicBoolean()

    fun begin() {
        errands.begin()
        open.incrementAndGet()
    }

    /** One begun, done now; whatever it begins itself is waited for too. */
    fun end(work: () -> Unit) {
        try {
            work()
        } finally {
            try {
                if (open.decrementAndGet() == 0 && told.compareAndSet(false, true)) ended()
            } finally {
                errands.end()
            }
        }
    }

    fun now(work: () -> Unit) {
        begin()
        end(work)
    }

    /** One that is begun, for somebody to do once. */
    fun one(work: () -> Unit): () -> Unit {
        begin()
        return { end(work) }
    }

    /** [Tools.onPlayer], as one of them. */
    fun onPlayer(tools: Tools, player: Player, left: () -> Unit, action: () -> Unit) {
        begin()
        tools.onPlayer(player, { end(left) }) { end(action) }
    }

    /** [Tools.onEntity], as one of them. */
    inline fun <reified T : Entity> onEntity(tools: Tools, uuid: UUID, noinline missing: () -> Unit, crossinline action: (T) -> Unit) {
        begin()
        tools.onEntity<T>(uuid, { end(missing) }) { end { action(it) } }
    }
}

/** Some of a form a player did not have when it was to be taken, and what was to take it. */
internal class Missed(val pursuit: Pursuit, val item: Owed)

/**
 * What one rollback did not find with players. It gives back and takes on several threads at once, in no order: what it
 * gives a player whom it has still to take the same from is taken right then, or they would keep it. What they are to get
 * only on their next join, for want of room, is taken on that join.
 */
internal class Missing {
    private val left = HashMap<Pair<UUID, Long>, ArrayDeque<Missed>>()
    private val later = HashMap<Pair<UUID, Long>, Int>()

    /** Keeps what a player turned out not to have. How much of it they are to get on their next join, to owe it till then. */
    @Synchronized
    fun short(player: UUID, missed: Missed): Int {
        val key = player to missed.item.formId
        val n = minOf(missed.item.qty, later[key] ?: 0)
        if (n > 0) later.merge(key, -n, Int::plus)
        if (n < missed.item.qty) left.getOrPut(key, ::ArrayDeque) += Missed(missed.pursuit, missed.item.of(missed.item.qty - n))
        return n
    }

    /** What is to be owed by a player who gets [n] only on their next join. */
    @Synchronized
    fun postpone(player: UUID, formId: Long, n: Int): List<Missed> {
        val owed = claim(player, formId, n)
        later.merge(player to formId, n - owed.sumOf { it.item.qty }, Int::plus)
        return owed
    }

    /** What is to be taken of [n] just given to a player. */
    @Synchronized
    fun claim(player: UUID, formId: Long, n: Int): List<Missed> = buildList {
        val waiting = left[player to formId] ?: return@buildList
        var rest = n
        while (rest > 0) {
            val next = waiting.removeFirstOrNull() ?: break
            val part = minOf(rest, next.item.qty)
            rest -= part
            add(Missed(next.pursuit, next.item.of(part)))
            if (part < next.item.qty) waiting.addFirst(Missed(next.pursuit, next.item.of(next.item.qty - part)))
        }
    }
}

/** What one step of a [Pursuit] takes out of a place an item was put into, written and told of on that place's own thread. */
private class Stashes(
    private val tools: Tools,
    private val order: Order,
    private val steps: Steps,
    private val taken: (Long, Int, List<Int>) -> Unit,
) {
    fun fromContainer(stash: Container, item: Owed, haul: Haul, then: () -> Unit) {
        val world = Bukkit.getWorld(stash.world) ?: return then()
        val at = Location(world, stash.x.toDouble(), stash.y.toDouble(), stash.z.toDouble())
        val look = steps.one {
            val level = (world as CraftWorld).handle
            // One put back with its loot still to be rolled has nothing of theirs in it, and looking would roll it.
            slotsOf(level.getBlockEntity(BlockPos(stash.x, stash.y, stash.z))?.takeUnless(::lootWaits))?.let { haul.outOf(it, stash) }
            settle(item, haul, at, wholeOf(stash)) { got, place ->
                tr(
                    "  took back $got from the container at $place it was put into.",
                    "  изъято $got из контейнера $place, куда их положили.",
                )
            }
            then()
        }
        Bukkit.getRegionScheduler().execute(tools.plugin, at, look)
    }

    fun fromEntity(at: EntitySlot, item: Owed, haul: Haul, then: () -> Unit) = steps.onEntity<Entity>(tools, at.uuid, then) { mob ->
        // A player's crafting grid is a slot of theirs, and empties into their hands by itself.
        if (mob !is Player) haul.outOf(mob, tools.captures.pockets)
        settle(item, haul, mob.location, wholeOf(at)) { got, place ->
            val kind = mob.type.key.key
            tr("  took back $got from the $kind at $place that had it.", "  изъято $got у $kind на $place.")
        }
        then()
    }

    fun fromBox(box: UUID, item: Owed, haul: Haul, then: () -> Unit) = steps.onEntity<Item>(tools, box, then) { pile ->
        haul.outOfBox(pile.itemStack) { pile.itemStack = it }
        settle(item, haul, pile.location) { got, place ->
            tr(
                "  took back $got out of a box or a bundle lying at $place.",
                "  изъято $got из ящика или мешка, лежащего на $place.",
            )
        }
        then()
    }

    private fun settle(item: Owed, haul: Haul, at: Location, source: Holder? = null, message: (got: String, place: String) -> String) {
        if (haul.got == 0) return
        val who = (item.taker as? Carrier)?.let { PlayerInv(it.player, 0) } ?: source ?: Void
        tools.sink(order.answered(item, haul.rows, Party(who, item.since, haul.now - 1, source)) + haul.shifts)
        taken(item.formId, haul.got, haul.worn)
        val place = placeText(at.world.uid, at.blockX, at.blockY, at.blockZ, Places.hidden(order.sender))
        order.sender?.sayNamed(message("${haul.got} ${tools.name(item.formId)}", place))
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

private fun beyond(form: String, n: Int) = Phrase("  $n $form are beyond reach.", "  $n $form недосягаемы.")

// A run of a player's slots. `filedUnder` names each to the ledger when nothing else writes down what is taken
// out of it; null when the player's own pass sees the change.
private class Pocket(
    val size: Int,
    val get: (Int) -> ItemStack?,
    val put: (Int, ItemStack?) -> Unit,
    val filedUnder: ((Int) -> Holder)? = null,
    // What a mob wears or holds, or a frame: a note on it says what somebody put there.
    val worn: Boolean = false,
)

private fun pocketOf(inventory: Inventory, filedUnder: ((Int) -> Holder)? = null) =
    Pocket(inventory.size, inventory::getItem, inventory::setItem, filedUnder)

// Every slot of an entity the ledger knows, under the names the captures give them: its pack or its pocket, what it wears
// or holds, a frame's item. What is taken is written here, so the notes the captures keep on the entity go with it. [inPocket]
// names a slot of a mob's pocket, once it has been changed. A cart whose loot is still to be rolled has nothing in it.
private fun pocketsOf(entity: Entity, inPocket: (Int) -> Holder): List<Pocket> {
    val inventory = (entity as? InventoryHolder)?.inventory
    val pack = when {
        inventory == null || lootWaits((entity as CraftEntity).handle) -> null
        carriesInventory(entity) -> pocketOf(inventory, inPocket)
        else -> containerHolders(inventory)?.let { names ->
            if (hasMountWindow(entity)) mountPack(entity, inventory, names) else pocketOf(inventory, names)
        }
    }
    val worn = (entity as? LivingEntity)?.let(::wornBy)
    val framed = (entity as? ItemFrame)?.let { frame ->
        val put = { slot: Int, stack: ItemStack? ->
            frame.setItem(stack, false)
            if (stack == null) unbookHeld(frame, slot)
        }
        Pocket(1, { frame.item }, put, { EntitySlot(frame.uniqueId, it) }, worn = true)
    }
    return listOfNotNull(pack, worn, framed)
}

// The first of its slots are what it wears, and are noted on it where that was put on with a click.
private fun mountPack(entity: Entity, inventory: Inventory, filedUnder: (Int) -> Holder): Pocket {
    val put = { slot: Int, stack: ItemStack? ->
        inventory.setItem(slot, stack)
        val worn = (filedUnder(slot) as EntitySlot).slot
        if (stack == null && worn < ENTITY_ITEM_SLOT) unbookHeld(entity, worn)
    }
    return Pocket(inventory.size, inventory::getItem, put, filedUnder)
}

private fun wornBy(entity: LivingEntity): Pocket? {
    val gear = entity.equipment ?: return null
    val slots = EquipmentSlot.entries.filter(entity::canUseEquipmentSlot)
    val put = { i: Int, stack: ItemStack? ->
        gear.setItem(slots[i], stack, true)
        if (stack == null) unbookHeld(entity, slotIndex(slots[i]))
    }
    return Pocket(slots.size, { gear.getItem(slots[it]) }, put, { EntitySlot(entity.uniqueId, slotIndex(slots[it])) }, worn = true)
}

/** What live entities hold, as a rollback empties and fills them, each on its own thread. */
class EntityHold(
    private val codec: ItemFormCodec,
    private val captures: Captures,
    private val formOf: (Long) -> ByteArray?,
    private val sink: (List<Transfer>) -> Unit,
) {
    // One slot of an entity, under its name in the ledger.
    private class Place(val under: EntitySlot, val pocket: Pocket, val index: Int) {
        var stack: ItemStack?
            get() = pocket.get(index)?.takeUnless { it.isEmpty }
            set(value) = pocket.put(index, value)
    }

    // A horse's saddle is in its window and on its back: one place, or it would be there twice.
    private fun placesIn(entity: Entity): List<Place> = pocketsOf(entity) { pocketSlot(entity, it) }.flatMap { pocket ->
        (0 until pocket.size).map { Place(checkNotNull(pocket.filedUnder)(it) as EntitySlot, pocket, it) }
    }.distinctBy { it.under }

    /**
     * Lays what an entity holds on the ground before a rollback takes it out of the world, at [at]: others' things would be
     * gone with it. What is loot there is found lying. All but what the rollback undone with it had [put] there, so many of
     * each form.
     */
    fun layOut(entity: Entity, actor: UUID?, at: Long, put: Map<Long, Int>) {
        captures.pockets.caughtUp(entity)
        val stays = put.mapNotNull { (id, n) -> formOf(id)?.let { Staying(it, n) } }
        val rows = booked(entity).mapNotNull { (place, item) ->
            val stack = checkNotNull(place.stack)
            val own = stays.firstOrNull { it.form.contentEquals(item.form) }?.take(item.count) ?: 0
            val n = item.count - own
            if (n == 0) return@mapNotNull null
            // Where nothing may lie it goes with the entity, and comes back with it.
            val pile = lay(entity, stack.clone().apply { amount = n }) ?: return@mapNotNull null
            place.stack = if (own == 0) null else stack.clone().apply { amount = own }
            Transfer(Cause.CONTAINER_BREAK_DROP, place.under, pile, item.form, item.damage, n, at, actor = actor)
        }
        captures.pockets.rebook(entity)
        if (rows.isNotEmpty()) sink(rows)
    }

    private class Staying(val form: ByteArray, private var qty: Int) {
        fun take(n: Int): Int = minOf(n, maxOf(0, qty)).also { qty -= it }
    }

    // What is in its slots and on record. What it came into the world wearing is its own, and is not.
    private fun booked(entity: Entity): List<Pair<Place, EncodedItem>> {
        val held = heldBy(entity).keys
        return placesIn(entity).filter { !it.pocket.worn || it.under.slot in held }
            .mapNotNull { place -> codec.encodeOrNull(place.stack)?.let { place to it } }
    }

    /**
     * Writes off at [at] what is still in the slots of an entity as it goes, and takes it out: a cart would spill its chest with
     * nobody to write that. The rows an earlier rollback had [given] it are undone with this, also where nothing is left there.
     */
    fun empty(entity: Entity, actor: UUID?, at: Long, given: List<LedgerEntry>) {
        fun gone(from: Holder, form: ByteArray, damage: Int?, n: Int, reverts: List<PostingRef>) =
            Transfer(Cause.ROLLBACK, from, Void, form, damage, n, at, actor = actor, reverts = reverts)
        val refs = given.map { it.ref }
        val rows = booked(entity).mapIndexed { i, (place, item) ->
            place.stack = null
            gone(place.under, item.form, item.damage, item.count, if (i == 0) refs else emptyList())
        }
        captures.pockets.forget(entity)
        val form = given.firstNotNullOfOrNull { formOf(it.itemFormId) }
        sink(if (rows.isEmpty() && form != null) listOf(gone(Void, form, null, 1, refs)) else rows)
    }

    // Null where another plugin would not have it there.
    private fun lay(entity: Entity, stack: ItemStack): ItemEntityRef? {
        val n = stack.amount
        val pile = entity.world.dropItem(entity.location, stack) { captures.items.forgetBirth(it.uniqueId, n) }
        return ItemEntityRef(pile.uniqueId).takeIf { pile.isInWorld }
    }

    // So many of a form more, or below zero less, in a slot by what others did.
    private class Net(val under: EntitySlot, val form: ByteArray, val damage: Int?, val qty: Int)

    /**
     * Puts an entity [back], and does to its slots again what [others] did to them since the moment it goes back to: what they
     * put in would be gone, and what they took would be there twice. With no [back] it was made anew, and so are their things.
     */
    fun keeping(entity: Entity, others: List<LedgerEntry>, actor: UUID?, back: (() -> Unit)?) {
        val nets = others.groupBy { it.holder as EntitySlot to it.itemFormId }.mapNotNull { (key, all) ->
            val sum = all.sumOf { it.qty }
            formOf(key.second)?.takeIf { sum != 0 }?.let { Net(key.first, it, all.last().damage, sum) }
        }
        val held = nets.filter { it.qty > 0 }.associateWith { net ->
            if (back == null) codec.decode(net.form, net.qty, net.damage).let(CraftItemStack::asBukkitCopy) else heldIn(entity, net)
        }
        back?.invoke()
        if (nets.isEmpty()) return
        val rows = ArrayList<Transfer>()
        fun row(from: Holder, to: Holder, net: Net, qty: Int) {
            if (qty > 0) rows += Transfer(Cause.ROLLBACK, from, to, net.form, net.damage, qty, System.currentTimeMillis(), actor = actor)
        }
        // What went out first: it may lie where something came in.
        for (net in nets.sortedBy { it.qty }) {
            if (net.qty < 0) {
                row(Void, net.under, net, -net.qty - takeOut(entity, net))
            } else {
                val stack = held[net]
                row(net.under, Void, net, net.qty - (stack?.amount ?: 0))
                if (stack != null) for ((to, n) in putIn(entity, net, stack)) if (to != net.under) row(net.under, to, net, n)
            }
        }
        captures.pockets.rebook(entity)
        if (rows.isNotEmpty()) sink(rows)
    }

    private fun matches(stack: ItemStack, net: Net) = codec.encodeOrNull(stack)?.form?.contentEquals(net.form) == true

    private fun heldIn(entity: Entity, net: Net): ItemStack? = placesIn(entity).firstOrNull { it.under == net.under }?.stack
        ?.takeIf { matches(it, net) }?.let { stack -> stack.clone().apply { amount = minOf(amount, net.qty) } }

    private fun takeOut(entity: Entity, net: Net): Int {
        val place = placesIn(entity).firstOrNull { it.under == net.under }
        val stack = place?.stack?.takeIf { matches(it, net) } ?: return 0
        val n = minOf(stack.amount, -net.qty)
        place.stack = if (n == stack.amount) null else stack.clone().apply { amount -= n }
        return n
    }

    // Into its own slot, or where that is full by now into a free one beside it, or else on the ground. How many went where.
    private fun putIn(entity: Entity, net: Net, stack: ItemStack): List<Pair<Holder, Int>> {
        val places = placesIn(entity)
        val own = places.firstOrNull { it.under == net.under }
        val beside = if (own?.pocket?.worn != false) emptyList() else places.filter { it.pocket === own.pocket && it.stack == null }
        val went = ArrayList<Pair<Holder, Int>>()
        var left = stack.amount
        for (place in listOfNotNull(own) + beside) {
            val there = place.stack
            val room = if (there == null) stack.maxStackSize else if (matches(there, net)) there.maxStackSize - there.amount else 0
            val n = minOf(left, room)
            if (n <= 0) continue
            left -= n
            place.stack = stack.clone().apply { amount = n + (there?.amount ?: 0) }
            if (place.pocket.worn) bookHeld(entity, place.under.slot, net.form)
            went += place.under to n
        }
        // What came and went in turn may be more than one pile can hold.
        while (left > 0) {
            val n = minOf(left, stack.maxStackSize)
            went += (lay(entity, stack.clone().apply { amount = n }) ?: Void) to n
            left -= n
        }
        return went
    }
}

// What lies in a grid or on a bench falls back into their hands as it closes. The passes leave those slots to whoever's they
// are, so it is written here. The result is nobody's until it is taken.
private fun benchOf(player: Player): Pocket? {
    val view = player.openInventory
    val top = view.topInventory
    val under = top.takeIf { returnsOnClose(it.type.name, cursorEmpty = true) }?.let(::containerHolders) ?: return null
    val get = { slot: Int -> if (view.getSlotType(slot) == InventoryType.SlotType.RESULT) null else top.getItem(slot) }
    return Pocket(top.size, get, top::setItem, under)
}

/**
 * Up to `want` of one form taken out of slot after slot, or with `inside` only out of the bundle or box of that name.
 * `rows` are what the taking has to write itself, `seen` how many the player's pass will find missing and has to be given a
 * reason for.
 */
internal class Haul(
    private val codec: ItemFormCodec,
    private val form: ByteArray,
    private val want: Int,
    private val actor: UUID?,
    val now: Long = System.currentTimeMillis(),
    private val inside: UUID? = null,
) {
    val rows = ArrayList<Transfer>()

    /** What moved to another place of a bundle something was taken out of: no part of what was taken. */
    val shifts = ArrayList<Transfer>()
    var got = 0
        private set
    var seen = 0
        private set
    val left: Int get() = want - got

    // One for each taking: what wears lies one to a slot.
    private val damages = ArrayList<Int?>()
    val worn: List<Int> get() = wornOf(damages)

    private fun matching(stack: ItemStack?) = codec.encodeOrNull(stack)?.takeIf { it.form.contentEquals(form) }

    private fun took(n: Int, from: Holder?, damage: Int?) {
        got += n
        damages += damage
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
            Pocket(stash.size, stash::get, { slot, stack -> stash[slot] = stack }, { CreativeStash(player.uniqueId, it) })
        }
        val cursor = Pocket(1, { player.itemOnCursor }, { _, stack -> player.setItemOnCursor(stack) })
        // The pass reads an ender chest only while it is open; shut, nothing would write this.
        val enderOpen = player.openInventory.topInventory.type == InventoryType.ENDER_CHEST
        val ender = pocketOf(player.enderChest, if (enderOpen) null else { slot -> PlayerEnder(player.uniqueId, slot) })
        val all = listOfNotNull(carried, cursor.takeIf { stash == null }, benchOf(player).takeIf { stash == null }, ender)
        for (pocket in all) outOf(pocket)
        outOfBoxesIn(all)
        if (stash != null) rewriteStash(player, stash)
    }

    /** Out of an entity's own slots, then out of the shulker boxes in them. On the entity's own thread. */
    fun outOf(entity: Entity, pockets: MobInventories) {
        val all = pocketsOf(entity) { slot -> pockets.thrown(entity, form) ?: pocketSlot(entity, slot) }
        for (pocket in all) outOf(pocket)
        outOfBoxesIn(all)
    }

    private fun outOfBoxesIn(pockets: List<Pocket>) {
        for (pocket in pockets) {
            for (slot in 0 until pocket.size) outOfBox(pocket.get(slot), pocket.filedUnder == null) { pocket.put(slot, it) }
        }
    }

    private fun outOf(pocket: Pocket) {
        if (inside != null) return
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
            if (left == 0 || inside != null) break
            val here = slots.get(slot)
            val encoded = if (here.isEmpty) null else codec.encode(here).takeIf { it.form.contentEquals(form) }
            if (encoded != null) {
                val n = minOf(left, here.count)
                slots.set(slot, if (n == here.count) NmsItemStack.EMPTY else here.copyWithCount(here.count - n))
                took(n, at.copy(slot = slot), encoded.damage)
            }
        }
        for (slot in 0 until slots.size) {
            outOfBox(CraftItemStack.asBukkitCopy(slots.get(slot))) { slots.set(slot, CraftItemStack.asNMSCopy(it)) }
        }
        if (got > 0) slots.changed()
    }

    /**
     * Out of a shulker box or a bundle as an item, which is handed to `put` without what was taken. Its contents are
     * filed under its own name, not the slot: written here, unless it lies where the player's pass is `watching`.
     */
    fun outOfBox(stack: ItemStack?, watching: Boolean = false, put: (ItemStack) -> Unit) {
        if (left == 0 || stack == null) return
        val box = CraftItemStack.asNMSCopy(stack)
        val owner = NestedItems.ownerOf(box)?.takeIf { inside == null || it == inside } ?: return
        val items = NestedItems.contents(box)
        val before = got
        for ((index, child) in items) {
            if (left == 0) break
            val encoded = if (child.isEmpty) null else matching(CraftItemStack.asBukkitCopy(child))
            if (encoded != null) {
                val n = minOf(left, child.count)
                child.shrink(n)
                took(n, Nested(owner, index).takeUnless { watching }, encoded.damage)
            }
        }
        if (got == before) return
        if (box.has(DataComponents.BUNDLE_CONTENTS)) {
            val kept = items.filterNot { it.second.isEmpty }
            if (!watching) shifts += closedUp(owner, kept)
            box.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(kept.map { it.second }))
        } else {
            val slots = MutableList(items.last().first + 1) { NmsItemStack.EMPTY }
            for ((index, child) in items) slots[index] = child
            box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(slots))
        }
        put(CraftItemStack.asBukkitCopy(box))
    }

    // A bundle has no empty places: what lay behind the taken moves down, written as the pass writes such a move.
    private fun closedUp(owner: UUID, kept: List<Pair<Int, NmsItemStack>>) = kept.mapIndexedNotNull { place, (index, stack) ->
        if (place == index) return@mapIndexedNotNull null
        Transfer(Cause.BUNDLE_INSERT, Nested(owner, index), Nested(owner, place), codec.encode(stack).key, stack.count, now)
    }
}
