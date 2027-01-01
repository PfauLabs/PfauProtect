package io.pfaumc.pfauprotect.rollback

import io.canvasmc.canvas.event.PlayerPostRespawnAsyncEvent
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Ui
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
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kept
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.Party
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Settlement
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.Swap
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.UndoNote
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.wornOf
import io.pfaumc.pfauprotect.rewriteStash
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.stashContents
import io.pfaumc.pfauprotect.storage.Answer
import io.pfaumc.pfauprotect.storage.Debt
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.nmsView
import io.pfaumc.pfauprotect.storage.written
import io.pfaumc.pfauprotect.tr
import net.minecraft.core.component.DataComponents
import org.bukkit.Bukkit
import org.bukkit.Location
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level

// A joining player's slots are taken as the starting point of their first pass on the join itself, and
// what is taken back has to come after that or the pass reads it as nothing having happened.
private const val JOIN_DELAY_TICKS = 2L

private const val RESPAWN_DELAY_TICKS = 20L

// The middle of a block.
private const val HALF = 0.5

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
    private val tools = Tools(plugin, ledger, codec, captures, sink = sink)

    // Whom it is about to ask: a rollback may give one of the dead back their things one by one.
    private val asked: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    private val giving = Giving(tools) { dead ->
        // Back to life before it was on the list, they were asked for nothing then. Still dead, they are asked as they come back.
        val id = dead.uniqueId
        val over = Runnable { asked -= id }
        if (plugin.isEnabled && asked.add(id)) {
            val ask = { _: ScheduledTask ->
                // Before the list is read: whatever goes on it from now on asks anew.
                over.run()
                if (!dead.isDead) collect(dead, delay = 1)
            }
            dead.scheduler.runDelayed(plugin, ask, over, RESPAWN_DELAY_TICKS) ?: over.run()
        }
    }
    internal val hands = HandWork(tools, giving)
    internal val words = Words(tools)
    internal val reach = Reach(plugin, journal.blocks)

    /** What undoing an earlier rollback comes to, on record first and then handed out. Off the region threads. */
    internal fun carryOut(undoing: Undoing, order: Order) {
        if (undoing.empty) return
        ledger.exchange(undoing.exchange())
        ledger.anyForm()?.let { form -> for ((marks, notes) in undoing.markings) tools.mark(form, order.actor, marks, notes) }
        if (undoing.again.isNotEmpty()) takenAgain(undoing.again, order)
        for (laid in undoing.laid) giving.layDown(laid, order)
        // Also whoever joined while it held what they owe, and was not asked.
        collectOf(undoing.owing.map { it.first } + undoing.asked, order)
    }

    /** Lets go of the debts [order] still holds, and asks whoever joined while it did. */
    internal fun letGo(order: Order) {
        val held = order.holding.map { it.player }
        order.letGo(ledger)
        collectOf(held, order)
    }

    /** The server stops: what was settled with players is on record by the time the ledger closes. */
    internal fun close() = tools.filing.rest()

    private fun collectOf(players: List<UUID>, order: Order) {
        for (player in players.distinct()) Bukkit.getPlayer(player)?.let { collect(it, delay = 1, order) }
    }

    // Given back once more and that undone at once: the postings stand as if nothing had given them back.
    private fun takenAgain(postings: List<PostingRef>, order: Order) {
        tools.mark(ledger.anyForm() ?: return, order.actor, postings)
        tools.unmark(postings, order.actor)
    }

    /** Files that a taker's debt was paid out of a place of their own, which this rollback took it back from. */
    internal fun notePaid(item: Owed, share: Share, from: Holder, order: Order) {
        val taker = item.taker as? Carrier ?: return
        val party = Party(PlayerInv(taker.player, 0), item.since, order.run, from)
        tools.note(ledger.form(item.formId), listOf(Settlement(order.run, item.formId, share, party)))
    }

    internal fun take(owed: List<Owed>, order: Order) {
        if (owed.isNotEmpty()) Pursuit(tools, giving, order).take(owed)
    }

    /** What was owed by a player while they were offline, taken on their join. */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) = collect(event.player, JOIN_DELAY_TICKS)

    /** What a player was to get while dead. PlayerRespawnEvent never fires on this fork. */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onRespawn(event: PlayerPostRespawnAsyncEvent) {
        // Not at once: what they were to get a moment ago is still being filed.
        event.player.scheduler.runDelayed(plugin, { collect(event.player, delay = 1) }, null, RESPAWN_DELAY_TICKS)
    }

    // Whatever the take fails with is logged by name, and the debt stays for the next join.
    @Suppress("TooGenericExceptionCaught")
    private fun collect(player: Player, delay: Long, under: Order? = null) {
        if (!plugin.isEnabled) return
        Bukkit.getAsyncScheduler().runNow(plugin) {
            val all = ledger.owedBy(player.uniqueId)
            if (all.isEmpty()) return@runNow
            // Read here, off the player's thread.
            val trails = trailsOf(ledger, player.uniqueId, all)
            val hold = reach.hold(trails.values.toList())
            if (hold == null) {
                plugin.logger.warning("what ${player.name} owes a rollback stays owed: the chunks it lies in did not load")
            }
            // By who ran the rollback this pays or is paid by, and when: an undoing of it waits for all of this.
            val orders = HashMap<Pair<UUID?, Long>, Order>()
            val errands = Errands { lettingGo(hold, orders.values) }
            try {
                // What they are to get lies in no chunk.
                val owedItems = if (hold == null) all.filter { it.qty < 0 } else all
                if (owedItems.isEmpty()) return@runNow
                // A debt this build cannot name, or whose contents could not be read, stays owed for the next join.
                val failed = unnamed(ledger, owedItems).toHashSet()
                for (item in failed) plugin.logger.warning("still between ${player.name} and a rollback: no item form ${item.formId}")
                val madeFor = owedItems.filter { debt -> debt.qty < 0 && debt !in failed }
                    .associateWith { debt -> giving.madeOwed(debt) { failed += debt } }
                // After the join's reconciliation read the ledger, like the stash swap: rows filed before that read would be
                // booked against the slots as they stood before them.
                errands.begin()
                player.scheduler.runDelayed(plugin, {
                    capture.afterJoinRead(player, retired = errands::end) {
                        // One an undoing has struck off since it was read is not here to settle.
                        val claimed = (owedItems - failed).filter(ledger::claim)
                        // After the hands and not before: a server that dies in between loses what the hands got with the rest of
                        // them unsaved, and the debt is still there to settle.
                        val forgive = { done: List<OwedItem> ->
                            tools.filing {
                                ledger.forgive(done)
                                ledger.release(claimed)
                            }
                        }
                        try {
                            // Rollback by rollback, what they owe one first: an undoing gives back what the rollback before it took.
                            val turns = claimed.sortedWith(compareBy<OwedItem> { it.debt.answer?.run ?: 0 }.thenBy { it.qty < 0 })
                            val missing = Missing()
                            settleEach(turns, forgive) { item ->
                                val run = item.debt.answer?.run ?: 0
                                val order = orders.getOrPut(item.actor to run) {
                                    ledger.chases.begin(run)
                                    Order(item.actor, sender = null, run, under?.missing?.takeIf { under.run == run } ?: missing, errands)
                                }
                                val made = madeFor[item]
                                if (made == null) {
                                    // Forgiven at once, or a stop in between would have it taken twice.
                                    Pursuit(tools, giving, order).fromPlayer(player, listOf(trails.getValue(item)))
                                } else {
                                    val gift = Gift(item.formId, -item.qty, item.debt.kept, item.since, item.debt.answer)
                                    giving.toPlayer(player, gift, made, order)
                                }
                            }
                        } catch (failure: Exception) {
                            plugin.logger.log(Level.SEVERE, "taking back what ${player.name} owed a rollback failed", failure)
                        } finally {
                            errands.end()
                        }
                    }
                }, errands::end, delay) ?: errands.end()
            } finally {
                errands.end()
            }
        }
    }

    // What is taken there is queued a last time after the pursuit is through.
    private fun lettingGo(hold: ChunkHold?, orders: Collection<Order>) {
        orders.forEach { ledger.chases.end(it.run) }
        if (hold != null && plugin.isEnabled) Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { hold.release() }, HOLD_LINGER_TICKS)
    }
}

/** Who has what a rollback asks for, as the chat says it. */
internal class Words(private val tools: Tools) {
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

    private fun amounts(owed: List<Owed>) =
        owed.groupBy { it.formId }.entries.joinToString(", ") { (form, all) -> "${all.sumOf { it.qty }} ${name(form)}" }

    fun name(formId: Long): String = tools.name(formId)
}

/** What a rollback puts into players' hands and takes out of them, where that is what it undoes. */
internal class HandWork(private val tools: Tools, private val giving: Giving) {
    private val ledger = tools.ledger

    /** Takes away what came into a player's hands, its postings marked as given back. [hands] are theirs, by the move's number. */
    fun takeAway(move: HandMove, hands: PlayerInv, order: Order) {
        val lay = move.origin.lay
        val wear = Wear(move.origin)
        val taken = { formId: Long, n: Int, worn: List<Int> ->
            wear.next(formId, n, worn).also { kept ->
                val gift = Gift(formId, n, kept, move.origin.at, got(order, formId, hands, n))
                if (lay != null) giving.layDown(Laid(lay, gift, move.origin.out), order)
            }
        }
        Pursuit(tools, giving, order) { formId, n, worn -> taken(formId, n, worn) }.take(move.owed.map { it.at(hands) })
        // What they were to get and never got is as good as taken.
        for (item in move.owed.filter { it.taker is Vanished }) {
            val worn = taken(item.formId, item.qty, emptyList()).worn
            paidBy(payerOf(item), item, hands, order, worn)
        }
        mark(move, hands, order)
    }

    private fun got(order: Order, formId: Long, place: Holder, n: Int): Answer? =
        if (order.run == 0L) null else Answer(order.run, formId, listOf(Share(place, -n)))

    private fun payerOf(item: Owed) = (item.taker as Vanished).entity.let { if (it == NOBODY) Void else PlayerInv(it, 0) }

    // On record as paid for what the hands of the move got, with nothing moved now.
    private fun paidBy(who: Holder, item: Owed, hands: PlayerInv, order: Order, worn: List<Int> = emptyList()) {
        if (order.run == 0L) return
        val party = Party(who, since = if (item.since > 0) item.since else order.run, worn = worn)
        tools.note(ledger.form(item.formId), listOf(Settlement(order.run, item.formId, Share(hands, item.qty), party)))
    }

    /**
     * Marks what commands did to piles as undone, and puts down what they took off them: a second rollback asks nobody for
     * it, and undoing this one finds it. What could not be put down is as if never undone, for the next rollback to find:
     * by these marks alone, for this one may be undone and done anew before that is known.
     */
    // ponytail: of a removal partly made good by a thief what could not be put down is only logged. Standing again it would
    // be put down whole; to tell the parts apart takes a mark with an amount.
    fun unmake(births: List<LedgerEntry>, laid: List<Laid>, order: Order) {
        for (birth in births) {
            val note = HandNote(order.run, birth.holder, back = false, birth.spot, birth.ref)
            ledger.form(birth.itemFormId)?.let { tools.mark(it, order.actor, listOf(birth.ref), listOf(note)) }
        }
        val marks = laid.map { tools.marksOf(it.undoes) }
        for ((one, mine) in laid.zip(marks)) giving.layDown(one, order) {
            tools.filing(order.errands.one { tools.strike(mine, order.actor) })
        }
    }

    // Nothing moves, so no posting is written: only the mark, and what undoing this goes by.
    private fun mark(move: HandMove, hands: PlayerInv, order: Order) {
        val form = move.owed.firstNotNullOfOrNull { ledger.form(it.formId) } ?: return
        if (move.marks.isEmpty()) return
        val note = HandNote(order.run, hands, move.back, move.origin.spot, move.marks.first()).takeIf { order.run != 0L }
        tools.mark(form, order.actor, move.marks, listOfNotNull(note))
    }

    /**
     * Gives a player back what left them: taken from whoever has it, as it is taken, and what is gone for good
     * out of nothing.
     */
    fun restore(move: HandMove, hands: PlayerInv, order: Order) {
        val wear = Wear(move.origin)
        val giveBack = { formId: Long, n: Int, worn: List<Int> ->
            wear.next(formId, n, worn).also { kept ->
                giving.give(move.player, Gift(formId, n, kept, move.origin.at, got(order, formId, hands, n)), order)
            }
        }
        val fromNothing = { formId: Long, n: Int ->
            paidBy(Void, Owed(Carrier(move.player), formId, n), hands, order, giveBack(formId, n, emptyList()).worn)
        }
        // What went between the read and the take (a pile no longer there, what its taker used up and put
        // nowhere to be found) is gone for good like a burned pile, and given out of nothing the same way,
        // so every posting marked below was given back one way or the other. Not where an earlier giving back is undone:
        // what its player no longer has, nobody gets, unless the undoing gives it to them yet.
        val gone = if (move.origin.undoes) null else fromNothing
        val (vanished, held) = move.owed.partition { it.taker is Vanished }
        // One let off a debt they had not paid gets nothing: they have it. Nor does one who had paid, and picked up what was put
        // down for that: it is where it was, and is no payment to be asked for as this is undone.
        val (own, others) = held.partition { move.origin.undoes && it.taker == Carrier(move.player) }
        if (move.origin.at == 0L) for (item in own) paidBy(PlayerInv(move.player, 0), item, hands, order)
        Pursuit(tools, giving, order, gone = gone) { formId, n, worn -> giveBack(formId, n, worn) }.take(others.map { it.at(hands) })
        for (item in vanished) {
            val worn = giveBack(item.formId, item.qty, emptyList()).worn
            paidBy(if (move.origin.undoes) payerOf(item) else Void, item, hands, order, worn)
        }
        mark(move, hands, order)
    }

    /** Who has the bucket with the mob by now. Off the region threads: it reads the ledger. */
    fun whoHas(bucket: Bucketed): Owed =
        Trails(ledger, Tracer(Histories(ledger, bucket.at))).pursue(bucket.player, bucket.withMob, 1, bucket.at)

    /** Takes the bucket with the mob from whoever [has] it and gives as many of the one it was back. */
    fun exchange(bucket: Bucketed, has: Owed, order: Order) {
        val mob = EntitySlot(bucket.mob, 0)
        val give = { _: Long, n: Int, _: List<Int> ->
            giving.give(bucket.player, Gift(bucket.empty, n, answer = got(order, bucket.empty, mob, n)), order)
        }
        Pursuit(tools, giving, order, taken = give).take(listOf(has.at(mob)))
    }
}

/**
 * Hands out how what one move gives back was, in the order it was lost in, whichever threads ask. Where that is not on
 * record it is as it was taken.
 */
private class Wear(origin: Origin) {
    private val left = HashMap(origin.kept)

    @Synchronized
    fun next(formId: Long, n: Int, taken: List<Int>): Kept {
        val kept = left[formId] ?: Kept()
        left[formId] = kept.after(n)
        return Kept(kept.slots, kept.worn.take(n).ifEmpty { taken })
    }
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
        forgive(settled)
    }
}

/** The captures a taking back goes past: each is told of what it writes itself. */
class Captures(internal val slots: ContainerCaptureListener, internal val items: WorldItemListener, internal val pockets: MobInventories)

/** What is still on its way for one rollback or one join, itself included until its first [end]; [over] once it all is. */
internal class Errands(private val over: () -> Unit) {
    private val open = AtomicInteger(1)
    private val told = AtomicBoolean()

    fun begin() {
        open.incrementAndGet()
    }

    fun end() {
        if (open.decrementAndGet() == 0 && told.compareAndSet(false, true)) over()
    }

    /** One begun, done now; whatever it begins itself is waited for too. */
    fun end(work: () -> Unit) = try {
        work()
    } finally {
        end()
    }

    /** One that is begun, for somebody to do once. */
    fun one(work: () -> Unit): () -> Unit {
        begin()
        return { end(work) }
    }
}

/**
 * Whose word a take or a give goes by, and who hears of it: nobody, on the join of a player who owed it. [run] is when the
 * rollback began, under which it is all kept on record; 0 for a preview, and for a debt from before there were records.
 */
internal class Order(
    val actor: UUID?,
    val sender: CommandSender?,
    val run: Long = 0,
    val missing: Missing = Missing(),
    val errands: Errands = Errands {},
) {
    /**
     * The debts taken away from the joins that would settle them, for an undoing to. Once it settles them itself they are not
     * its to let go of: a join may have taken one again since.
     */
    val holding = ArrayList<OwedItem>()

    /** Set when the chunks some of it lies in did not load: a pile not found then is not known to be gone. */
    @Volatile
    var unreached = false

    fun letGo(ledger: RocksItemLog) {
        ledger.release(holding)
        holding.clear()
    }

    /** What a debt for [item] answers for, once its taker is not there to pay. */
    fun answer(item: Owed): Answer? = answers(item, item.qty)?.let { Answer(run, item.formId, it) }

    private fun answers(item: Owed, n: Int) = if (run == 0L) null else item.shares.take(n).takeIf { it.isNotEmpty() }

    /** What [n] of [item] taken from [party] settle, place by place. With [swap] they were taken as something made of them. */
    fun settle(item: Owed, n: Int, party: Party, swap: Swap? = null): List<Settlement> {
        val shares = answers(item, n).orEmpty()
        var worn = party.worn
        return shares.map { share ->
            val theirs = party.wearing(worn.take(share.qty))
            worn = worn.drop(share.qty)
            Settlement(run, item.formId, share, theirs, swap.takeIf { shares.size == 1 })
        }
    }

    /** The rows of a take, cut where one place's share ends and the next one's begins, each with what it settles. */
    fun answered(item: Owed, rows: List<Transfer>, party: Party): List<Transfer> = rows.flatMap { row ->
        val settled = settle(item, row.qty, party.wearing(wornOf(listOf(row.damage))))
        val rest = row.qty - settled.sumOf { it.share.qty }
        settled.map { row.part(it.share.qty, listOf(it)) } + listOfNotNull(if (rest > 0) row.part(rest, emptyList()) else null)
    }
}

private fun Transfer.part(n: Int, notes: List<Settlement>) =
    Transfer(cause, from, to, form, damage, n, timestamp, kind, confidence, actor, reverts, spot, notes)

/**
 * What only the ledger is to be told, off the region threads. Whose hands it was settled with is saved as the server stops,
 * and a debt still on record then would be settled again: [rest] has all of it on record before the ledger closes.
 */
internal class Filings(private val plugin: Plugin, private val offThread: (() -> Unit) -> Unit) {
    private class Filing(private val action: () -> Unit) {
        private var done = false

        @Synchronized
        fun run() {
            if (take()) action()
        }

        /** Whether it is still to be done, and whoever asks is to do it. */
        @Synchronized
        fun take(): Boolean = !done.also { done = true }
    }

    private val waiting = ConcurrentLinkedQueue<Filing>()

    operator fun invoke(action: () -> Unit) {
        val one = Filing(action).also { waiting += it }
        // Of a stopping server nothing is asked any more: this is one of the rest.
        if (plugin.isEnabled) {
            offThread {
                try {
                    one.run()
                } finally {
                    waiting -= one
                }
            }
        }
    }

    /** [action] once the server stops, unless what this returns was asked before and said that it is not needed. */
    fun unless(action: () -> Unit): () -> Boolean {
        val one = Filing(action).also { waiting += it }
        return { one.take().also { waiting -= one } }
    }

    fun rest() {
        while (true) {
            val one = waiting.poll() ?: return
            runCatching { one.run() }.onFailure { plugin.logger.log(Level.SEVERE, "what a rollback settled was not filed", it) }
        }
    }
}

/** What taking from players and giving to them work with. */
internal class Tools(
    val plugin: Plugin,
    val ledger: RocksItemLog,
    val codec: ItemFormCodec,
    val captures: Captures,
    // Hands on the entity of that uuid, or null, on a thread that may ask for it.
    val find: (UUID, (Entity?) -> Unit) -> Unit = { uuid, then ->
        Bukkit.getGlobalRegionScheduler().execute(plugin) { then(Bukkit.getEntity(uuid)) }
    },
    val sink: (List<Transfer>) -> Unit,
) {
    val capture get() = captures.slots
    val items get() = captures.items
    val filing = Filings(plugin, ::offThread)

    fun name(formId: Long): String = itemKey(ledger, formId) ?: "item form $formId"

    /** A row for what moved nothing: the postings it gives back, and what undoing the rollback goes by. */
    fun mark(form: ByteArray, actor: UUID?, reverts: List<PostingRef>, notes: List<UndoNote> = emptyList()) {
        val now = System.currentTimeMillis()
        sink(listOf(Transfer(Cause.ROLLBACK, Void, Void, form, null, 1, now, actor = actor, reverts = reverts, notes = notes)))
    }

    /** Takes back that these postings were given back, whatever [mark] said so. Off the region threads. */
    fun unmark(postings: List<PostingRef>, actor: UUID?) = strike(marksOf(postings), actor)

    /** By what these postings count as given back now. Off the region threads. */
    fun marksOf(postings: List<PostingRef>): List<PostingRef> {
        ledger.drain()
        return ledger.compensated(postings).values.distinct().map { PostingRef(it, 0) }
    }

    /** Takes back the [marks] themselves. Off the region threads. */
    fun strike(marks: List<PostingRef>, actor: UUID?) {
        if (marks.isNotEmpty()) ledger.anyForm()?.let { mark(it, actor, marks) }
    }

    fun note(form: ByteArray?, notes: List<UndoNote>) {
        if (form != null && notes.isNotEmpty()) mark(form, null, emptyList(), notes)
    }

    fun offThread(action: () -> Unit) {
        plugin.server.asyncScheduler.runNow(plugin) { action() }
    }

    /**
     * Runs `action` on the player's own thread once their join is read. A player who leaves between the two gets
     * `left` instead, whether they left before the task was queued (a null task) or after, or the server stopped first.
     */
    fun onPlayer(player: Player, left: () -> Unit, action: () -> Unit) {
        val still = filing.unless(left)
        val gone = { if (still()) left() }
        player.scheduler.run(plugin, { capture.afterJoinRead(player, retired = gone) { if (still()) action() } }, gone) ?: gone()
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
        find(entity) {
            val found = it as? T
            if (found == null) absent() else found.scheduler.run(plugin, { action(found) }, missing) ?: missing()
        }
    }

    fun tell(order: Order, message: Phrase) {
        if (order.sender != null) order.sender.sayNamed(message.text) else plugin.logger.info("rollback at join:$message")
    }
}

/**
 * So many of a form for a player, [kept] as they had them: into the slots they left first. A box or a bundle among them
 * comes back as it was at `asOf`; at 0, which is also what a debt from before that moment was kept says, as its form alone.
 * `answer` is what an earlier rollback took it for.
 */
internal class Gift(
    val formId: Long,
    val qty: Int,
    val kept: Kept = Kept(),
    val asOf: Long = 0,
    val answer: Answer? = null,
)

private fun gaveBack(what: String, player: String, left: Int) = if (left > 0) {
    Phrase(
        "  gave back $what to $player; $left more once they respawn or join again.",
        "  возвращено $what игроку $player; ещё $left после возрождения или при следующем входе.",
    )
} else {
    Phrase("  gave back $what to $player.", "  возвращено $what игроку $player.")
}

/**
 * Puts items out of nothing into players' hands, or on the list of what they are owed. [waits] is told of who was dead when
 * they were to get something, once that is on the list.
 */
internal class Giving(private val tools: Tools, private val waits: (Player) -> Unit = {}) {
    private val ledger = tools.ledger
    private val codec = tools.codec

    /**
     * What fits goes in now, through the pass as a reason for the gain; what does not, at their next join.
     */
    fun give(player: UUID, gift: Gift, order: Order) {
        val errands = order.errands
        val oweLater = { tools.filing(errands.one { owe(player, gift, order) }) }
        val online = tools.plugin.server.getPlayer(player)
        val form = ledger.form(gift.formId)
        if (online == null || form == null || !tools.plugin.isEnabled) {
            oweLater()
            return
        }
        val toThem = { made: Made ->
            errands.begin()
            tools.onPlayer(online, { errands.end(oweLater) }) { errands.end { toPlayer(online, gift, made, order) } }
        }
        val plain = codec.decode(form, 1, null)
        if (gift.asOf <= 0 || NestedItems.ownerOf(plain) == null) {
            toThem(Made(plain))
            return
        }
        // Only a container item waits for the ledger read; a failed one leaves it owed rather than lost.
        tools.offThread(
            errands.one {
                val made = readHeld(gift.formId, "owed instead") { withContents(ledger, codec, form, null, gift.asOf) }
                if (made == null) owe(player, gift, order) else toThem(made)
            },
        )
    }

    /** What a debt to a player is given as; null, and `failed` told, when its contents could not be read. Off the region threads. */
    fun madeOwed(item: OwedItem, failed: () -> Unit): Made? = readHeld(item.formId, "still owed", failed) {
        val form = checkNotNull(ledger.form(item.formId)) { "no item form ${item.formId}" }
        if (item.since > 0) withContents(ledger, codec, form, null, item.since) else Made(codec.decode(form, 1, null))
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

    private fun owe(player: UUID, gift: Gift, order: Order) {
        ledger.owe(player, Debt(gift.formId, -gift.qty, order.actor, gift.asOf, gift.kept, gift.answer))
        for (missed in order.missing.postpone(player, gift.formId, gift.qty)) missed.pursuit.owe(player, missed.item)
    }

    // What the player got is on record as got at each place it was given for. Back into the hands it was lost from, there is
    // none: the giving back itself is on record. What is left of the answer, for what did not fit.
    private fun got(player: Player, gift: Gift, added: Int, form: ByteArray): Answer? {
        val answer = gift.answer ?: return null
        if (added == 0) return answer
        val shares = Shares(answer.shares)
        // ponytail: one made of several goes as a whole even where some of it did not fit; the rest is still given later.
        val given = shares.take(if (answer.swap == null) added else Int.MAX_VALUE)
        val now = System.currentTimeMillis()
        // Asked for again, something made of the loot is found by its making.
        val since = answer.swap?.since?.takeIf { it > 0 } ?: now
        val party = Party(PlayerInv(player.uniqueId, 0), since, now)
        val places = given.filter { (it.place as? PlayerHolder)?.uuid != player.uniqueId }
        tools.note(form, places.map { Settlement(answer.run, answer.formId, it, party) })
        return shares.rest.takeIf { it.isNotEmpty() }?.let { Answer(answer.run, answer.formId, it) }
    }

    /**
     * Puts items down where they lay when they were taken: nobody is there to hand them to. [failed] where none of it was to be;
     * whoever asked is told how many are theirs to hand out.
     */
    fun layDown(laid: Laid, order: Order, failed: () -> Unit = {}) {
        val gift = laid.gift
        // Read off the region threads.
        val read = { madeOwed(OwedItem(NOBODY, ByteArray(0), Debt(gift.formId, -gift.qty, order.actor, gift.asOf))) {} }
        // Whoever runs the server is to be able to hand it out by what the log says.
        val lost = { n: Int, made: Made?, why: Throwable? ->
            val what = "$n ${tools.name(gift.formId)}"
            val place = { hide: Boolean -> laid.at.let { placeText(it.world, it.x, it.y, it.z, hide) } }
            val whole = made?.last(gift, n).orEmpty().joinToString { codec.written(nmsView(it)) }
            val where = "${place(false)} in ${Ui.worldName(laid.at.world)}"
            tools.plugin.logger.log(Level.SEVERE, "$what could not be put down at $where by the rollback ${order.run}: $whole", why)
            order.sender?.let { sender ->
                val at = place(Places.hidden(sender))
                sender.sayNamed(tr("  $what could not be put down at $at.", "  не удалось положить $what на $at."))
            }
            if (n == gift.qty) failed()
        }
        // The server may stop before its chunk is there, and nothing is put into a world that is saved by then.
        val still = tools.filing.unless { lost(gift.qty, read(), null) }
        val none = { made: Made?, why: Throwable? -> if (still()) lost(gift.qty, made, why) }
        if (!tools.plugin.isEnabled) return none(read(), null)
        tools.offThread(
            order.errands.one {
                val made = read() ?: return@one none(null, null)
                val world = Bukkit.getWorld(laid.at.world) ?: return@one none(made, null)
                val at = Location(world, laid.at.x + HALF, laid.at.y + HALF, laid.at.z + HALF)
                order.errands.begin()
                world.getChunkAtAsync(at).whenComplete { _, failure ->
                    order.errands.end {
                        if (failure != null) return@end none(made, failure)
                        val dropping = order.errands.one { if (still()) drop(at, laid, made, order) { n -> lost(n, made, null) } }
                        Bukkit.getRegionScheduler().execute(tools.plugin, at, dropping)
                    }
                }
            },
        )
    }

    private fun drop(at: Location, laid: Laid, made: Made, order: Order, lost: (Int) -> Unit) {
        val gift = laid.gift
        val form = ledger.form(gift.formId) ?: return
        val now = System.currentTimeMillis()
        val shares = Shares(gift.answer?.shares.orEmpty())
        var left = gift.qty
        while (left > 0) {
            val n = minOf(left, made.stack.maxStackSize)
            val stack = made.piece(gift, gift.qty - left, n)
            val pile = at.world.dropItem(at, stack) { tools.items.forgetBirth(it.uniqueId, n) }
            // Another plugin would not have it there.
            if (!pile.isInWorld) break
            val worn = gift.kept.worn.drop(gift.qty - left).take(n)
            val party = Party(ItemEntityRef(pile.uniqueId), now, now, laid.at, laid.out, worn)
            val notes = shares.take(n).map { Settlement(order.run, gift.formId, it, party) }
            val key = ItemKey(form, made.wornAs(gift, gift.qty - left))
            tools.sink(listOf(laid.row(ItemEntityRef(pile.uniqueId), key, n, order, notes)))
            left -= n
        }
        if (left > 0) lost(left)
        if (left < gift.qty && made.restock.isNotEmpty()) tools.sink(made.restock.map { it.row(now, order.actor) })
    }

    /** On the player's own thread. `made` is one of the form, made off it. */
    fun toPlayer(player: Player, gift: Gift, made: Made, order: Order) {
        val form = ledger.form(gift.formId) ?: return
        // While a creative stash stands the slots hold the creative set, which leaving creative throws away: what is
        // given goes into the stash instead, and its rows are written here (the pass sees no slot change).
        val stashed = hasStash(player)
        val dead = player.isDead
        val left = when {
            // The game empties the hands of the dead as they come back to life.
            dead -> gift.qty
            stashed -> toStash(player, made, gift, order.actor)
            else -> fill(player.inventory, made, gift)
        }
        val added = gift.qty - left
        if (added > 0 && !stashed) {
            tools.capture.intend(player, Intent(Cause.ROLLBACK, from = Void, form = form, qty = added, actor = order.actor))
        }
        if (added > 0 && made.restock.isNotEmpty()) tools.sink(made.restock.map { it.row(System.currentTimeMillis(), order.actor) })
        val rest = got(player, gift, added, form)
        if (left > 0) {
            val later = Gift(gift.formId, left, gift.kept.after(added), gift.asOf, rest)
            tools.filing(
                order.errands.one {
                    owe(player.uniqueId, later, order)
                    if (dead) waits(player)
                },
            )
        }
        val change = gift.answer?.swap?.takeIf { added > 0 && it.gaveQty > 0 }
        if (change != null) {
            Pursuit(tools, this, order).fromPlayer(player, listOf(Owed(Carrier(player.uniqueId), change.gaveForm, change.gaveQty)))
        }
        val name = tools.name(gift.formId)
        tools.tell(order, gaveBack("$added $name", player.name, left))
        for (missed in order.missing.claim(player.uniqueId, gift.formId, added)) missed.pursuit.fromPlayer(player, listOf(missed.item))
    }

    // Back where it was first, while that slot is empty, the rest wherever it fits. What did not fit.
    private fun fill(inventory: Inventory, made: Made, gift: Gift): Int {
        val free = { slot: Int -> slot in 0 until inventory.size && inventory.getItem(slot)?.type?.isAir != false }
        return addTo(inventory, made, gift, intoFirstSlots(made, gift, free, inventory::setItem))
    }

    // Into the slots it was first in, while they are free. What is left.
    private fun intoFirstSlots(made: Made, gift: Gift, free: (Int) -> Boolean, put: (Int, ItemStack) -> Unit): Int {
        var rest = gift.qty
        for (slot in gift.kept.slots.distinct()) {
            if (rest == 0) break
            if (free(slot)) {
                val n = minOf(rest, made.stack.maxStackSize)
                put(slot, made.piece(gift, gift.qty - rest, n))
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
            rest = addTo(storage, made, gift, rest)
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

// How worn the one at [index] of the gift is. What is known may be the wear of a tool made of it, and a diamond has none.
private fun Made.wornAs(gift: Gift, index: Int): Int? =
    gift.kept.worn.getOrNull(index)?.takeIf { it > 0 && stack.has(DataComponents.MAX_DAMAGE) }?.coerceAtMost(stack.maxDamage - 1)

// [n] of it from the [first] of the gift on, as worn as that one was.
private fun Made.piece(gift: Gift, first: Int, n: Int): ItemStack {
    val piece = stack.copyWithCount(n)
    wornAs(gift, first)?.let { piece.set(DataComponents.DAMAGE, it) }
    return CraftItemStack.asBukkitCopy(piece)
}

// The last [n] of the gift, pile by pile.
private fun Made.last(gift: Gift, n: Int): List<ItemStack> = (gift.qty - n until gift.qty step stack.maxStackSize)
    .map { first -> piece(gift, first, minOf(stack.maxStackSize, gift.qty - first)) }

// The last [qty] of the gift. What did not fit.
private fun addTo(inventory: Inventory, made: Made, gift: Gift, qty: Int): Int {
    val pieces = when {
        qty == 0 -> emptyList()
        gift.kept.worn.isEmpty() -> listOf(made.piece(gift, 0, qty))
        else -> (gift.qty - qty until gift.qty).map { made.piece(gift, it, 1) }
    }
    return pieces.sumOf { piece -> inventory.addItem(piece).values.sumOf { it.amount } }
}
