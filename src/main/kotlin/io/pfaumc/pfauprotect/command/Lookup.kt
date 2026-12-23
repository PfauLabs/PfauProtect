package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ROLLBACK_PERMISSION
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.model.BLOCK_CAUSES
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.ENTITY_PLANE_CAUSES
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.model.ownHolders
import io.pfaumc.pfauprotect.rollback.quiet
import io.pfaumc.pfauprotect.rollback.spot
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.ChatLine
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.EntryPage
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.Steps
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs

// How many postings a transaction may hold before it stops being about the position that was asked
// after. A break of a double block with its drops sits well under this.
private const val NEIGHBOURLY_TRANSACTION = 8

// How many entity rows of one chunk a lookup steps over. Entities die far less often than blocks change.
private const val MAX_ENTITY_WALK = 100_000

// How many rows of a container's position `action:steal` reads for who put it down.
private const val PLACER_READ = 200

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
internal const val FOLD_MILLIS = 60_000L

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

internal fun refuse(reason: String): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, reason)

internal fun refuse(phrase: Phrase): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, phrase.en, phrase.ru)

/** What a refusal says in chat, in the language config.yml names; the API takes its message. */
internal fun PfauProtectException.chatText(): String = tr(message.orEmpty(), ru)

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

// A slot posting names its player as a holder rather than as its actor.
internal fun whoOf(entry: LedgerEntry): UUID? = entry.actor ?: playerOf(entry.holder) ?: playerOf(entry.counterparty)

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
    private val view = LookupView(ledger, codec, ::knownName)
    internal val rows = LookupRows(ledger, view, ::knownName, ::entryLines)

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
            view.answer(sender, lines, slots.complete && reads.all { it.complete }, where, query, at, pages = false)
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
        view.answer(sender, found.lines, found.complete, found.where, query.copy(reach = found.reach), target)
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

    // Item rows marked when a rollback has since given them back.
    private fun entryLines(entries: List<LedgerEntry>): List<Line> {
        val given = ledger.compensated(entries.map { it.ref }).keys
        return entries.map { entry ->
            val who = whoOf(entry)
            val same = "i ${entry.cause} $who ${entry.itemFormId} ${entry.qty > 0} ${slotless(entry.holder)} ${slotless(entry.counterparty)}"
            val places = listOfNotNull(entry.holder.block, entry.counterparty.block, entry.spot)
            val undone = entry.ref in given
            Line(entry.timestamp, entry.cause, who, same, abs(entry.qty), undone, null, places, entry) { amount, rows, hide, _ ->
                view.drawMovement(entry, who, amount, hide, folded = rows > 1)
            }
        }
    }

    private fun lineOf(world: UUID, row: BlockRow, back: Boolean): Line {
        val change = view.blockChange(row)
        val same = "b ${row.cause} ${row.actor} ${row.confidence} ${change.sign} ${change.from} ${change.to}"
        val twins = ArrayList<LedgerEntry>()
        return Line(row.timestamp, row.cause, row.actor, same, 1, back, EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world), listOf(WorldBlock(world, row.x, row.y, row.z)), row, twins, change.sign) { _, rows, _, run ->
            view.drawBlock(row, change, rows, run)
        }
    }

    private fun lineOf(world: UUID, row: EntityRow, back: Boolean): Line {
        val same = "e ${row.cause} ${row.actor} ${row.confidence} ${row.kind} ${row.type}"
        return Line(row.timestamp, row.cause, row.actor, same, 1, back, EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world), listOf(WorldBlock(world, row.x, row.y, row.z)), row) { _, rows, _, _ ->
            val line = view.drawEntity(row, rows)
            view.storyButton(world, row, rows)?.let { line.append(Component.text("  ")).append(it) } ?: line
        }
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

    // An offline player's name can come off disk, once per printed row and holder otherwise.
    // ponytail: never evicted, so a rename shows after a restart; a timed cache if that matters.
    private val names = ConcurrentHashMap<UUID, String>()

    internal fun knownName(uuid: UUID): String? = names[uuid] ?: nameOf(uuid)?.also { names[uuid] = it }
}
