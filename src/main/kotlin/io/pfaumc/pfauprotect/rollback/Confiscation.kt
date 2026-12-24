package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.OwedItem
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.tr
import java.util.UUID
import java.util.logging.Level
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.Plugin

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
    private val ledger: RocksItemLog,
    codec: ItemFormCodec,
    private val capture: ContainerCaptureListener,
    items: WorldItemListener,
    private val sink: (List<Transfer>) -> Unit,
) : Listener {
    private val tools = Tools(plugin, ledger, codec, capture, items, sink)
    private val giving = Giving(tools)

    // Players one by one; piles together, since there can be dozens of them and none has a name.
    fun describe(owed: List<Owed>, hide: Boolean = false): String {
        val players = owed.filter { it.taker is Carrier }.groupBy { it.taker as Carrier }.map { (taker, all) ->
            val offline = tr(" (offline, at their next join)", " (не в сети, при следующем входе)")
            val who = nameOrId(taker.player) + if (Bukkit.getPlayer(taker.player) == null) offline else ""
            "$who: ${amounts(all)}"
        }
        val stored = owed.filter { it.taker is Stored }.groupBy { (it.taker as Stored).at }.map { (at, all) ->
            val place = placeText(at.world, at.x, at.y, at.z, hide)
            tr("container at $place: ${amounts(all)}", "контейнер в $place: ${amounts(all)}")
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
        return (players + stored + lying + vanished).joinToString("; ")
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
            // A debt whose contents could not be read stays owed for the next join rather than given empty.
            val failed = HashSet<OwedItem>()
            val madeFor = owedItems.filter { it.qty < 0 }.associateWith { item -> giving.madeOwed(item) { failed += item } }
            // After the join's reconciliation read the ledger, like the stash swap: rows filed before that read would be
            // booked against the slots as they stood before them.
            player.scheduler.runDelayed(plugin, {
                capture.afterJoinRead(player) {
                    try {
                        for ((actor, group) in owedItems.groupBy(OwedItem::actor)) {
                            val (taking, given) = group.partition { it.qty > 0 }
                            val order = Order(actor, sender = null)
                            Pursuit(tools, giving, order).fromPlayer(player, taking.map { trails.getValue(it) })
                            for (item in given) {
                                val made = madeFor[item] ?: continue
                                giving.toPlayer(player, Gift(item.formId, -item.qty, item.slots, item.since), made, order)
                            }
                        }
                        Bukkit.getAsyncScheduler().runNow(plugin) { ledger.forgive(owedItems - failed) }
                    } catch (failure: Exception) {
                        plugin.logger.log(Level.SEVERE, "taking back what ${player.name} owed a rollback failed", failure)
                    }
                }
            }, null, JOIN_DELAY_TICKS)
        }
    }

    fun name(formId: Long): String = tools.name(formId)
}
