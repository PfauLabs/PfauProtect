package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.attribution.AIRS
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.api.HolderRef
import io.pfaumc.pfauprotect.api.LookupPage
import io.pfaumc.pfauprotect.api.LookupRow
import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.api.PlayerRef
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.type.DialogType
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLine
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.Steps
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.capture.entity.TRANSFORMED
import io.pfaumc.pfauprotect.model.EntityKind
import org.bukkit.craftbukkit.inventory.CraftItemStack
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.model.BLOCK_CAUSES
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.ENTITY_PLANE_CAUSES
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.rollback.quiet
import io.pfaumc.pfauprotect.rollback.spot
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.storage.EntryPage
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.ownHolders
import net.minecraft.core.component.DataComponents
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import net.minecraft.nbt.NbtOps
import net.minecraft.world.level.block.entity.SignText
import org.bukkit.Bukkit
import net.minecraft.server.MinecraftServer
import net.minecraft.world.item.Items
import org.bukkit.command.CommandSender
import org.bukkit.plugin.Plugin
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.UNKNOWN_PLACE
import io.pfaumc.pfauprotect.Settings
import kotlin.math.abs
import io.pfaumc.pfauprotect.ROLLBACK_PERMISSION
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import kotlin.jvm.optionals.getOrNull

// How many postings a transaction may hold before it stops being about the position that was asked
// after. A break of a double block with its drops sits well under this.
private const val NEIGHBOURLY_TRANSACTION = 8

// How many entity rows of one chunk a lookup steps over. Entities die far less often than blocks change.
private const val MAX_ENTITY_WALK = 100_000

private const val POT = "minecraft:decorated_pot"
private const val PLAYER_TYPE = "minecraft:player"

// The largest item form whose whole stack goes into a line's hover; a book of many written pages is many times this.
private const val WHOLE_HOVER_BYTES = 2048

// How many rows of a container's position `action:steal` reads for who put it down.
private const val PLACER_READ = 200

// Entity rows that are no entity's story: a player's death, a totem, the items a gone mob spilled.
private val NOT_A_STORY = setOf(EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED, EntityKind.DROPPED)

// How far a world-wide lookup of a player walks their index, past the rows a filter dropped, before it
// answers with what it found and says the read stopped.
internal const val GLOBAL_WALK = 4096

// How many rows of one holder a lookup steps over looking for the ones its filter keeps, before it answers with
// what it has and says the read stopped. A player's lookup reads a handful of holders, a box has BOX_STEPS.
private const val HOLDER_STEPS = 50_000

// How many positions and rows a radius lookup steps over in all before it answers with what it has and says the read stopped.
private const val BOX_STEPS = 250_000

// How many later rows of a place a world-wide lookup reads for a rollback that gave a row back, or for what
// fell out of a container broken there. A rollback further back than that behind a busy place goes unmarked.
private const val LATER_READ = 32

private const val DEEPER = 4

// One line of an answer, from either plane. `same` is what a run folds on; `amount` is what a folded line adds up (items, or
// one per block); `places` are drawn by the answer, as a lookup of one place says it once in its heading.
internal class Line(
    val timestamp: Long,
    val cause: Cause,
    val who: UUID?,
    val same: String,
    val amount: Int,
    val undone: Boolean,
    val event: EventRef?,
    val places: List<WorldBlock> = emptyList(),
    // The row it was drawn from, a LedgerEntry, BlockRow or EntityRow, for the API's rows.
    val source: Any? = null,
    // Of a block row: the item rows of the same change, which its hover tells rather than lines of their own (`withTwins`).
    val twins: MutableList<LedgerEntry> = ArrayList(),
    // Of a block row: `+` a block came, `-` one went, `~` it changed; what an item row of the change has to agree with.
    val sign: String? = null,
    // `hide`: the reader may not see coordinates, so a hover that would carry them says the token. `twins`: those of
    // every line of the run.
    val draw: (amount: Int, rows: Int, hide: Boolean, twins: List<LedgerEntry>) -> Component,
)

// A run of the same thing within this long of each other reads as one line: forty blocks of one wall are one act.
private const val FOLD_MILLIS = 60_000L

// A farm's hopper, dispenser or crafter repeats the same move every minute or two for hours: at a minute's gap each was a line of its own.
private const val MACHINE_FOLD_MILLIS = 3_600_000L
// Lazy: Action's constants read this file's sets, so building it while the file loads would meet Action half made.
private val MACHINE_CAUSES by lazy {
    Action.HOPPER.causes + Action.DISPENSER.causes + Cause.DISPENSER_EJECT + Cause.CRAFTER_CONSUME + Cause.CRAFTER_EMIT
}

internal class Folded(val first: Line, var rows: Int, var amount: Int, var oldest: Long) {
    val twins: MutableList<LedgerEntry> = ArrayList(first.twins)
}

internal fun folded(lines: List<Line>, all: Boolean): List<Folded> {
    val out = ArrayList<Folded>()
    for (line in lines) {
        val run = out.lastOrNull()
        if (!all && run != null && continues(run, line)) {
            run.rows++
            run.amount += line.amount
            run.oldest = line.timestamp
            run.twins += line.twins
        } else {
            out += Folded(line, 1, line.amount, line.timestamp)
        }
    }
    return out
}

private fun continues(run: Folded, line: Line): Boolean {
    val window = if (line.cause in MACHINE_CAUSES) MACHINE_FOLD_MILLIS else FOLD_MILLIS
    return run.first.same == line.same && run.first.undone == line.undone && run.oldest - line.timestamp <= window
}

/**
 * What a lookup found, before it is drawn: its lines, whether the read saw them all, its heading, a word aside.
 * `walkedOut`: a box's read of the players' index ran out of its steps, which a deeper read would too.
 * `reach`: the [LookupQuery.reach] the lines were read with, which the page is cut by.
 */
internal data class Found(
    val lines: List<Line>,
    val complete: Boolean,
    val where: Component,
    val note: String? = null,
    val horizon: Long = Long.MIN_VALUE,
    val walkedOut: Boolean = false,
    val reach: Int? = null,
)

private val EntityKind.sign: String
    get() = when (this) {
        EntityKind.CREATED -> "+"
        EntityKind.CHANGED, EntityKind.MOVED -> "~"
        else -> "-"
    }

internal fun refuse(reason: String): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, reason)

internal fun refuse(phrase: Phrase): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, phrase.en, phrase.ru)

/** What a refusal says in chat, in the language config.yml names; the API takes its message. */
internal fun PfauProtectException.chatText(): String = tr(message.orEmpty(), ru)

// A stored form or payload is kept byte for byte and may not read on a later game version: the line goes without the
// part that failed, and the reason is in the debug log.
private inline fun <T> attempt(what: String, block: () -> T): T? =
    runCatching(block).onFailure { Debug.log { "$what failed: $it" } }.getOrNull()

internal fun uuidOrNull(word: String): UUID? = if (word.length == 36) runCatching { UUID.fromString(word) }.getOrNull() else null

/** The runs of a page and whether there is a next one, of the lines `rolledback:` keeps. */
internal class Paged(val runs: List<Folded>, val more: Boolean)

internal fun shownOf(found: List<Line>, query: LookupQuery): List<Line> =
    (query.rolledBack?.let { wanted -> found.filter { it.undone == wanted } } ?: found).sortedByDescending { it.timestamp }

internal fun paged(found: List<Line>, query: LookupQuery): Paged {
    val matched = shownOf(found, query)
    val runs = folded(matched, query.all)
    // The read stops before the filter runs, so a cut-short page must say so even when few rows matched.
    val more = runs.size > query.limit * query.page || matched.size > query.wanted
    return Paged(runs.drop(query.limit * (query.page - 1)).take(query.limit), more)
}

internal class ChatRun(val first: ChatLine, var rows: Int, var damage: Float, var oldest: Long)

internal val CHAT_ACTIONS: Map<Action, (ChatLine) -> Boolean> = linkedMapOf(
    Action.PVP to { line -> line.kind.struck },
    Action.BOOK to { line -> line.kind == ChatKind.BOOK },
    Action.GLOBAL to { line -> line.kind == ChatKind.CHAT_GLOBAL },
    Action.LOCAL to { line -> line.kind == ChatKind.CHAT_LOCAL },
    Action.COREPROTECT to { line -> line.kind in COREPROTECT_KINDS },
)

private val COREPROTECT_KINDS = setOf(ChatKind.CP_CHAT, ChatKind.CP_COMMAND, ChatKind.CP_JOIN, ChatKind.CP_QUIT)

/** The groups of `action:` as /pp chat reads them: an action the chat log has nothing for makes its group never hold. */
internal fun chatActionsOf(query: LookupQuery): List<List<(ChatLine) -> Boolean>> =
    query.actions.map { group -> allOf(group).map { CHAT_ACTIONS[Action.of(it)] ?: { _: ChatLine -> false } } }

/**
 * What `/pp chat` keeps of the lines it reads. A hit is the victim's line as much as the attacker's: who hit Bob
 * is asked as `user:Bob`, and `user:A&B` is the fight between the two, whoever struck.
 */
internal fun chatFilter(query: LookupQuery, idOf: (String) -> UUID?): (ChatLine) -> Boolean {
    fun named(player: UUID?): (ChatLine) -> Boolean = { player != null && (player == it.player || player == it.hit?.victim) }
    val users = query.users.map { group -> allOf(group).map { named(idOf(it)) } }
    val texts = query.filter?.lowercase()?.let(::allOf)
    // `exclude:` takes players here, and the actions of CHAT_ACTIONS; any other action names nothing in the chat log,
    // as in `action:`, and a group holding one never holds. A player called `Hit` is still the player.
    val excluded = query.excluded.map { group ->
        allOf(group).map { word ->
            val player = idOf(word)
            when {
                player != null -> named(player)
                else -> CHAT_ACTIONS[Action.of(word)] ?: { _: ChatLine -> false }
            }
        }
    }
    val kinds = chatActionsOf(query)
    return { line ->
        (users.isEmpty() || users.any { group -> group.all { it(line) } }) &&
            (kinds.isEmpty() || kinds.any { group -> group.all { it(line) } }) &&
            (texts == null || line.text.lowercase().let { text -> texts.all { it in text } }) &&
            excluded.none { group -> group.all { it(line) } }
    }
}

/** The words of a `/pp chat` asking that have to be players: an action among `exclude:`'s may be one or not. */
internal fun chatPlayers(query: LookupQuery): List<String> = query.users + query.excluded.flatMap(::allOf).filter { Action.of(it) == null }

// Hit after hit by one player on another with one thing folds like a lookup's run; a hit back breaks it,
// keeping who answered whom in order.
internal fun chatRuns(lines: List<ChatLine>, all: Boolean): List<ChatRun> {
    val out = ArrayList<ChatRun>()
    for (line in lines) {
        val run = out.lastOrNull()
        val hit = line.hit
        // The run is drawn as its first hit, so one worked out and one seen do not share a line.
        val first = run?.first?.hit
        if (!all && hit != null && first != null && first.victim == hit.victim && first.confidence == hit.confidence && run.first.kind == line.kind &&
            run.first.player == line.player && run.first.text == line.text && run.oldest - line.timestamp <= FOLD_MILLIS
        ) {
            run.rows++
            run.damage += hit.damage
            run.oldest = line.timestamp
        } else {
            out += ChatRun(line, 1, hit?.damage ?: 0f, line.timestamp)
        }
    }
    return out
}

private const val MAX_CHAT_READ = 4096

/** The runs `/pp chat` read for a page and the ones before it; [cut] when the read stopped at its size, not the log's end. */
internal class ChatRead(val runs: List<ChatRun>, val cut: Boolean)

// A one-sided fight folds a whole read into a line or two, so the read goes on until the runs fill this page and start the
// next, or the log runs out; `wanted` reads past this page, which is how it knows there is a next one.
internal fun readChat(chat: ChatLog, query: LookupQuery, keeps: (ChatLine) -> Boolean): ChatRead {
    // The first read is held to the cap as well: a far page would otherwise read the whole log in one go.
    var reading = query.wanted.coerceIn(1, MAX_CHAT_READ)
    var read = chat.read(query.fromTs(), query.toTs(), reading, keeps)
    var runs = chatRuns(read, query.all)
    while (runs.size <= query.limit * query.page && read.size == reading && reading < MAX_CHAT_READ) {
        reading = minOf(reading * 4, MAX_CHAT_READ)
        read = chat.read(query.fromTs(), query.toTs(), reading, keeps)
        runs = chatRuns(read, query.all)
    }
    return ChatRead(runs, read.size == reading)
}

// An end a block's own item form moves between: the position it stands in, or nowhere.
internal fun Holder.selfOfBlock() = this is WorldBlock || this == Void

// How far apart the two planes may write one change: a break's drop comes in an event of its own, a placement's item
// leaves the hand in the recompute pass after it.
private const val TWIN_MILLIS = 2_000L

// The positions an item row is one half of a block change at, and whether the block came there: the block's own item
// form going or coming, at either end of a block moved, or the item a placement took out of the hand.
private fun anchorsOf(entry: LedgerEntry): List<Pair<WorldBlock, Boolean>> = listOf(entry.holder, entry.counterparty).mapNotNull { end ->
    val block = end as? WorldBlock ?: return@mapNotNull null
    val other = if (end == entry.holder) entry.counterparty else entry.holder
    if (!other.selfOfBlock() && entry.cause != Cause.BLOCK_PLACE) return@mapNotNull null
    block to if (end == entry.holder) entry.qty > 0 else entry.qty < 0
}

/** What of [twins] a hover, a count or the API tells: the block's own item form going or coming is the change itself. */
internal fun told(twins: List<LedgerEntry>): List<LedgerEntry> =
    twins.filterNot { it.holder.selfOfBlock() && it.counterparty.selfOfBlock() }.distinctBy { it.ref }

/**
 * [items] without the rows of a change a line of [planes] already shows (the block's own item form, and what the same
 * transaction dropped with no place of its own): they go into the block line's hover. Only a block row `rolledback:` leaves
 * on screen takes the rows: the two planes are marked apart.
 */
internal fun withTwins(items: List<Line>, planes: List<Line>, rolledBack: Boolean?): List<Line> {
    val blocks = planes.filter { it.source is BlockRow && (rolledBack == null || it.undone == rolledBack) }.groupBy { it.places.first() }
    // Per transaction, the block line of each position it changed. One transaction over a crater has many, and
    // a drop with no place of its own cannot be told to one of them.
    val homes = HashMap<Long, MutableMap<WorldBlock, Line>>()
    for (line in items) {
        val entry = line.source as? LedgerEntry ?: continue
        for ((at, came) in anchorsOf(entry)) {
            // A placement's item leaves the hand after the row; a break or a switch right after it is the nearer row and is not its.
            val placing = entry.cause == Cause.BLOCK_PLACE
            val block = blocks[at]?.filter { abs(it.timestamp - entry.timestamp) <= TWIN_MILLIS && (if (placing) it.sign == "+" else it.sign == "~" || (it.sign == "+") == came) }
                ?.minByOrNull { abs(it.timestamp - entry.timestamp) } ?: continue
            homes.getOrPut(entry.txId, ::HashMap).putIfAbsent(at, block)
        }
    }
    val spread = items.mapNotNull { line -> (line.source as? LedgerEntry)?.let { it.txId to line.places } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, places) -> places.flatten().toSet().size }
    return items.filterNot { line ->
        val entry = line.source as? LedgerEntry ?: return@filterNot false
        val here = homes[entry.txId] ?: return@filterNot false
        val block = anchorsOf(entry).firstNotNullOfOrNull { here[it.first] }
            ?: here.values.singleOrNull()?.takeIf { line.places.isEmpty() && spread.getValue(entry.txId) <= 1 } ?: return@filterNot false
        // The planes are marked apart: an item a rollback did not give back stays a line of its own rather than hide under a
        // struck-through block line. The block's own item form is the block row's change whatever its mark.
        val own = entry.holder.selfOfBlock() && entry.counterparty.selfOfBlock()
        if (!own && line.undone != block.undone) return@filterNot false
        block.twins += entry
        true
    }
}

// Where a movement went to or came from, without the slot: forty stacks out of one chest are one act.
private fun slotless(holder: Holder): String = when (holder) {
    is PlayerInv -> "inv ${holder.uuid}"
    is PlayerEquip -> "equip ${holder.uuid}"
    is PlayerEnder -> "ender ${holder.uuid}"
    is CreativeStash -> "stash ${holder.uuid}"
    is Container -> "box ${holder.world} ${holder.x} ${holder.y} ${holder.z}"
    is MenuSlot -> "menu ${holder.menuType}"
    is EntitySlot -> "entity ${holder.uuid}"
    is ItemEntityRef -> "ground"
    is Nested -> "nested ${holder.ownerId}"
    else -> holder.toString()
}

private fun sign(text: String) = Ui.text(text, when (text) {
    "-" -> Ui.LOST
    "+" -> Ui.GAINED
    else -> Ui.CHANGED
})

private fun times(n: Int): Component = if (n > 1) Ui.text(" ×$n", Ui.MUTED) else Component.empty()

private fun row(vararg parts: Component?): Component =
    Component.join(JoinConfiguration.separator(Component.text("  ")), parts.filterNotNull().filter { it != Component.empty() })

// A break debits the position and credits an item, but only the position end carries coordinates: the transaction joins
// the two at a point read per shown row (a copy of every drop in the position index would go stale).
internal fun wholeTransactions(ledger: RocksItemLog, entries: List<LedgerEntry>): List<LedgerEntry> {
    val shown = LinkedHashSet(entries)
    // An ordinary movement names both ends on the one row the position holds, so its other half would print it again
    // mirrored: only a posting no row on screen names is worth pulling in.
    val mirrors = entries.mapTo(HashSet()) { it.counterparty to it.holder }
    val asked = HashSet<Long>()
    for (entry in entries) {
        if (!asked.add(entry.txId)) continue
        // A break is a handful of postings about one position; an explosion is one transaction over a whole crater, and
        // pulling it in would answer a question about this position with thousands of rows about every other one.
        val whole = ledger.transactionEntries(entry, NEIGHBOURLY_TRANSACTION) ?: continue
        whole.filterNotTo(shown) { (it.holder to it.counterparty) in mirrors }
    }
    return shown.toList()
}

/**
 * Runs [task] off the region threads, where RocksDB may be read. A task that dies out there would leave
 * the sender staring at a command that answered nothing, so a failure is logged and told to them.
 */
fun Plugin.offThread(sender: CommandSender, logged: String, told: String, task: () -> Unit) {
    Bukkit.getAsyncScheduler().runNow(this) {
        try {
            Debug.request(task)
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, logged, failure)
            sender.say(told)
        }
    }
}

internal fun chunksAround(x: Int, z: Int, radius: Int): List<Pair<Int, Int>> =
    (((x - radius) shr 4)..((x + radius) shr 4)).flatMap { cx ->
        (((z - radius) shr 4)..((z + radius) shr 4)).map { cz -> cx to cz }
    }

// How wide a dialog draws a line, in GUI pixels: a lookup line seldom wraps at it, and it still fits a
// 1080p screen at GUI scale 4, which is 480 wide. The knob to turn if lines wrap or get cut.
private const val DIALOG_WIDTH = 460
private const val BUTTON_WIDTH = 100

// What the client keeps clear on each side of a dialog's text within its width.
private const val TEXT_PADDING = 4

/**
 * One page of an answer: a dialog for a player who reads in one (it stays up where chat would scroll the page away), else
 * line by line in chat between two rules. [back] and [forward] run the pages either side, null where there is none.
 */
internal fun showPage(
    sender: CommandSender,
    query: LookupQuery,
    title: Component,
    lines: List<Component>,
    notes: List<Component>,
    back: String?,
    forward: String?,
    place: Component? = null,
    more: Boolean = forward != null,
    legend: Boolean = false,
) {
    val paged = back != null || forward != null
    if (!query.dialog || sender !is Player) {
        // A rule above and below, so a page stands apart from the chat around it.
        val top =
            Component
                .text()
                .append(Ui.hover(RULE, "PfauProtect"))
                .append(Ui.text(" "))
                .append(title)
                .append(Ui.text(" "))
                .append(RULE)
        if (place != null) top.append(Ui.text(" ")).append(place)
        if (legend && sender is Player) {
            val legendHover = Ui.hover(Ui.text("[?]", Ui.WHO), *legendLines(query.hide, query.teleports, query.rollbacks))
            top.append(Ui.text(" ")).append(legendHover)
        }
        sender.sendMessage(top.build())
        lines.forEach(sender::sendMessage)
        notes.forEach(sender::sendMessage)
        sender.sendMessage(footer(query.page, back, forward, sender is Player, more))
        return
    }

    fun arrow(mark: String, to: Int, command: String?) = command?.let {
        val turn = DialogAction.staticAction(ClickEvent.runCommand(it))
        ActionButton.create(Ui.text(mark, Ui.WHO), Ui.text(tr("Page $to", "Стр. $to")), BUTTON_WIDTH, turn)
    }
    val arrows = listOfNotNull(arrow("«", query.page - 1, back), arrow("»", query.page + 1, forward))
    val close = ActionButton.create(Ui.text(tr("Close", "Закрыть")), null, BUTTON_WIDTH, null)
    val heading = Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(title)
    if (paged) heading.append(Ui.text(" · ${tr("page", "стр.")} ${query.page}", Ui.MUTED))
    // A window's title takes no click, so the place opens the body. One block rather than one per line: each block of a body
    // is set apart by a gap that would scroll the arrows out of sight. The body centres each line, so lines are padded to one width.
    val rows = TextWidth.aligned(listOfNotNull(place) + lines + notes, sender.locale(), DIALOG_WIDTH - TEXT_PADDING * 2)
    val body = DialogBody.plainMessage(Component.join(JoinConfiguration.newlines(), rows), DIALOG_WIDTH)
    val base = DialogBase.builder(heading.build()).body(listOf(body)).build()
    // Escape runs the exit button, so Close is the exit: a confirmation's pinned pair would turn the page on Escape.
    // A multi-action dialog needs a button besides its exit; a single page has nothing else to offer.
    val type =
        if (arrows.isEmpty()) {
            DialogType.notice(close)
        } else {
            DialogType.multiAction(arrows).exitAction(close).columns(arrows.size).build()
        }
    sender.showDialog(Dialog.create { it.empty().base(base).type(type) })
}

// A mark of its own after the line: a hover and a click on the whole line show only between its parts. In a window the rollback
// runs (a preview until /pp apply), in chat it is typed out. No button where the token cannot be made: coordinates would
// reach the chat log.
private fun undo(event: EventRef, dialog: Boolean, token: Boolean): Component? {
    val command = "/pp rollback ${event.text(token) ?: return null}"
    return Ui.hover(Ui.text("↶", Ui.MUTED), tr("Roll back this one event: a preview first", "Откатить это событие: сначала предпросмотр"))
        .decoration(TextDecoration.STRIKETHROUGH, false)
        .clickEvent(if (dialog) ClickEvent.runCommand(command) else ClickEvent.suggestCommand(command))
}

private val RULE = Ui.text("-----", Ui.FAINT)

// How to read a lookup line, for a player who was handed the inspector and nothing else: every part of it, in order.
private fun legendLines(hide: Boolean, teleports: Boolean, rollbacks: Boolean): Array<String> = listOf(
    tr("How to read a line:", "Как читать строку:"),
    tr("5m: how long ago (hover: the date)", "5мин: сколько времени прошло (наведи: дата)"),
    tr("Name: who did it", "Имя: кто это сделал"),
    tr("  Name? worked out, not seen", "  Имя? вычислено, не видели напрямую"),
    tr("  (Name) was only nearby", "  (Имя) был только рядом"),
    tr("  Name* a creeper went off at them", "  Имя* на нём взорвался крипер"),
    tr("+ added, - removed, ~ changed", "+ появилось, - убрано, ~ изменилось"),
    tr("then what was done and to what (hover: more)", "дальше что сделано и с чем (наведи: подробнее)"),
    tr("×5: that many times in a row", "×5: столько раз подряд"),
    tr("A code like K7QM-2XFA-…: the place, click copies it", "Код вида K7QM-2XFA-…: место, клик копирует его").takeIf { hide },
    tr("⌖: where it happened (click: teleport)", "⌖: где это было (клик: телепорт)").takeIf { teleports },
    tr("Struck through: already rolled back", "Зачёркнуто: уже откачено"),
    tr("↶: roll this one event back", "↶: откатить это событие").takeIf { rollbacks },
).filterNotNull().toTypedArray()

// The rule under a page, with the page in it, the arrows that go somewhere clickable, and the last page said to be the last (no
// count is kept: it would read every row). [more] is whether rows are left past this page, which a page with no next command can have.
private fun footer(page: Int, back: String?, forward: String?, player: Boolean, more: Boolean): Component {
    val last = if (more) "" else tr(", the last", ", последняя")
    val said = when {
        player && (back != null || forward != null) -> {
            fun arrow(mark: String, to: Int, command: String?) =
                if (command != null) Ui.button(mark, command, Ui.WHO, tr("Page $to", "Стр. $to")) else Ui.text(mark, Ui.FAINT)
            Component.text().append(arrow("«", page - 1, back)).append(Ui.text(" ${tr("page", "стр.")} $page$last ", Ui.MUTED))
                .append(arrow("»", page + 1, forward)).build()
        }
        forward != null -> Ui.text(tr("page $page · older rows: page:${page + 1}", "стр. $page · старые строки: page:${page + 1}"), Ui.MUTED)
        else -> Ui.text("${tr("page", "стр.")} $page$last", Ui.MUTED)
    }
    return Component.text().append(RULE).append(Ui.text(" ")).append(said).append(Ui.text(" ")).append(RULE).build()
}

internal fun offlineName(uuid: UUID): String? = Bukkit.getOfflinePlayer(uuid).name

class Lookups(
    private val plugin: Plugin,
    private val ledger: RocksItemLog,
    private val blocks: BlockLogs,
    private val codec: ItemFormCodec,
    idOfName: (String) -> UUID? = { name ->
        Bukkit.getPlayerExact(name)?.uniqueId ?: Bukkit.getOfflinePlayerIfCached(name)?.uniqueId
    },
    private val nameOf: (UUID) -> String? = ::offlineName,
) {
    // A player is named by their uuid as well, which is how the API's callers know them.
    // Only a uuid this server knows a player by, as a name has to be: a mistyped one must not read as "nothing recorded".
    private val idOf: (String) -> UUID? = { word -> uuidOrNull(word)?.takeIf { knownName(it) != null } ?: idOfName(word) }

    fun run(sender: CommandSender, target: LookupTarget, query: LookupQuery) {
        val asked = query.askedBy(sender)
        val kind = when {
            query.players.isNotEmpty() -> "player"
            query.global -> "user"
            query.event != null -> "event"
            query.radius != null -> "radius"
            else -> "position"
        }
        plugin.offThread(sender, "lookup at ${target.label} failed", Texts.lookupFailed) {
            Metrics.lookups.labelValues(kind).startTimer().use { report(sender, target, asked) }
        }
    }

    /** One entity's own story, for the inspector's click on it: its slots' rows and its rows in the chunks around where it stands. */
    fun entity(sender: CommandSender, entity: UUID, type: String, at: LookupTarget) {
        val short = entity.toString().take(8)
        val label = "$type $short"
        val query = LookupQuery(teleports = canTeleport(sender), hide = Places.hidden(sender), rollbacks = sender is Player && sender.hasPermission(ROLLBACK_PERMISSION))
        plugin.offThread(sender, "lookup of $label failed", Texts.lookupFailed) {
            val slots = ledger.holderPage(EntitySlot(entity, 0), 0, Long.MAX_VALUE, reverse = true, limit = MAX_FETCH)
            val items = entryLines(wholeTransactions(ledger, slots.entries))
            val log = blocks.get(at.world)
            // The chunk it stands in and the eight around it. A chunk walk that ran out of steps may have stopped
            // before this entity's rows, and says so rather than "nothing recorded".
            val reads = chunksAround(at.x, at.z, 16).mapNotNull { (cx, cz) ->
                log?.entitiesInChunk(cx, cz, 0, Long.MAX_VALUE, MAX_ENTITY_WALK) { _, _, _ -> true }
            }
            val rows = reads.flatMap { read -> read.rows.filter { it.uuid == entity } }
            val lines = items + markedEntities(rows).map { (row, back) -> lineOf(at.world, row, back) }
            val where = Component.text().append(Ui.entity(type)).append(Ui.text(" $short", Ui.MUTED)).build()
            // A world that records nothing says so, rather than that nothing was recorded or that the read stopped.
            if (log == null) sender.say(Texts.blockLogClosed)
            answer(sender, lines, slots.complete && reads.all { it.complete }, where, query, at, pages = false)
        }
    }

    internal fun report(sender: CommandSender, target: LookupTarget, query: LookupQuery) {
        Debug.log { "lookup by ${sender.name} at ${target.label}: $query, window ${query.fromTs()}..${query.toTs()}" }
        val found = try {
            find(target, query)
        } catch (refused: PfauProtectException) {
            return sender.say(refused.chatText())
        }
        if (found.note != null) sender.say(Texts.blockLogClosed)
        answer(sender, found.lines, found.complete, found.where, query.copy(reach = found.reach), target)
    }

    /** What a lookup finds, before it is drawn; a question it cannot answer throws [PfauProtectException]. */
    internal fun find(target: LookupTarget, query: LookupQuery): Found {
        if (query.players.isNotEmpty()) return findPlayers(query)
        if (!query.global) return deepened(target, query)
        val users = idsOf(query.users)
        val broken = brokenStates(ledger.registries, query)
        if (users.isEmpty() && broken == null) refuse(WORLD_WIDE)
        if (blocks.get(target.world) == null) refuse(Phrase(Texts.BLOCK_LOG_CLOSED_EN, Texts.blockLogClosed))
        return byUsers(listOf(target.world), query, users, Reach(broken = broken))
    }

    /**
     * A place or an area, read until its lines fill this page and start the next, or it read everything there is, ran out
     * of steps, or reached [MAX_FETCH]: a hopper under a chest folds dozens of rows into each line. The item and the block
     * reads stop each at its own depth, so the lines end where the first of them stopped ([Found.horizon]): below it one
     * plane's lines stood without the other's, and the next, deeper page gained lines that pushed its runs past the cut.
     *
     * ponytail: each pass reads again from the newest row with steps of its own, so an area whose page stays short
     * walks up to five times BOX_STEPS; a cursor kept between passes if that costs too much.
     */
    private fun deepened(target: LookupTarget, query: LookupQuery): Found {
        val users = idsOf(query.users)
        var asked = query
        while (true) {
            // A budget each: a busy item history that spends them all would leave the block log of the box unread.
            val itemSteps = Steps(BOX_STEPS)
            val blockSteps = Steps(BOX_STEPS)
            val found = findAt(target, asked, users, itemSteps, blockSteps).copy(reach = asked.reach)
            // Strictly newer, and newer by the reach of withTwins too: an item line just above where a read stopped may
            // belong to a block row just below it, which a deeper read takes it into, moving every run after it.
            val lines = found.lines.filter { it.timestamp > found.horizon + TWIN_MILLIS }
            val now = asked.reach ?: if (asked.all) 1 else GROUPED_READ
            val deeper = minOf(now * DEEPER, MAX_FETCH / (asked.limit * asked.page))
            val answer = when {
                // A count is of what the read saw; a read that stopped nowhere short saw everything. An area walk out of
                // steps says where only the plane read first stopped, and deeper it runs out the same.
                asked.count || found.horizon == Long.MIN_VALUE || itemSteps.ranOut || blockSteps.ranOut -> found
                folded(shownOf(lines, asked), asked.all).size > asked.limit * asked.page -> found.copy(lines = lines)
                // At the read's end the lines are left uncut, and the answer says it is not whole, as byUsers does.
                deeper <= now -> found.copy(complete = false)
                else -> null
            }
            if (answer != null) return answer
            asked = asked.copy(reach = deeper)
        }
    }

    private fun findAt(target: LookupTarget, query: LookupQuery, users: Set<UUID>, itemSteps: Steps, blockSteps: Steps): Found {
        val (page, readCut) = read(target, query, itemSteps)
        val (items, itemCut) = itemLines(page.entries, query)
        // The two planes are read apart and shown together: a position placed, blown up and flowed over has a row in each.
        val (changes, planesComplete, planeCut) = blockLines(target, query, blockSteps)
        val ranOut = itemSteps.ranOut || blockSteps.ranOut
        Debug.log {
            "  ${page.entries.size} postings (complete ${page.complete}), ${items.size} item and ${changes.size} block lines " +
                "(complete $planesComplete), steps ${itemSteps.used} and ${blockSteps.used} of $BOX_STEPS each" +
                if (ranOut) " (ran out)" else ""
        }
        val where = heading(target, query)
        val note = Texts.BLOCK_LOG_CLOSED_EN.takeIf { blocks.get(target.world) == null }
        val lines = withTwins(items, changes, query.rolledBack) + changes
        // A walk of everyone's history in the box runs out of steps on a busy base long before it reaches a grief weeks old;
        // the players' own index, cut to the box, reaches it. Only then: a player busy elsewhere has more index to step over.
        val short = query.count || folded(shownOf(lines, query), query.all).size <= query.limit * query.page
        val byIndex = users.isNotEmpty() && query.radius != null && note == null
        if (ranOut && short && byIndex) {
            Debug.log { "  the box walk ran out; reading ${query.users} by their own index, cut to the box" }
            val own = byUsers(listOf(target.world), query, users, Reach(box = target.box(query.radius)), where)
            return besideIndex(own, lines, where)
        }
        val complete = page.complete && planesComplete && !ranOut
        return Found(lines, complete, where, note, horizon = maxOf(readCut, itemCut, planeCut))
    }

    private fun heading(target: LookupTarget, query: LookupQuery): Component {
        val place = when {
            query.radius != null -> Ui.text(tr("radius ${query.radius} around", "радиус ${query.radius} вокруг"))
            target.block != null -> Ui.block(target.block)
            else -> Ui.text(tr("place", "место"))
        }
        if (query.radius != null || query.part != Part.CONTENTS) return place
        return Component.text().append(place).append(Ui.text(tr(", contents", ", содержимое"), Ui.MUTED)).build()
    }

    /**
     * The players' own index read of a box, [own], with the walk's [lines] beside it: the walk reads item rows naming a player only as
     * their actor, which no index of theirs holds. Rows of that kind past where the walk stopped are not read, so the answer is not whole.
     */
    private fun besideIndex(own: Found, lines: List<Line>, where: Component): Found {
        // A block line both found keeps what fell out of it in either: the index reads a place's drops only so deep.
        val mine = own.lines.associateBy(::rowOfLine)
        val shown = own.lines.flatMapTo(HashSet<Any>()) { line -> line.twins.map(::moveOf) + rowOfLine(line) }
        // A line only the walk found keeps only what the index's answer does not already show, as a line or in a hover.
        val added = lines.filter { line ->
            val same = mine[rowOfLine(line)]
            if (same == null && !shown.add(rowOfLine(line))) return@filter false
            val fresh = line.twins.filter { shown.add(moveOf(it)) }
            if (same != null) {
                same.twins += fresh
                return@filter false
            }
            line.twins.retainAll(fresh.toSet())
            true
        }
        return Found(own.lines + added, false, where)
    }

    // Which stored row a line was drawn from, the same however many reads met it; a row's payload is an array, which
    // equals no other read's copy.
    private fun rowOfLine(line: Line): Any = when (val row = line.source) {
        is LedgerEntry -> moveOf(row)
        is BlockRow -> listOf(0, row.x, row.y, row.z, row.timestamp, row.eventId, row.ordinal)
        is EntityRow -> listOf(1, row.x, row.y, row.z, row.timestamp, row.eventId, row.ordinal)
        else -> line
    }

    // A movement, whichever of its two postings a read met: the place reads one end, the player's slots the other.
    private fun moveOf(entry: LedgerEntry): Any = listOf(entry.txId, setOf(entry.holder, entry.counterparty), entry.itemFormId, abs(entry.qty))

    /** What the named players did in every world whose log is open, as [findEverywhere] reads one. */
    internal fun findAllWorlds(query: LookupQuery): Found {
        val users = idsOf(query.users)
        val broken = brokenStates(ledger.registries, query)
        if (users.isEmpty() && broken == null) refuse(WORLD_WIDE)
        // A world closed between the list and its read is a world not read, which a whole answer cannot claim.
        return byUsers(blocks.worlds.toList(), query, users, Reach(broken = broken))
    }

    /**
     * What the named players did in [worlds], read until the page is whole: every source stops at its own depth, so the lines end
     * where the first of them stopped and the read goes deeper, as [readChat] does.
     */
    private fun byUsers(
        worlds: List<UUID>,
        query: LookupQuery,
        users: Set<UUID>,
        reach: Reach = Reach(),
        heading: Component = headingOf(query),
    ): Found {
        val cap = reach.cap
        var depth = reach.firstDepth(query)
        while (true) {
            val found = worlds.mapNotNull { findEverywhere(it, query, users, depth, reach) }
            val all = found.flatMap { it.lines }.distinctBy { line -> (line.source as? LedgerEntry)?.ref ?: line }
            val read = found.isNotEmpty() && found.size == worlds.size && found.all { it.complete }
            val horizon = found.maxOfOrNull { it.horizon } ?: Long.MIN_VALUE
            if (horizon == Long.MIN_VALUE) return Found(all, read, heading)
            // Strictly newer: the rows of the very millisecond a read stopped in may be only partly read.
            val lines = all.filter { it.timestamp > horizon }
            if (!query.count && folded(shownOf(lines, query), query.all).size > query.limit * query.page) return Found(lines, read, heading)
            // A count is of what the read saw; at the walk's end the lines are left uncut and the answer says it is not whole.
            // An index walk that ran out of its steps runs out at the same row deeper down.
            if (query.count || depth >= cap || found.any { it.walkedOut }) return Found(all, false, heading)
            depth = minOf(depth * 4, cap)
        }
    }

    /**
     * Everything the named players did in this world, newest first: their own block and entity rows by the index ([depth] of them),
     * the containers they traded with by their own slots; the rest of a place's history only for what a rollback gave back. Item rows
     * with no position show in every world's answer. [Found.horizon] is the newest row at which a read stopped short. With a [box],
     * only what happened inside it.
     */
    private fun findEverywhere(world: UUID, query: LookupQuery, users: Set<UUID>, depth: Int, reach: Reach): Found? {
        val log = blocks.get(world) ?: return null
        val box = reach.box
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        val keeps = rowFilter(query)
        fun inBox(at: WorldBlock?) = box == null || at != null && at.world == world && box.holds(at.x, at.y, at.z)
        // One past the depth, which tells a read that stopped short from one that came to exactly that many rows.
        // Stepping over the rows outside a box costs a key each, and a player busy elsewhere has many of them.
        val walk = if (box == null) GLOBAL_WALK else BOX_STEPS
        // Breaks of named blocks are read by the block, the players told apart in its index: a miner's own index is
        // mostly stone. Their item rows are left unread, as no break is one.
        val own = reach.broken?.let { states -> listOf(log.broken.rows(states, users, fromTs..toTs, depth + 1, keeps::keeps)) }
            ?: users.map { log.byActor(it, fromTs, toTs, depth + 1, walk, keeps::keeps, box, keeps::keeps) }
        val traders = if (reach.broken != null) emptySet() else users
        // What they put in or took out names them on their own slots; what fell out of a container they broke names them only
        // as its actor, so the places of their rows are read too. Drops, pickups and eating have no position, so they are
        // kept when they left a player's own slots, as CoreProtect shows them; a click between two of their own slots is not.
        fun own(holder: Holder) = (holder as? PlayerHolder)?.uuid ?: (holder as? EntitySlot)?.uuid?.takeIf { it in users }
        // The item reads go deeper with the block read, or a long folded run of item rows would hold the cut still.
        val itemDepth = maxOf(query.fetch, depth)
        val slots = traders.flatMap { ownHolders(it) }.map { holder ->
            holderRows(listOf(holder), fromTs, toTs, query, itemDepth) { inBox(it.spot ?: it.counterparty.block) }
        }
        // A throw straight out of somebody's container touches none of their slots and names them only as its actor.
        // This world's only, as the read goes: another world's throws would use the read up.
        val thrown = traders.map { user ->
            ledger.actorPage(user, fromTs, toTs, itemDepth, { at -> (at.spot ?: at.holder.block).let { it?.world == world && inBox(it) } && keeps.keeps(at) }, HOLDER_STEPS)
        }
        // A read that stopped short having kept nothing says nothing of where it stopped; its `complete` tells that.
        fun stoppedAt(times: List<Long>, short: Boolean) = if (short) times.minOrNull() ?: Long.MIN_VALUE else Long.MIN_VALUE
        val horizon = maxOf(
            own.maxOfOrNull { read ->
                val short = read.cut || read.blocks.size + read.entities.size > depth || !read.complete
                stoppedAt(read.blocks.map { it.timestamp } + read.entities.map { it.timestamp }, short)
            } ?: Long.MIN_VALUE,
            (slots + thrown).maxOfOrNull { page -> stoppedAt(page.entries.map { it.timestamp }, !page.complete) } ?: Long.MIN_VALUE,
        )
        // Uncut here: a count and an answer at the walk's end show every row read, and byUsers cuts the page.
        val rows = own.flatMap { it.blocks }
        // A death is filed under its killer and its victim, so `u:A&B` reads the one row from both indexes.
        val entities = own.flatMap { it.entities }.distinctBy { listOf(it.x, it.y, it.z, it.timestamp, it.eventId, it.ordinal) }
        // Each place once, from the oldest of their rows there, for every row read rather than the page's: a line
        // an earlier page had and a later read left out shifts every run after it, and the page cut with them.
        fun <T> placesOf(found: List<T>, at: (T) -> Triple<Int, Int, Int>, ts: (T) -> Long, of: (T) -> Boolean = { true }) =
            found.filter(of).groupBy(at).mapValues { (_, here) -> here.minOf(ts) }
        // A rollback row names whoever ran it, so the index of the one rolled back never leads to it; and one run after the
        // window's end has put the row back all the same. A pinned page reads no rollback past its moment, or the marks would move.
        val later = if (query.hasUntil) query.asOf?.minus(1) ?: Long.MAX_VALUE else toTs
        val undoes = undoesAt(log, placesOf(rows, { Triple(it.x, it.y, it.z) }, { it.timestamp }), later)
        val (entityUndoes, undoesComplete) = entityUndoesAt(log, placesOf(entities, { Triple(it.x, it.y, it.z) }, { it.timestamp }), later)
        val traded = (slots.flatMap { it.entries } + thrown.flatMap { it.entries }).filter {
            // A drop or pickup from this version on says where it happened; the world decides, as for a block.
            val at = it.spot ?: it.counterparty.block
            if (at != null) at.world == world && inBox(at) else box == null && own(it.counterparty).let { mine -> mine == null || mine != own(it.holder) }
        }
        // A block put down drops nothing, so only the places they changed otherwise are read for what fell out.
        // A read of breaks asks for breaks alone, and the filter below drops every item row it would find.
        val broken = placesOf(rows, { Triple(it.x, it.y, it.z) }, { it.timestamp }) {
            it.cause != Cause.BLK_PLAYER_PLACE && it.cause != Cause.BLK_CREATIVE_PLACE
        }
        val dropped = broken.takeUnless { reach.broken != null }.orEmpty().flatMap { (at, ts) ->
            holdersAt(world, at.first, at.second, at.third).flatMap { ledger.holderPage(it, ts, toTs, reverse = true, limit = LATER_READ).entries }
        }
        // The item rows are cut to the depth as well, and where that cut falls is one more place a read stopped.
        val kept = filter((traded + dropped).distinctBy { it.ref }, query).sortedByDescending { it.timestamp }
        val items = if (query.count) kept else kept.take(depth)
        val planes = planeLines(world, rows, entities, keeps, undoes, entityUndoes)
        val lines = withTwins(entryLines(wholeTransactions(ledger, items)), planes, query.rolledBack) + planes
        val complete = own.all { it.complete } && slots.all { it.complete } && thrown.all { it.complete } && undoesComplete
        return Found(
            lines, complete, Ui.text(""), horizon = maxOf(horizon, stoppedAt(items.map { it.timestamp }, items.size < kept.size)),
            walkedOut = (box != null || reach.broken != null) && own.any { !it.complete },
        )
    }

    // The rollback rows at each place from the moment given to [toTs]: they mark the rows there, and are not shown.
    // ponytail: the newest LATER_READ rows of the place only; a rollback behind more changes than that leaves no
    // mark, and a read for rollback rows alone would walk a clock's whole history.
    private fun undoesAt(log: BlockLog, places: Map<Triple<Int, Int, Int>, Long>, toTs: Long): List<BlockRow> = places.flatMap { (at, ts) ->
        log.at(at.first, at.second, at.third, ts, toTs, limit = LATER_READ, reverse = true).filter { it.cause == Cause.ROLLBACK }
    }

    // The same for entities, and whether every place was read to its end: a mark missed behind the walk's cap is
    // an answer that cannot say no rollback came.
    private fun entityUndoesAt(log: BlockLog, places: Map<Triple<Int, Int, Int>, Long>, toTs: Long): Pair<List<EntityRow>, Boolean> {
        val reads = places.map { (at, ts) -> log.entitiesAt(at.first, at.second, at.third, ts, toTs, MAX_ENTITY_WALK) }
        return reads.flatMap { read -> read.rows.filter { it.cause == Cause.ROLLBACK } } to reads.all { it.complete }
    }

    /** What went through a player's own hands (inventory, equipment, cursor, ender chest, crafting grid), which has no position. */
    private fun findPlayers(query: LookupQuery): Found {
        // Answering anyway would read as narrowed to the area while nothing was narrowed.
        if (query.radius != null) {
            refuse(
                Phrase(
                    "player: reads what went through a player's hands, which has no position; drop the radius.",
                    "player: читает то, что прошло через руки игрока, а у этого нет места; уберите радиус.",
                ),
            )
        }
        val players = idsOf(query.players)
        requireKnown(query.users)
        val holders = players.flatMap { ownHolders(it) }
        val page = holderRows(holders, query.fromTs(), query.toTs(), query)
        // `p:A&B` is what went between the two of them, the one's slots at one end and the other's at the other.
        // The crafting grid is booked to its player as their entity slot.
        fun owner(holder: Holder) = playerOf(holder) ?: (holder as? EntitySlot)?.uuid
        val groups = groupsOf(query.players)
        val between = page.entries.filter { entry ->
            groups.any { group -> group.all { it == owner(entry.holder) || it == owner(entry.counterparty) } }
        }
        // Their deaths are no slot's business: each world's log files them under the victim.
        val keeps = rowFilter(query)
        // Walking a player's whole index per world for `a:pickup` would find nothing and could only mark the
        // answer cut short. A kill is filed under its culprit's cause, an explosion or a fire too, so any cause
        // of the entity or block plane may name a death; `a:-entity` names deaths by kind with no cause.
        val wantsDeaths = query.causes?.any { it in ENTITY_PLANE_CAUSES || it in BLOCK_CAUSES } ?: true ||
            query.kinds.any { it == EntityKind.PLAYER_DIED || it == EntityKind.TOTEM_POPPED }
        val died = { victim: UUID, row: EntityRow ->
            (row.kind == EntityKind.PLAYER_DIED || row.kind == EntityKind.TOTEM_POPPED) && row.uuid == victim && keeps.keeps(row)
        }
        val (deaths, walked) = if (wantsDeaths) {
            deathsOf(players, query, died) { world, rows -> planeLines(world, emptyList(), rows, keeps) }
        } else {
            emptyList<Line>() to true
        }
        val complete = page.complete && walked
        val items = itemLines(between, query).first + deaths
        val who = query.players.joinToString(", ")
        return Found(items, complete, Ui.text(tr("what $who carried", "вещи $who")))
    }

    internal fun resolveAll(sender: CommandSender, names: List<String>): Set<UUID>? = try {
        idsOf(names)
    } catch (refused: PfauProtectException) {
        sender.say(refused.chatText())
        null
    }

    /** Throws the refusal for an unknown name, as [idsOf] does, where the ids themselves are not needed. */
    internal fun requireKnown(names: List<String>) {
        idsOf(names)
    }

    // Every name has to be known: dropping the one that was misspelt would answer about the rest as
    // if it were the whole question.
    internal fun idsOf(names: List<String>): Set<UUID> {
        val named = names.flatMap(::allOf).associateWith { idOf(it) }
        val unknown = named.filterValues { it == null }.keys
        if (unknown.isNotEmpty()) {
            val listed = unknown.joinToString(", ")
            refuse(Phrase("Unknown player: $listed", "Неизвестный игрок: $listed"))
        }
        return named.values.filterNotNull().toSet()
    }

    // A read for a page is several times the page, and pulling in each row's other half is a read of its own, so only the rows
    // the page can reach get theirs: one past it, which is how it knows there is a next one. A count is of everything read.
    // Second is the time of the oldest row taken when that cut left rows out, Long.MIN_VALUE when it took them all.
    private fun itemLines(entries: List<LedgerEntry>, query: LookupQuery): Pair<List<Line>, Long> {
        val kept = filter(entries, query)
        val reachable = if (query.count) kept else kept.sortedByDescending { it.timestamp }.take(query.wanted + 1)
        val cut = if (reachable.size < kept.size) reachable.last().timestamp else Long.MIN_VALUE
        return entryLines(wholeTransactions(ledger, reachable)) to cut
    }

    // A slot posting names its player as a holder rather than as its actor.
    private fun whoOf(entry: LedgerEntry): UUID? = entry.actor ?: playerOf(entry.holder) ?: playerOf(entry.counterparty)

    // Item rows marked when a rollback has since given them back.
    private fun entryLines(entries: List<LedgerEntry>): List<Line> {
        val given = ledger.compensated(entries.map { it.ref }).keys
        return entries.map { entry ->
            val who = whoOf(entry)
            val same = "i ${entry.cause} $who ${entry.itemFormId} ${entry.qty > 0} ${slotless(entry.holder)} ${slotless(entry.counterparty)}"
            val places = listOfNotNull(entry.holder.block, entry.counterparty.block, entry.spot)
            val undone = entry.ref in given
            Line(entry.timestamp, entry.cause, who, same, abs(entry.qty), undone, null, places, entry) { amount, rows, hide, _ ->
                draw(entry, who, amount, hide, folded = rows > 1)
            }
        }
    }

    private fun lineOf(world: UUID, row: BlockRow, back: Boolean): Line {
        val change = blockChange(row)
        val same = "b ${row.cause} ${row.actor} ${row.confidence} ${change.sign} ${change.from} ${change.to}"
        val twins = ArrayList<LedgerEntry>()
        return Line(row.timestamp, row.cause, row.actor, same, 1, back, EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world), listOf(WorldBlock(world, row.x, row.y, row.z)), row, twins, change.sign) { _, rows, _, run ->
            draw(row, change, rows, run)
        }
    }

    private fun lineOf(world: UUID, row: EntityRow, back: Boolean): Line {
        val same = "e ${row.cause} ${row.actor} ${row.confidence} ${row.kind} ${row.type}"
        return Line(row.timestamp, row.cause, row.actor, same, 1, back, EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world), listOf(WorldBlock(world, row.x, row.y, row.z)), row) { _, rows, _, _ ->
            val line = draw(row, rows)
            storyButton(world, row, rows)?.let { line.append(Component.text("  ")).append(it) } ?: line
        }
    }

    // A mob's whole story is told in many places: bred in one pen, led off to another, killed in a third. The place goes as a token
    // whoever reads: a click lands in the chat log, which hidden readers see too.
    private fun storyButton(world: UUID, row: EntityRow, rows: Int): Component? {
        val place = Places.text(world, row.x, row.y, row.z)
        if (rows > 1 || row.kind in NOT_A_STORY || place == UNKNOWN_PLACE) return null
        val hint = tr("Everything about this entity nearby", "Всё об этой сущности поблизости")
        return Ui.button(tr("[history]", "[история]"), "/pp entity ${row.uuid} $place ${row.type}", Ui.MUTED, hint)
    }

    private fun answer(
        sender: CommandSender,
        found: List<Line>,
        complete: Boolean,
        where: Component,
        query: LookupQuery,
        target: LookupTarget,
        pages: Boolean = true,
    ) {
        // A page about a place gives its coordinates in the heading, apart; an entity's story, where it stands now. A
        // world-wide read only names its world, and a player's hands are read in every world and name none.
        val place = if (query.global || query.players.isNotEmpty()) {
            null
        } else {
            Ui.coordinates(target.world, target.x, target.y, target.z, query.teleports, query.hide)
        }
        val title = if (place != null || query.players.isNotEmpty()) {
            where
        } else {
            where.append(Ui.text(" · ${Ui.worldName(target.world)}", Ui.MUTED))
        }
        val placed = place?.let { title.append(Ui.text(" ")).append(it) } ?: title
        if (query.count) {
            val kept = query.rolledBack?.let { wanted -> found.filter { it.undone == wanted } } ?: found
            // An item row a block line took into its hover is still a row of its own to count.
            val counted = kept.map { it.cause to it.who } + kept.flatMap { line -> told(line.twins).map { it.cause to whoOf(it) } }
            return summary(sender, counted, complete, placed)
        }
        val page = paged(found, query)
        val lines = page.runs
        // Only one place reads as deep as its page asks, so only there does a larger limit: help. A radius and a player's history
        // stop at a budget of steps no limit: raises; a smaller radius, a narrower time: or user: leaves them less to step over.
        val wider = minOf(query.limit * 4, MAX_LIMIT)
        val deeper = query.radius == null && !query.global && query.players.isEmpty() && wider > query.limit
        val stopped = tr(
            "the read stopped before the whole history was seen",
            "чтение остановилось раньше, чем увидело всю историю",
        ) + when {
            // An entity's own story takes no words to read it deeper by.
            !pages -> ""
            deeper -> tr("; ask for more with limit:$wider", "; запроси больше через limit:$wider")
            query.radius != null -> tr("; narrow the radius, time: or user:", "; сузь радиус, time: или user:")
            else -> tr("; narrow it with time:", "; сузь его через time:")
        }
        if (lines.isEmpty()) {
            val why = if (complete) {
                tr("nothing recorded", "ничего не записано")
            } else {
                tr("nothing matched, but ", "ничего не найдено, но ") + stopped
            }
            sender.sendMessage(
                Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(placed).append(Ui.text(" – $why", Ui.MUTED)).build(),
            )
            return
        }
        // Every line of a lookup of one place happened there, which the heading already says; a line's own mark is
        // left only where it happened somewhere else, as the other end of a movement can.
        val here = WorldBlock(target.world, target.x, target.y, target.z).takeIf { place != null && (query.radius ?: 0) == 0 }

        fun pinned(event: EventRef) = query.hide || query.atWorld != null || event.elsewhere(target.world)
        val drawn = lines.map { run ->
            val line = run.first
            var out = line.draw(run.amount, run.rows, query.hide, run.twins)
            val event = line.event?.takeIf { run.rows == 1 }
            // Struck through for the eye, said in words for the console, which cannot see the line drawn.
            val back = if (line.undone) arrayOf(tr("rolled back", "откачено")) else emptyArray()
            if (line.undone) {
                out = if (sender is Player) out.decorate(TextDecoration.STRIKETHROUGH) else out.append(Ui.text("  (${back[0]})", Ui.FAINT))
            }
            out = when {
                run.rows > 1 -> Ui.hover(out, *back, tr("${run.rows} in a row; #all shows each", "${run.rows} подряд; #all покажет каждое"))
                line.undone && sender is Player -> Ui.hover(out, *back)
                else -> out
            }
            // A player who may roll back clicks a single event's ↶; the console cannot click and is given the event to type. A
            // player who may not gets neither. A folded line is many events and has no one to give.
            val mark = when {
                event == null -> null
                // A command typed from here must keep the world a token pinned, even for a reader of coordinates, and
                // with the setting on carry a token for every reader: the click is logged in chat.
                query.rollbacks -> undo(event, query.dialog, Settings.hideCoordinates || pinned(event))
                sender !is Player -> event.text(pinned(event))?.let { Ui.text(it, Ui.FAINT) }
                else -> null
            }
            if (mark != null) out = out.append(Ui.text("  ")).append(mark)
            // First on the line, where it is found in the same place on every line and a wrap cannot leave it alone
            // on a line of its own; and outside the strike and the hover, which are the row's.
            val spot = line.places.firstOrNull { it != here }?.let { Ui.place(it.world, it.x, it.y, it.z, query.teleports, query.hide) }
            val start = Component.text().append(Ui.text(" "))
            if (spot != null) start.append(spot).append(Ui.text(" "))
            start.append(out).build()
        }
        val more = page.more
        val notes = when {
            // An entity's own story has no command to ask for its next page by; it can only say there is more.
            !pages -> if (more || !complete) {
                listOf(Ui.text(tr("  … older rows are cut off", "  … старые строки обрезаны"), Ui.MUTED))
            } else {
                emptyList()
            }
            // The next page starts past every row matched so far and would be empty: only a narrower or a
            // bigger read sees what the cut hid.
            !more && !complete -> listOf(Ui.text("  … $stopped", Ui.MUTED))
            else -> emptyList()
        }
        showPage(
            sender, query, title, drawn, notes,
            back = query.pageCommand(target, query.page - 1)?.takeIf { pages && query.page > 1 },
            forward = query.pageCommand(target, query.page + 1)?.takeIf { pages && more },
            place = place,
            more = more || !complete,
            legend = true,
        )
    }

    // How many rows of each cause and player, the most first: where a griefer was busiest, before the rows.
    private fun summary(sender: CommandSender, found: List<Pair<Cause, UUID?>>, complete: Boolean, where: Component) {
        if (found.isEmpty()) {
            // A read cut short may have stopped before the rows asked for; "nothing" would clear whoever they name.
            val why = if (complete) tr("nothing recorded", "ничего не записано")
            else tr("nothing matched, but the read stopped early", "ничего не найдено, но чтение остановилось раньше")
            sender.sendMessage(Component.text().append(where).append(Ui.text(" – $why", Ui.MUTED)).build())
            return
        }
        sender.sendMessage(Component.text().append(Ui.text(tr("Count of ${found.size} rows: ", "Сводка, строк ${found.size}: "), Ui.FAINT)).append(where).build())
        for ((key, n) in found.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }) {
            sender.sendMessage(row(Ui.text("  $n", Ui.MUTED), Ui.hover(verb(key.first), key.first.name.lowercase()), who(key.second, Confidence.FACT)))
        }
        if (!complete) sender.sendMessage(Ui.text(tr("  … the read stopped early; these are counts of what it saw", "  … чтение остановилось раньше; это сводка прочитанного"), Ui.MUTED))
    }

    /**
     * Block and entity plane lines, and whether the read saw all of its rows; third, the time of the oldest row read when it stopped
     * short, Long.MIN_VALUE when it did not. Empty when the world's log is not open, which report() tells the reader.
     */
    private fun blockLines(target: LookupTarget, query: LookupQuery, steps: Steps): Triple<List<Line>, Boolean, Long> {
        val log = blocks.get(target.world) ?: return Triple(emptyList(), true, Long.MIN_VALUE)
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        val radius = query.radius
        // What a container holds is the item plane alone; the block and entity planes are about the block.
        if (radius == null && query.part == Part.CONTENTS) return Triple(emptyList(), true, Long.MIN_VALUE)
        val keeps = rowFilter(query)
        val rows: List<BlockRow>
        val entities: List<EntityRow>
        var complete = true
        var cut = Long.MIN_VALUE
        if (radius == null) {
            // One row past the read, which is how it knows whether it saw them all.
            val read = log.at(target.x, target.y, target.z, fromTs, toTs, limit = query.fetch + 1, reverse = true)
            rows = read.take(query.fetch)
            val window = log.entitiesAt(target.x, target.y, target.z, fromTs, toTs, MAX_ENTITY_WALK)
            entities = window.rows
            complete = read.size <= query.fetch && window.complete
            // The entity walk goes in key order, not newest first, so only the block read's stop is a time.
            if (read.size > query.fetch) cut = rows.minOf { it.timestamp }
        } else {
            val found = log.newestInBox(target.box(radius), fromTs, toTs, boxWanted(query), steps, keeps::keeps, keeps::keeps)
            rows = found.blocks
            entities = found.entities
            complete = found.complete
            if (!complete) cut = (found.blocks.map { it.timestamp } + found.entities.map { it.timestamp }).minOrNull() ?: Long.MIN_VALUE
        }
        // A window that ends in the past still has to say what a rollback after it put back: each place is
        // read on from the window's end, for its rollback rows alone.
        fun after(places: List<Triple<Int, Int, Int>>) = if (!query.hasUntil || toTs == Long.MAX_VALUE) emptyMap() else places.associateWith { toTs + 1 }
        val until = query.asOf?.minus(1) ?: Long.MAX_VALUE
        val later = undoesAt(log, after(rows.map { Triple(it.x, it.y, it.z) }), until)
        val (laterEntities, laterComplete) = entityUndoesAt(log, after(entities.map { Triple(it.x, it.y, it.z) }), until)
        // Not cut to the page: runs fold only afterwards, and a cut before them shifts every later page.
        return Triple(planeLines(target.world, rows, entities, keeps, later, laterEntities), complete && laterComplete, cut)
    }

    // [laterRows] and [laterEntities] are rollback rows read only for the marks they leave.
    private fun planeLines(
        world: UUID,
        rows: List<BlockRow>,
        entities: List<EntityRow>,
        keeps: RowFilter,
        laterRows: List<BlockRow> = emptyList(),
        laterEntities: List<EntityRow> = emptyList(),
    ): List<Line> =
        marked(rows, laterRows).filter { keeps.keeps(it.first) }.map { (row, back) -> lineOf(world, row, back) } +
            markedEntities(entities, laterEntities).filter { keeps.keeps(it.first) }.map { (row, back) -> lineOf(world, row, back) }

    /**
     * Each row with a mark when a rollback since put back what it took, as a rollback puts it (a leaf counts its distance anew, a
     * signal is off). Read among the rows at hand and [later], and before the filter, which under action: would drop the rollback rows.
     */
    private fun marked(rows: List<BlockRow>, later: List<BlockRow> = emptyList()): List<Pair<BlockRow, Boolean>> {
        val rollbacks = (rows + later).filter { it.cause == Cause.ROLLBACK }.groupBy { it.spot }
        return rows.map { row ->
            val undone = row.cause != Cause.ROLLBACK && rollbacks[row.spot].orEmpty().any {
                it.timestamp >= row.timestamp && (it.stateAfter == row.stateBefore || stateOf(ledger, it.stateAfter) == quiet(stateOf(ledger, row.stateBefore)))
            }
            row to undone
        }
    }

    private fun markedEntities(rows: List<EntityRow>, later: List<EntityRow> = emptyList()): List<Pair<EntityRow, Boolean>> {
        val rollbacks = (rows + later).filter { it.cause == Cause.ROLLBACK }.groupBy { it.uuid }
        return rows.map { row ->
            val undone = row.cause != Cause.ROLLBACK && rollbacks[row.uuid].orEmpty().any { it.timestamp >= row.timestamp }
            row to undone
        }
    }

    // With the newest time at which one of the reads stopped short of the rest, Long.MIN_VALUE when none did.
    private fun read(target: LookupTarget, query: LookupQuery, steps: Steps): Pair<EntryPage, Long> {
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        val radius = query.radius
        if (radius == null) {
            val holders = holdersAt(target.world, target.x, target.y, target.z, query.part) +
                listOfNotNull(target.twin?.takeIf { query.part != Part.BLOCK }?.let { Container(it.world, it.x, it.y, it.z, 0) })
            // Each holder apart: each stops at its own depth.
            val pages = holders.map { holderRows(listOf(it), fromTs, toTs, query) }
            return EntryPage(pages.flatMap { it.entries }, pages.all { it.complete }) to (pages.maxOfOrNull(::stoppedAt) ?: Long.MIN_VALUE)
        }
        val keeps = rowFilter(query)
        val page = ledger.boxPage(target.world, target.box(radius), fromTs, toTs, boxWanted(query), steps, keeps::keeps)
        return page to stoppedAt(page)
    }

    // Where a read that stopped short stopped. One that kept nothing says nothing of where; its `complete` tells that.
    private fun stoppedAt(page: EntryPage) =
        if (page.complete) Long.MIN_VALUE else page.entries.minOfOrNull { it.timestamp } ?: Long.MIN_VALUE

    // The rows a radius reads, kept by the filter: one past the page, which is how it knows there is a next
    // one; a count is of everything the read reaches.
    private fun boxWanted(query: LookupQuery) = if (query.count) query.fetch else query.wanted + 1

    private fun holdersAt(world: UUID, x: Int, y: Int, z: Int, part: Part = Part.ALL): List<Holder> = listOfNotNull(
        Container(world, x, y, z, 0).takeIf { part != Part.BLOCK },
        WorldBlock(world, x, y, z).takeIf { part != Part.CONTENTS },
    )

    private fun holderRows(
        holders: List<Holder>,
        fromTs: Long,
        toTs: Long,
        query: LookupQuery,
        limit: Int = query.fetch,
        also: (LedgerEntry) -> Boolean = { true },
    ): EntryPage {
        val keeps = rowFilter(query)
        val pages = holders.map { ledger.holderPage(it, fromTs, toTs, reverse = true, limit = limit, keep = { entry -> keeps.keeps(entry) && also(entry) }, steps = HOLDER_STEPS) }
        return EntryPage(pages.flatMap { it.entries }, pages.all { it.complete })
    }

    private fun filter(entries: List<LedgerEntry>, query: LookupQuery): List<LedgerEntry> {
        val keeps = rowFilter(query)
        // `steal` is one element of the list like any other: a row another element takes stays, stolen or not.
        // It takes withdrawals only, so any other row `keeps` let through came from another element.
        val rest = if (query.steal) withoutSteal(query)?.let(::rowFilter) else null
        val placers = HashMap<Container, Placements>()
        return entries.filter {
            keeps.keeps(it) && (!query.steal || !Action.REMOVE.takes(it) || rest?.keeps(it) == true || stolen(it, placers))
        }
    }

    // The question without its `steal` elements, or null when nothing else was asked for.
    private fun withoutSteal(query: LookupQuery): LookupQuery? {
        val groups = query.actions.filter { group -> allOf(group).none { Action.of(it) == Action.STEAL } }
        if (groups.isEmpty()) return null
        val named = groups.flatMap(::allOf).mapNotNull { Action.of(it) }
        return query.copy(causes = named.flatMap { it.reads }.toSet(), kinds = named.flatMap { it.kinds }.toSet(), actions = groups, steal = false)
    }

    // A container position's newest block rows, newest first; `complete` when they are all there are.
    private class Placements(val rows: List<BlockRow>, val complete: Boolean)

    // Taken out of a container somebody else had put down by then, or one nobody did: a chest of the world's own.
    // A busy position whose placement lies past the read says nothing either way, and its withdrawals are not
    // counted as theft: the owner's own would be.
    private fun stolen(entry: LedgerEntry, placers: MutableMap<Container, Placements>): Boolean {
        if (!Action.REMOVE.takes(entry)) return false
        // Either half of the withdrawal: a place reads the container's, a player's actions their own slots'.
        val chest = ((entry.holder as? Container) ?: (entry.counterparty as? Container))?.copy(slot = 0) ?: return false
        val read = placers.getOrPut(chest) {
            val rows = blocks.get(chest.world)?.at(chest.x, chest.y, chest.z, 0, Long.MAX_VALUE, limit = PLACER_READ, reverse = true).orEmpty()
            Placements(rows, rows.size < PLACER_READ)
        }
        // Whoever put it down last before the withdrawal: a chest replaced later is somebody else's only from then on.
        val placed = read.rows.firstOrNull { it.timestamp <= entry.timestamp && it.cause in PLACED_BY_PLAYER }
        if (placed == null && !read.complete) return false
        // A withdrawal names whoever took it as where it went rather than as its actor.
        val taker = entry.actor ?: playerOf(entry.counterparty) ?: playerOf(entry.holder) ?: return false
        return taker != placed?.actor
    }

    // `exclude:` takes items and players in one list, so a name that is a player is a player excluded.
    internal fun rowFilter(query: LookupQuery, rollback: Boolean = false) = RowFilter(
        ledger, query, groupsOf(query.users),
        query.excluded.flatMap(::allOf).mapNotNull { word -> idOf(word)?.let { word.lowercase() to it } }.toMap(),
        rollback,
        isPlayer = ConcurrentHashMap<UUID, Boolean>().let { seen -> { uuid -> seen.computeIfAbsent(uuid) { knownName(it) != null } } },
    )

    internal fun chatFilter(query: LookupQuery): (ChatLine) -> Boolean = chatFilter(query, idOf)

    /**
     * Players' deaths in every world, with their world, newest first, for the groups of `user:`: `A&B` is a death of the
     * one at the hands of the other.
     */
    internal fun deaths(query: LookupQuery): Pair<List<Pair<UUID, EntityRow>>, Boolean> {
        val groups = groupsOf(query.users)
        fun died(row: EntityRow) = row.kind == EntityKind.PLAYER_DIED && groups.any { g -> g.all { it == row.uuid || it == row.actor } }
        val everyone = groups.flatten().toSet()
        val (found, complete) = deathsOf(everyone, query, { _, row -> died(row) }) { world, rows -> rows.map { world to it } }
        return found.distinctBy { (_, row) -> row.eventId to row.uuid }.sortedByDescending { it.second.timestamp } to complete
    }

    /** In every world whose log is open, what [keep] takes from each of [players]' index, made [lines]; and whether every walk finished. */
    private fun <T> deathsOf(
        players: Collection<UUID>,
        query: LookupQuery,
        keep: (UUID, EntityRow) -> Boolean,
        lines: (UUID, List<EntityRow>) -> List<T>,
    ): Pair<List<T>, Boolean> {
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        var complete = true
        val found = blocks.worlds.flatMap { world ->
            val log = blocks.get(world) ?: return@flatMap emptyList()
            players.flatMap { player ->
                val read = log.byActor(player, fromTs, toTs, query.wanted + 1, GLOBAL_WALK, { false }) { keep(player, it) }
                complete = complete && read.complete
                lines(world, read.entities)
            }
        }
        return found to complete
    }

    // The players of each `&` group; resolveAll has made sure by now that every name is known.
    private fun groupsOf(names: List<String>): List<Set<UUID>> = names.map { group -> allOf(group).mapNotNullTo(HashSet(), idOf) }

    /** Who a row is on, and how sure: a name seen, a name worked out, a witness, or nobody. */
    private fun who(actor: UUID?, confidence: Confidence, away: String? = null): Component = when {
        actor == null -> Ui.text(tr("nobody", "никто"), Ui.FAINT)
        actor == LIGHTNING ->
            Ui.hover(Ui.text(tr("lightning", "молния"), Ui.MUTED), tr("weather: a natural strike, no player", "гроза: природный удар, игрок ни при чём"))
        confidence == Confidence.INFERRED ->
            Ui.hover(Ui.text("${playerName(actor)}?", Ui.WHO), tr("worked out, not seen", "вычислено, не видели напрямую"))
        confidence == Confidence.NEARBY -> Ui.hover(
            Ui.text("(${playerName(actor)})", Ui.MUTED),
            tr("only nearby", "был только рядом") + away?.let { tr(", $it blocks away", ", в $it блоках") }.orEmpty(),
        )
        confidence == Confidence.AGGRO -> Ui.hover(
            Ui.text("${playerName(actor)}*", Ui.WHO),
            tr("a creeper went off at them; they did not light it", "крипер взорвался на нём, сам не поджигал"),
        )
        else -> Ui.hover(Ui.text(playerName(actor), Ui.WHO), tr("who did it", "кто это сделал"))
    }

    // The cause's own name waits on the hover: what config.yml and action: filters are written in. [worded] is
    // the cause whose words the line shows, when they say it better than the cause's own.
    private fun act(sign: String, cause: Cause, vararg more: String, worded: Cause = cause): Component = Ui.hover(
        Component.text().append(sign(sign)).append(Component.text(" ")).append(verb(worded)).build(),
        signWords(sign), cause.name.lowercase(), *more,
    )

    private fun signWords(sign: String) = when (sign) {
        "+" -> tr("+ added", "+ появилось, добавлено")
        "-" -> tr("- removed", "- убрано, взято")
        else -> tr("~ changed", "~ изменено")
    }

    private fun draw(entry: LedgerEntry, who: UUID?, amount: Int, hide: Boolean, folded: Boolean): Component {
        val gained = entry.qty > 0
        // Both halves of a mutation face the Void, so without this they read as an item destroyed and
        // an unrelated item created at the same instant, which is the very thing they exist to deny.
        val inPlace = if (entry.kind == Kind.MUTATE) arrayOf(tr("changed in place", "изменён на месте")) else emptyArray()
        val (from, to) = if (gained) entry.counterparty to entry.holder else entry.holder to entry.counterparty
        // Between a player's hands and a container, whichever click did it, the line says only which way, as CoreProtect's
        // added and removed do: the player is named before it and the container by its place, and the click waits on the hover.
        val into = boxedInto(entry)
        val worded = when (into) {
            null -> entry.cause
            true -> Cause.CONTAINER_ADD
            false -> Cause.CONTAINER_REMOVE
        }
        val act = act(if (gained) "+" else "-", entry.cause, *inPlace, worded = worded)
        val flow = if (into != null) null else Component.text().append(holder(from, hide)).append(Ui.text(" → ", Ui.FAINT)).append(holder(to, hide)).build()
        val thing = item(entry.itemFormId, amount, whole = !hide && !folded, entry.damage)
        return row(Ui.ago(entry.timestamp), who(who, entry.confidence), act, thing, flow)
    }

    /** [to] is set only when a block turned into another one, rather than appearing, going or changing state. */
    private class BlockChange(val sign: String, val from: String, val to: String? = null)

    private fun blockChange(row: BlockRow): BlockChange {
        val before = stateName(ledger, row.stateBefore)
        val after = stateName(ledger, row.stateAfter)
        return when {
            before in AIRS && after !in AIRS -> BlockChange("+", after)
            after in AIRS && before !in AIRS -> BlockChange("-", before)
            else -> BlockChange("~", before, after.takeIf { it != before })
        }
    }

    private fun draw(row: BlockRow, change: BlockChange, rows: Int, twins: List<LedgerEntry>): Component {
        val thing = Component.text().color(Ui.THING).append(Ui.block(change.from))
        if (change.to != null) thing.append(Ui.text(" → ", Ui.FAINT)).append(Ui.block(change.to))
        thing.append(times(rows))
        // The whole state is what makes a row restorable and is noise in a list, so it waits for a hover,
        // with which half of a door or a bed it was: two rows of one are otherwise the same row twice.
        val details = listOfNotNull(
            tr("block, before → after: ", "блок, было → стало: ") + "${stateOf(ledger, row.stateBefore)} → ${stateOf(ledger, row.stateAfter)}",
            tr("the other half", "вторая половина").takeIf { row.alongside },
            tr("with contents", "с содержимым").takeIf { (row.payloadBefore != null || row.payloadAfter != null) && signOf(row) == null },
        )
        val pressed = if (row.cause == Cause.BLK_ENTITY_SWITCH) row.payloadAfter?.let(::pressedBy) else null
        // A folded line stands for several pots, each with faces of its own.
        val faces = if (rows == 1) potOf(row, change) else null
        val extra = when {
            pressed != null -> Component.text().color(Ui.MUTED).append(Ui.text("← ")).append(Ui.any(pressed.first)).build()
            faces != null -> Ui.text(tr("patterns: ${faces.size}", "узоры: ${faces.size}"), Ui.MUTED)
            else -> signOf(row)?.let { Ui.text(it, Ui.MUTED) }
        }
        val hover = Component.text().append(Ui.text(details.joinToString("\n")))
        faces?.forEach { (side, key) -> hover.append(Component.newline()).append(Ui.text("${potSide(side)}: ")).append(Ui.item(key)) }
        // Of a folded line, the items of every change it stands for, added up.
        twinLines(twins).forEach { hover.append(Component.newline()).append(it) }
        return row(
            Ui.ago(row.timestamp), who(row.actor, row.confidence, pressed?.second), act(change.sign, row.cause),
            opens(thing.build().hoverEvent(HoverEvent.showText(hover.build())), row.payloadBefore, row.payloadAfter, change.sign == "-", rows), extra,
        )
    }

    // What came out of or went into the block with the change, a line each in its hover. Both halves of a movement can be on screen,
    // so a transaction counts the larger of what it gave and what it took.
    private fun twinLines(twins: List<LedgerEntry>): List<Component> {
        val told = told(twins)
        if (told.isEmpty()) return emptyList()
        val amounts = told.groupBy { Triple(it.txId, it.cause, it.itemFormId) }
            .mapValues { (_, rows) -> maxOf(rows.filter { it.qty > 0 }.sumOf { it.qty }, rows.filter { it.qty < 0 }.sumOf { -it.qty }) }
            .entries.groupBy({ it.key.second to it.key.third }, { it.value }).mapValues { it.value.sum() }
        return listOf(Ui.text(tr("items:", "предметы:"), Ui.MUTED)) + amounts.map { (key, amount) ->
            // A hover inside a hover is never shown, so the line keeps the short one.
            val thing = item(key.second, amount, whole = false)
            Component.text().append(Ui.text("  ")).append(verb(key.first).color(Ui.MUTED)).append(Ui.text(" ")).append(thing).build()
        }
    }

    /**
     * The name of a container a click on which shows what was inside: what it held as it went for a line of its going, what it held
     * after for any other. A folded ×N line stands for N containers and, like the rollback mark, waits for #all.
     */
    private fun opens(subject: Component, before: Long?, after: Long?, gone: Boolean, rows: Int): Component {
        if (rows > 1) return subject
        val payload = (if (gone) listOf(before, after) else listOf(after, before)).filterNotNull()
            .firstOrNull { ledger.payload(it)?.let(::holdsItems) == true } ?: return subject
        val hover = subject.hoverEvent()?.value() as? Component ?: Component.empty()
        val hint = Ui.text(tr("Click: what was inside", "Клик: что было внутри"), Ui.MUTED)
        return subject.decorate(TextDecoration.UNDERLINED)
            .hoverEvent(HoverEvent.showText(Component.text().append(hover).append(Component.newline()).append(hint)))
            .clickEvent(ClickEvent.runCommand("/pp contents $payload"))
    }

    private fun draw(row: EntityRow, rows: Int): Component {
        val sign = row.kind.sign
        val subject = when (row.kind) {
            EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED -> Ui.text(playerName(row.uuid), Ui.WHO)
            EntityKind.DROPPED -> Ui.text(tr("${row.drops.size} items fell out", "выпало предметов: ${row.drops.size}"), Ui.THING)
            else -> Component.text().color(Ui.THING).append(Ui.entity(row.type)).append(times(rows)).build()
        }
        // How it died says what nobody named cannot: dried out on land, crammed, fell.
        val details = listOfNotNull(
            "${row.type} ${row.uuid}",
            when (row.kind) {
                EntityKind.REMOVED -> tr("gone", "исчезновение")
                EntityKind.CREATED -> tr("brought in", "появление")
                EntityKind.CHANGED -> if (row.cause == Cause.ENTITY_HURT) tr("hurt", "ранение") else tr("changed", "изменение")
                EntityKind.MOVED -> if (row.cause == Cause.ENTITY_UNTIED) tr("untied", "отвязка") else tr("led away", "увод")
                EntityKind.TOTEM_POPPED -> tr("a totem took the death", "тотем спас от смерти")
                else -> null
            },
            row.death?.let {
                if (it.startsWith(TRANSFORMED)) tr("turned (${it.removePrefix(TRANSFORMED)})", "превращение (${it.removePrefix(TRANSFORMED)})")
                else tr("died of ${it.removePrefix("minecraft:")}", "причина смерти: ${it.removePrefix("minecraft:")}")
            },
            tr("${row.drops.size} items fell out", "выпало предметов: ${row.drops.size}").takeIf { row.kind != EntityKind.DROPPED && row.drops.isNotEmpty() },
        )
        // A dog's kill is put on its owner, which reads as the owner's blow without the dog named.
        val via = row.via?.let { Component.text().color(Ui.MUTED).append(Ui.text("← ")).append(Ui.any(it)).build() }
        return row(
            Ui.ago(row.timestamp), who(row.actor, row.confidence), act(sign, row.cause),
            opens(Ui.hover(subject, *details.toTypedArray()), row.payloadBefore, row.payloadAfter, sign == "-", rows), via,
        )
    }

    // A sign is what a payload is most often asked about, and its text is the whole of what was written.
    private fun signOf(row: BlockRow): String? {
        val before = row.payloadBefore?.let(::signText)
        val after = row.payloadAfter?.let(::signText)
        return when {
            before == null && after == null -> null
            before != null && after != null && before != after -> "$before → $after"
            else -> after ?: before
        }
    }

    // A pot's patterns are what tells one pot from another once it is broken: the side it went as, or came as.
    private fun potOf(row: BlockRow, change: BlockChange): List<Pair<Int, String>>? {
        if (POT != change.from && POT != change.to) return null
        // The pot that went, on a line of its going, as `opens` reads it.
        val gone = change.sign == "-"
        return (if (gone) listOf(row.payloadBefore, row.payloadAfter) else listOf(row.payloadAfter, row.payloadBefore)).filterNotNull()
            .firstNotNullOfOrNull { id -> ledger.payload(id)?.let { potFaces(it) { MinecraftServer.getServer().registryAccess() } } }
    }

    private fun potSide(side: Int) = when (side) {
        0 -> tr("front", "спереди")
        1 -> tr("left", "слева")
        2 -> tr("right", "справа")
        else -> tr("back", "сзади")
    }

    // What pressed a switch, and how far the player named on the row stood from it when that player
    // was only a witness: the payload of an entity switch row is that text and nothing else.
    private fun pressedBy(payloadId: Long): Pair<String, String?>? {
        val text = ledger.payload(payloadId)?.toString(Charsets.UTF_8) ?: return null
        return text.substringBefore(' ') to text.substringAfter(' ', "").ifEmpty { null }
    }

    // A payload is kept byte for byte, so reading it can fail on a tag a later game version wrote; the
    // row then says what it always said rather than failing the whole answer.
    private fun signText(payloadId: Long): String? {
        val bytes = ledger.payload(payloadId) ?: return null
        val tag = attempt("reading payload $payloadId") { nbtOf(bytes) } ?: return null
        val sides = listOf("front_text", "back_text").mapNotNull { side ->
            val text = tag.get(side) ?: return@mapNotNull null
            SignText.CODEC.parse(NbtOps.INSTANCE, text).result().getOrNull()
                ?.getMessages(false)?.map { it.string }?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() }?.joinToString(" | ", "\"", "\"")
        }
        return sides.takeIf { it.isNotEmpty() }?.joinToString(" / ")
    }

    private fun menuName(id: Int): String =
        ledger.registries.keyOf(RegistryNamespace.MENU_TYPE, id)?.lowercase() ?: "type $id"

    /**
     * An item's name and amount (a named shulker box and a bare one are otherwise the same row), its hover the whole stack
     * when [whole], so the game draws what tells one from another: a pot's patterns, a book's enchantments, a tool's wear
     * ([damage], kept apart from the form). Not for a reader coordinates are hidden from (a lodestone compass carries its
     * lodestone's), nor for a folded line, whose rows may be worn differently, nor for a stack too big for a chat line.
     */
    private fun item(itemFormId: Long, amount: Int, whole: Boolean, damage: Int? = null): Component {
        val key = itemKey(ledger, itemFormId) ?: return Ui.text("item form $itemFormId", Ui.THING)
        val shown = amount.coerceIn(1, 99)
        val form = ledger.form(itemFormId)
        // A form that will not decode still names its type, which is worth more than an error.
        val stack = form?.let { attempt("decoding item form $itemFormId") { codec.decode(it, shown, damage) } }
        val out = Component.text().color(Ui.THING).append(Ui.item(key))
        stack?.get(DataComponents.CUSTOM_NAME)?.string?.let { out.append(Ui.text(" \"$it\"")) }
        out.append(times(amount))
        // A box or a bundle is kept without what it held, which its rows hold apart: whole, it would read as empty. A pot
        // has the same component by default and never carries anything in it: broken, it spills what it held.
        val boxed = stack != null && stack.has(DataComponents.CONTAINER) && !stack.`is`(Items.DECORATED_POT)
        val holds = boxed || stack?.has(DataComponents.BUNDLE_CONTENTS) == true
        val fits = whole && !holds && (form?.size ?: 0) <= WHOLE_HOVER_BYTES
        val full = stack?.takeIf { fits }?.let { attempt("hover of $itemFormId") { CraftItemStack.asBukkitCopy(it).asHoverEvent() } }
        return out.build().hoverEvent(full ?: attempt("hover of item $key") { HoverEvent.showItem(Key.key(key), shown) })
    }

    private fun customName(itemFormId: Long): String? {
        val form = ledger.form(itemFormId) ?: return null
        return attempt("decoding item form $itemFormId") { codec.decode(form, 1, null).get(DataComponents.CUSTOM_NAME)?.string }
    }

    private fun slotWords(holder: PlayerHolder): String = when (holder) {
        is PlayerInv -> tr("inventory, slot ${holder.slot}", "инвентарь, слот ${holder.slot}")
        is PlayerEquip -> tr("equipment, slot ${holder.slot}", "снаряжение, слот ${holder.slot}")
        else -> tr("creative stash, slot ${holder.slot}", "хранилище творчества, слот ${holder.slot}")
    }

    // The short name of each end of a movement; where exactly in it (the slot, the coordinates) is on hover.
    private fun holder(holder: Holder, hide: Boolean): Component = when (holder) {
        is PlayerInv, is PlayerEquip, is CreativeStash -> Ui.hover(Ui.text(playerName(holder.uuid), Ui.WHO), slotWords(holder))
        is PlayerCursor -> Ui.hover(Ui.text(playerName(holder.uuid), Ui.WHO), tr("cursor", "курсор"))
        is PlayerEnder -> Ui.hover(
            Component.text().append(Ui.text(playerName(holder.uuid), Ui.WHO)).append(Ui.text(" · ", Ui.FAINT))
                .append(Ui.block("minecraft:ender_chest").color(Ui.MUTED)).build(),
            tr("slot ${holder.slot}", "слот ${holder.slot}"),
        )
        is MenuSlot -> Ui.hover(Ui.text(menuName(holder.menuType), Ui.MUTED), tr("menu slot ${holder.slot}", "слот меню ${holder.slot}"))
        is Container -> Ui.hover(Ui.text(tr("container", "контейнер"), Ui.MUTED), placeText(holder.world, holder.x, holder.y, holder.z, hide), tr("slot ${holder.slot}", "слот ${holder.slot}"))
        is WorldBlock -> Ui.hover(Ui.text(tr("block", "блок"), Ui.MUTED), placeText(holder.world, holder.x, holder.y, holder.z, hide))
        // A crafting grid is the player's own entity slot, and a name reads better than their uuid.
        is EntitySlot -> knownName(holder.uuid)?.let { Ui.hover(Ui.text(it, Ui.WHO), tr("crafting grid, slot ${holder.slot}", "сетка крафта, слот ${holder.slot}")) }
            ?: Ui.hover(Ui.text(tr("entity", "сущность"), Ui.MUTED), "${holder.uuid}", tr("slot ${holder.slot}", "слот ${holder.slot}"))
        is ItemEntityRef -> Ui.hover(Ui.text(tr("on the ground", "на земле"), Ui.MUTED), "${holder.uuid}")
        is Nested -> Ui.hover(Ui.text(tr("inside", "внутри"), Ui.MUTED), "${holder.ownerId} #${holder.index}")
        Void -> Ui.hover(Ui.text("∅", Ui.FAINT), tr("nowhere: made or used up here", "нигде: появилось или израсходовано"))
    }

    /** A page of [found] as the API's rows, folded and cut as a player's page is. */
    internal fun pageOf(found: Found, query: LookupQuery): LookupPage {
        val page = paged(found.lines, query.copy(reach = found.reach))
        // A caller reads rows, not hovers: what a block line took into its hover follows it as rows again.
        val rows = page.runs.flatMap { run ->
            listOf(rowOf(run, query.hide)) + entryLines(told(run.twins)).map { rowOf(Folded(it, 1, it.amount, it.timestamp), query.hide) }
        }
        return LookupPage(rows, query.page, page.more, found.complete, listOfNotNull(found.note))
    }

    private fun rowOf(run: Folded, hide: Boolean): LookupRow {
        val line = run.first
        val actor = line.who?.takeIf { it != LIGHTNING }?.let(::playerRef)
        val actorKind = when (line.who) {
            null -> "none"
            LIGHTNING -> "lightning"
            else -> "player"
        }
        val place = line.places.firstOrNull()
        val row = LookupRow(
            time = line.timestamp, actor = actor, actorKind = actorKind, action = "changed", cause = line.cause.name.lowercase(),
            confidence = "fact", world = place?.takeIf { !hide }?.let { Ui.worldName(it.world) }, x = place?.x?.takeIf { !hide }, y = place?.y?.takeIf { !hide }, z = place?.z?.takeIf { !hide },
            thing = null, thingAfter = null, name = null, amount = run.amount, from = null, to = null, container = null, slot = null,
            via = null, rolledBack = line.undone, repeats = run.rows, event = line.event?.takeIf { run.rows == 1 }?.text(hide),
            place = place?.takeIf { hide }?.let { Places.text(it.world, it.x, it.y, it.z) },
        )
        return when (val source = line.source) {
            is LedgerEntry -> {
                val (from, to) = if (source.qty > 0) source.counterparty to source.holder else source.holder to source.counterparty
                val container = (from as? Container) ?: (to as? Container)
                row.copy(
                    action = if (source.kind == Kind.MUTATE) "changed" else if (source.qty > 0) "added" else "removed",
                    confidence = source.confidence.name.lowercase(), thing = itemKey(ledger, source.itemFormId),
                    name = customName(source.itemFormId), from = holderRef(from, hide), to = holderRef(to, hide),
                    container = container?.let { holderRef(it, hide) }, slot = container?.slot,
                )
            }
            is BlockRow -> {
                val change = blockChange(source)
                val pressed = if (source.cause == Cause.BLK_ENTITY_SWITCH) source.payloadAfter?.let(::pressedBy) else null
                row.copy(action = actionOf(change.sign), confidence = source.confidence.name.lowercase(), thing = change.from, thingAfter = change.to, via = pressed?.first)
            }
            is EntityRow -> {
                val sign = source.kind.sign
                row.copy(
                    action = actionOf(sign), confidence = source.confidence.name.lowercase(), thing = source.type,
                    // Only a player's uuid is asked for a name: a mob's is looked up on disk and never found.
                    to = HolderRef("entity", if (source.type == PLAYER_TYPE) playerRef(source.uuid) else PlayerRef(source.uuid, null)),
                    via = source.via ?: source.death,
                )
            }
            else -> row
        }
    }

    private fun actionOf(sign: String) = when (sign) {
        "+" -> "added"
        "-" -> "removed"
        else -> "changed"
    }

    private fun playerRef(uuid: UUID) = PlayerRef(uuid, knownName(uuid))

    private fun holderRef(holder: Holder, hide: Boolean): HolderRef = when (holder) {
        is PlayerInv -> HolderRef("inventory", playerRef(holder.uuid), slot = holder.slot)
        is PlayerEquip -> HolderRef("equipment", playerRef(holder.uuid), slot = holder.slot)
        is PlayerCursor -> HolderRef("cursor", playerRef(holder.uuid))
        is PlayerEnder -> HolderRef("ender_chest", playerRef(holder.uuid), slot = holder.slot)
        is CreativeStash -> HolderRef("creative_stash", playerRef(holder.uuid), slot = holder.slot)
        is MenuSlot -> HolderRef("menu", slot = holder.slot)
        is Container -> if (hide) HolderRef("container", slot = holder.slot, place = Places.text(holder.world, holder.x, holder.y, holder.z)) else HolderRef("container", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z, holder.slot)
        is WorldBlock -> if (hide) HolderRef("block", place = Places.text(holder.world, holder.x, holder.y, holder.z)) else HolderRef("block", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z)
        is EntitySlot -> HolderRef(if (knownName(holder.uuid) != null) "crafting" else "entity", playerRef(holder.uuid), slot = holder.slot)
        is ItemEntityRef -> HolderRef("ground", PlayerRef(holder.uuid, null))
        is Nested -> HolderRef("nested", slot = holder.index)
        Void -> HolderRef("void")
    }

    // An offline player's name can come off disk, once per printed row and holder otherwise.
    // ponytail: never evicted, so a rename shows after a restart; a timed cache if that matters.
    private val names = ConcurrentHashMap<UUID, String>()

    internal fun knownName(uuid: UUID): String? = names[uuid] ?: nameOf(uuid)?.also { names[uuid] = it }

    private fun playerName(uuid: UUID): String = knownName(uuid) ?: uuid.toString()
}
