package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ROLLBACK_PERMISSION
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.capture.block.connectedChestPos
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
import io.pfaumc.pfauprotect.rollback.standsAt
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.ActorRows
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
import net.minecraft.commands.arguments.blocks.BlockStateParser
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs

private const val NEIGHBOURLY_TRANSACTION = 8

private const val MAX_ENTITY_WALK = 100_000

// The entities whose slots a player opens as a chest.
private val CARRIERS = listOf(
    "chest_minecart", "hopper_minecart", "_chest_boat", "_chest_raft", "donkey", "mule", "llama",
    "horse", "camel", "camel_husk", "nautilus",
)

internal const val PLACER_READ = 200

internal const val GLOBAL_WALK = 4096

internal const val HOLDER_STEPS = 50_000

private const val BOX_STEPS = 250_000

private const val LATER_READ = 32

private const val DEEPER = 4

internal class Fold(val same: String, val amount: Int, val undone: Boolean)

internal class Anchor(
    val event: EventRef? = null,
    val places: List<WorldBlock> = emptyList(),
    val source: Any? = null,
    /** Of a block row: `+` a block came, `-` one went, `~` it changed; what an item row of the change has to agree with. */
    val sign: String? = null,
)

internal class Line(
    val timestamp: Long,
    val cause: Cause,
    val who: UUID?,
    val fold: Fold,
    val anchor: Anchor,
    val draw: (amount: Int, rows: Int, hide: Boolean, twins: List<LedgerEntry>) -> Component,
) {
    /** Of a block row: the item rows of the same change, which its hover tells rather than lines of their own (`withTwins`). */
    val twins: MutableList<LedgerEntry> = ArrayList()
}

internal const val FOLD_MILLIS = 60_000L

// A farm's hopper, dispenser or crafter repeats the same move every minute or two for hours: at a minute's gap each was a line of its own.
private const val MACHINE_FOLD_MILLIS = 3_600_000L

// One smelt is a row of what went in and one of what came out, with a row of fuel every so often, and furnaces side by side
// take turns: a stack smelted was 171 lines of nobody's, and who had filled the furnace stood pages below them.
private val FURNACE_CAUSES = setOf(Cause.SMELT, Cause.FURNACE_FUEL_CONSUME, Cause.FURNACE_FUEL_REMAINDER)

private val MACHINE_CAUSES =
    Action.HOPPER.causes + Action.DISPENSER.causes + Cause.DISPENSER_EJECT + Cause.CRAFTER_CONSUME + Cause.CRAFTER_EMIT +
        FURNACE_CAUSES

internal class Folded(val first: Line, var rows: Int, var amount: Int, var oldest: Long) {
    val twins: MutableList<LedgerEntry> = ArrayList(first.twins)
}

internal fun folded(lines: List<Line>, all: Boolean): List<Folded> {
    val out = ArrayList<Folded>()
    for (line in lines) {
        val run = if (all) null else candidates(out, line).firstOrNull { continues(it, line) }
        if (run != null) {
            run.rows++
            run.amount += line.fold.amount
            run.oldest = line.timestamp
            run.twins += line.twins
        } else {
            out += Folded(line, 1, line.fold.amount, line.timestamp)
        }
    }
    return out
}

// The runs a line may join: the last one, or for a furnace's line any since the last thing that was not a furnace's.
private fun candidates(runs: List<Folded>, line: Line): Sequence<Folded> {
    val newest = runs.asReversed().asSequence()
    return if (line.cause in FURNACE_CAUSES) newest.takeWhile { it.first.cause in FURNACE_CAUSES } else newest.take(1)
}

private fun continues(run: Folded, line: Line): Boolean {
    val window = if (line.cause in MACHINE_CAUSES) MACHINE_FOLD_MILLIS else FOLD_MILLIS
    return run.first.fold.same == line.fold.same && run.first.fold.undone == line.fold.undone && run.oldest - line.timestamp <= window
}

internal data class Found(
    val lines: List<Line>,
    val complete: Boolean,
    val where: Component,
    val note: String? = null,
    val horizon: Long = Long.MIN_VALUE,
    // A read ran out of its steps, which a deeper read would too.
    val walkedOut: Boolean = false,
    // The LookupQuery.reach the lines were read with, which the page is cut by.
    val reach: Int? = null,
)

internal fun refuse(reason: String): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, reason)

internal fun refuse(phrase: Phrase): Nothing = throw PfauProtectException(PfauProtectException.REFUSED, phrase.en, phrase.ru)

internal fun PfauProtectException.chatText(): String = tr(message.orEmpty(), ru)

internal fun uuidOrNull(word: String): UUID? =
    if (word.length == UUID_TEXT_LENGTH) runCatching { UUID.fromString(word) }.getOrNull() else null

private const val UUID_TEXT_LENGTH = 36

internal class Paged(val runs: List<Folded>, val more: Boolean)

internal fun shownOf(found: List<Line>, query: LookupQuery): List<Line> =
    (query.rolledBack?.let { wanted -> found.filter { it.fold.undone == wanted } } ?: found).sortedByDescending { it.timestamp }

internal fun paged(found: List<Line>, query: LookupQuery): Paged {
    val matched = shownOf(found, query)
    val runs = folded(matched, query.all)
    // The read stops before the filter runs, so a cut-short page must say so even when few rows matched.
    val more = runs.size > query.limit * query.page || matched.size > query.wanted
    return Paged(runs.drop(query.limit * (query.page - 1)).take(query.limit), more)
}

// Whether [lines] hold the page to its end: a run past it, and none on it that an older row could still join. A furnace's
// run stays open under the runs after it, and a page cut there would count its smelts short.
// ponytail: a bank of furnaces that writes over MAX_FETCH rows an hour never closes its runs, and the answer says it is not
// whole; a cursor kept between passes, as for `deepened`, if such banks turn up.
private fun fills(lines: List<Line>, query: LookupQuery): Boolean {
    val runs = folded(shownOf(lines, query), query.all)
    val wanted = query.limit * query.page
    if (runs.size <= wanted || query.all) return runs.size > wanted
    val closed = runs.indexOfLast { it.first.cause !in FURNACE_CAUSES } + 1
    val end = runs.minOf { it.oldest }
    return runs.subList(minOf(closed, wanted), wanted).none { it.oldest - end <= MACHINE_FOLD_MILLIS }
}

internal fun Holder.selfOfBlock() = this is WorldBlock || this == Void

// How far apart the two planes may write one change: a break's drop comes in an event of its own, a placement's item
// leaves the hand in the recompute pass after it.
private const val TWIN_MILLIS = 2_000L

private fun anchorsOf(entry: LedgerEntry): List<Pair<WorldBlock, Boolean>> = listOf(entry.holder, entry.counterparty).mapNotNull { end ->
    val block = end as? WorldBlock ?: return@mapNotNull null
    val other = if (end == entry.holder) entry.counterparty else entry.holder
    if (!other.selfOfBlock() && entry.cause != Cause.BLOCK_PLACE) return@mapNotNull null
    block to if (end == entry.holder) entry.qty > 0 else entry.qty < 0
}

internal fun told(twins: List<LedgerEntry>): List<LedgerEntry> =
    twins.filterNot { it.holder.selfOfBlock() && it.counterparty.selfOfBlock() }.distinctBy { it.ref }

/**
 * [items] without the rows of a change a line of [planes] already shows (the block's own item form, and what the same
 * transaction dropped with no place of its own): they go into the block line's hover. Only a block row `rolledback:` leaves
 * on screen takes the rows: the two planes are marked apart.
 */
internal fun withTwins(items: List<Line>, planes: List<Line>, rolledBack: Boolean?): List<Line> {
    val blocks = planes
        .filter { it.anchor.source is BlockRow && (rolledBack == null || it.fold.undone == rolledBack) }
        .groupBy { it.anchor.places.first() }
    val homes = homesOf(items, blocks)
    val spread = items.mapNotNull { line -> (line.anchor.source as? LedgerEntry)?.let { it.txId to line.anchor.places } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, places) -> places.flatten().toSet().size }
    return items.filterNot { takesIn(it, homes, spread) }
}

private fun homesOf(items: List<Line>, blocks: Map<WorldBlock, List<Line>>): Map<Long, Map<WorldBlock, Line>> {
    val homes = HashMap<Long, MutableMap<WorldBlock, Line>>()
    for (entry in items.mapNotNull { it.anchor.source as? LedgerEntry }) {
        for ((at, came) in anchorsOf(entry)) {
            val block = nearestBlock(blocks[at].orEmpty(), entry, came) ?: continue
            homes.getOrPut(entry.txId, ::HashMap).putIfAbsent(at, block)
        }
    }
    return homes
}

private fun nearestBlock(candidates: List<Line>, entry: LedgerEntry, came: Boolean): Line? {
    // A placement's item leaves the hand after the row; a break or a switch right after it is the nearer row and is not its.
    val placing = entry.cause == Cause.BLOCK_PLACE
    fun agrees(line: Line): Boolean {
        val sign = line.anchor.sign
        // Put into water or tall grass, a block takes the place of another, and its row says changed, not added.
        val placed = sign == "+" || (line.anchor.source as? BlockRow)?.cause in PLACED_BY_PLAYER
        return if (placing) placed else sign == "~" || (sign == "+") == came
    }
    return candidates
        .filter { abs(it.timestamp - entry.timestamp) <= TWIN_MILLIS && agrees(it) }
        .minByOrNull { abs(it.timestamp - entry.timestamp) }
}

private fun takesIn(line: Line, homes: Map<Long, Map<WorldBlock, Line>>, spread: Map<Long, Int>): Boolean {
    val entry = line.anchor.source as? LedgerEntry ?: return false
    val here = homes[entry.txId] ?: return false
    val block = anchorsOf(entry).firstNotNullOfOrNull { here[it.first] }
        ?: here.values.singleOrNull()?.takeIf { line.anchor.places.isEmpty() && spread.getValue(entry.txId) <= 1 }
        ?: return false
    // The planes are marked apart: an item a rollback did not give back stays a line of its own rather than hide under a
    // struck-through block line. The block's own item form is the block row's change whatever its mark.
    val own = entry.holder.selfOfBlock() && entry.counterparty.selfOfBlock()
    if (!own && line.fold.undone != block.fold.undone) return false
    block.twins += entry
    return true
}

internal fun whoOf(entry: LedgerEntry): UUID? = entry.actor ?: playerOf(entry.holder) ?: playerOf(entry.counterparty)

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
    for (entry in entries.distinctBy { it.txId }) {
        // An explosion is one transaction over a whole crater: pulling it in would answer about every other position.
        ledger.transactionEntries(entry, NEIGHBOURLY_TRANSACTION)?.filterNotTo(shown) { (it.holder to it.counterparty) in mirrors }
    }
    return shown.toList()
}

private const val CHUNK_SHIFT = 4

internal fun chunksAround(x: Int, z: Int, radius: Int): List<Pair<Int, Int>> =
    (((x - radius) shr CHUNK_SHIFT)..((x + radius) shr CHUNK_SHIFT)).flatMap { cx ->
        (((z - radius) shr CHUNK_SHIFT)..((z + radius) shr CHUNK_SHIFT)).map { cz -> cx to cz }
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
    // Only a uuid this server knows a player by, as a name has to be: a mistyped one must not read as "nothing recorded".
    private val idOf: (String) -> UUID? = { word -> uuidOrNull(word)?.takeIf { knownName(it) != null } ?: idOfName(word) }
    private val nameView = Names(ledger, codec, ::knownName)
    private val rowView = RowView(ledger, nameView)
    private val view = LookupView(nameView)
    private val marks = Marks(ledger, blocks)
    private val mobMarks = MobMarks(ledger, blocks)
    private val thefts = Thefts(ledger, blocks) { knownName(it) != null }
    internal val rows = LookupRows(ledger, nameView, rowView, ::knownName, ::entryLines)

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

    fun entity(sender: CommandSender, entity: UUID, type: String, at: LookupTarget) {
        val short = entity.toString().take(8)
        val label = "$type $short"
        val query = LookupQuery(
            teleports = canTeleport(sender),
            hide = Places.hidden(sender),
            rollbacks = sender is Player && sender.hasPermission(ROLLBACK_PERMISSION),
        )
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
            val lines = items + mobMarks.ofEntities(at.world, rows).map { (row, back) -> lineOf(at.world, row, back) }
            val where = Component.text().append(Ui.entity(type)).append(Ui.text(" $short", Ui.MUTED)).build()
            if (log == null) sender.say(Texts.blockLogClosed)
            view.answer(sender, Found(lines, slots.complete && reads.all { it.complete }, where), query, at, pages = false)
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
        view.answer(sender, found, query.aroundEvent().copy(reach = found.reach), target)
    }

    internal fun find(target: LookupTarget, asked: LookupQuery): Found {
        val query = asked.aroundEvent()
        if (query.players.isNotEmpty() || !query.global) {
            return deepened(query) { if (it.players.isNotEmpty()) findPlayers(it) else findAt(target, it, idsOf(it.users)) }
        }
        val users = idsOf(query.users)
        val broken = brokenStates(ledger.registries, query)
        if (users.isEmpty() && broken == null) refuse(WORLD_WIDE)
        if (blocks.get(target.world) == null) refuse(Phrase(Texts.BLOCK_LOG_CLOSED_EN, Texts.blockLogClosed))
        return byUsers(listOf(target.world), query, users, Reach(broken = broken))
    }

    // For all the reads of one lookup, however many worlds and depths it takes.
    private fun LookupQuery.sharingThefts() = if (steal && stolen == null) copy(stolen = thefts.among()) else this

    // The item and the block reads stop each at its own depth, so the lines end where the first of them stopped
    // (Found.horizon): below it one plane's lines stood without the other's, and a deeper page gained lines that pushed
    // its runs past the cut.
    // ponytail: each pass reads again from the newest row with steps of its own, so an area whose page stays short
    // walks up to five times BOX_STEPS; a cursor kept between passes if that costs too much.
    private fun deepened(query: LookupQuery, read: (LookupQuery) -> Found): Found {
        var asked = query.sharingThefts()
        while (true) {
            val found = read(asked).copy(reach = asked.reach)
            // Strictly newer, and newer by the reach of withTwins too: an item line just above where a read stopped may
            // belong to a block row just below it, which a deeper read takes it into, moving every run after it.
            val lines = found.lines.filter { it.timestamp > found.horizon + TWIN_MILLIS }
            val now = asked.reach ?: if (asked.all) 1 else GROUPED_READ
            val deeper = minOf(now * DEEPER, MAX_FETCH / (asked.limit * asked.page))
            val answer = when {
                // A count is of what the read saw; a read that stopped nowhere short saw everything. A walk out of steps
                // ends the loop: deeper it runs out at the same row.
                asked.count || found.horizon == Long.MIN_VALUE || found.walkedOut -> found
                fills(lines, asked) -> found.copy(lines = lines)
                deeper <= now -> found.copy(complete = false)
                else -> null
            }
            if (answer != null) return answer
            asked = asked.copy(reach = deeper)
        }
    }

    private fun findAt(target: LookupTarget, query: LookupQuery, users: Set<UUID>): Found {
        // A budget each: a busy item history that spends them all would leave the block log of the box unread.
        val itemSteps = Steps(BOX_STEPS)
        val blockSteps = Steps(BOX_STEPS)
        val (changes, planesComplete, planeCut) = blockLines(target, query, blockSteps)
        val (page, readCut) = read(target, query, itemSteps)
        val (spots, spotsComplete) = spotsOf(target, query, blockSteps)
        val moved = if (spots == null) page.entries else page.entries.filter { it.standsAt in spots }
        val (items, itemCut) = itemLines(moved, query)
        val ranOut = itemSteps.ranOut || blockSteps.ranOut
        Debug.log {
            "  ${page.entries.size} postings (complete ${page.complete}), ${items.size} item and ${changes.size} block lines " +
                "(complete $planesComplete), steps ${itemSteps.used} and ${blockSteps.used} of $BOX_STEPS each" +
                if (ranOut) " (ran out)" else ""
        }
        val where = heading(target, query)
        val note = Texts.BLOCK_LOG_CLOSED_EN.takeIf { blocks.get(target.world) == null }
        val lines = withTwins(items, changes, query.rolledBack) + changes
        val short = query.count || !fills(lines, query)
        // A walk of everyone's history in the box runs out of steps on a busy base long before it reaches a grief weeks old.
        // Only then: a player busy elsewhere has more index to step over.
        val byIndex = users.isNotEmpty() && query.radius != null && note == null
        if (ranOut && short && byIndex) {
            Debug.log { "  the box walk ran out; reading ${query.users} by their own index, cut to the box" }
            val own = byUsers(listOf(target.world), query, users, Reach(box = target.box(query.radius)), where)
            return besideIndex(own, lines, where)
        }
        val complete = page.complete && planesComplete && spotsComplete && !ranOut
        val horizon = maxOf(readCut, itemCut, planeCut)
        return Found(lines, complete, where, note, horizon, walkedOut = ranOut || page.spentAt(readCut, horizon))
    }

    // An item row carries no event of its own: one event's are those at the places the event changed, whatever else is asked.
    private fun spotsOf(target: LookupTarget, query: LookupQuery, steps: Steps): Pair<Set<WorldBlock>?, Boolean> {
        val event = query.event ?: return null to true
        val box = target.box(query.radius ?: EVENT_RADIUS)
        val block = { row: BlockRow -> row.eventId == event.id }
        val entity = { row: EntityRow -> row.eventId == event.id }
        val found = blocks.get(target.world)
            ?.newestInBox(box, query.fromTs(), query.toTs(), MAX_FETCH, steps, block, entity)
        // It gives the rollbacks around too, whatever is asked of it.
        val changed = found?.blocks.orEmpty().filter(block).mapTo(HashSet()) { WorldBlock(target.world, it.x, it.y, it.z) }
        found?.entities.orEmpty().filter(entity).mapTo(changed) { WorldBlock(target.world, it.x, it.y, it.z) }
        return changed to (found?.complete != false)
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

    // The walk reads item rows naming a player only as their actor, which no index of theirs holds; rows of that kind past
    // where it stopped are not read, so the answer is not whole.
    private fun besideIndex(own: Found, lines: List<Line>, where: Component): Found {
        // A block line both found keeps what fell out of it in either: the index reads a place's drops only so deep.
        val mine = own.lines.associateBy(::rowOfLine)
        val shown = own.lines.flatMapTo(HashSet<Any>()) { line -> line.twins.map(::moveOf) + rowOfLine(line) }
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
    private fun rowOfLine(line: Line): Any = when (val row = line.anchor.source) {
        is LedgerEntry -> moveOf(row)
        is BlockRow -> listOf(0, row.x, row.y, row.z, row.timestamp, row.eventId, row.ordinal)
        is EntityRow -> listOf(1, row.x, row.y, row.z, row.timestamp, row.eventId, row.ordinal)
        else -> line
    }

    private fun moveOf(entry: LedgerEntry): Any =
        listOf(entry.txId, setOf(entry.holder, entry.counterparty), entry.itemFormId, abs(entry.qty))

    internal fun findAllWorlds(query: LookupQuery): Found {
        val users = idsOf(query.users)
        val broken = brokenStates(ledger.registries, query)
        if (users.isEmpty() && broken == null) refuse(WORLD_WIDE)
        // A world closed between the list and its read is a world not read, which a whole answer cannot claim.
        return byUsers(blocks.worlds.toList(), query, users, Reach(broken = broken))
    }

    private fun byUsers(
        worlds: List<UUID>,
        query: LookupQuery,
        users: Set<UUID>,
        reach: Reach = Reach(),
        heading: Component = headingOf(query),
    ): Found {
        val cap = reach.cap
        var depth = reach.firstDepth(query)
        val asked = query.sharingThefts()
        while (true) {
            val found = worlds.mapNotNull { world -> blocks.get(world)?.let { UserWalk(world, it, asked, users, depth, reach).read() } }
            val answer = settled(found, worlds.size, query, depth >= cap, heading)
            if (answer != null) return answer
            depth = minOf(depth * DEEPER, cap)
        }
    }

    private fun settled(found: List<Found>, worlds: Int, query: LookupQuery, atCap: Boolean, heading: Component): Found? {
        val all = found.flatMap { it.lines }.distinctBy { line -> (line.anchor.source as? LedgerEntry)?.ref ?: line }
        val read = found.isNotEmpty() && found.size == worlds && found.all { it.complete }
        val horizon = found.maxOfOrNull { it.horizon } ?: Long.MIN_VALUE
        // Strictly newer: the rows of the very millisecond a read stopped in may be only partly read.
        val lines = all.filter { it.timestamp > horizon }
        return when {
            horizon == Long.MIN_VALUE -> Found(all, read, heading)
            !query.count && fills(lines, query) -> Found(lines, read, heading)
            // A count is of what the read saw; at the walk's end the lines are left uncut and the answer says it is not whole.
            // An index walk that ran out of its steps runs out at the same row deeper down.
            query.count || atCap || found.any { it.walkedOut } -> Found(all, false, heading)
            else -> null
        }
    }

    private inner class UserWalk(
        private val world: UUID,
        private val log: BlockLog,
        private val query: LookupQuery,
        private val users: Set<UUID>,
        private val depth: Int,
        private val reach: Reach,
    ) {
        private val box = reach.box
        private val fromTs = query.fromTs()
        private val toTs = query.toTs()
        private val keeps = rowFilter(query)
        private val traders = if (reach.broken != null) emptySet() else users

        // The item reads go deeper with the block read, or a long folded run of item rows would hold the cut still.
        private val itemDepth = maxOf(query.fetch, depth)

        fun read(): Found {
            val own = ownRows()
            val slots = traderSlots()
            val thrown = thrownRows()
            val rows = own.flatMap { it.blocks }
            // A death is filed under its killer and its victim, so `u:A&B` reads the one row from both indexes.
            val entities = own.flatMap { it.entities }.distinctBy { listOf(it.x, it.y, it.z, it.timestamp, it.eventId, it.ordinal) }
            // A rollback row names whoever ran it, so the index of the one rolled back never leads to it. A pinned page reads
            // no rollback past its moment, or the marks would move.
            val until = if (query.hasUntil) query.asOf?.minus(1) ?: Long.MAX_VALUE else toTs
            val undoes = undoesAt(log, oldestAt(rows), until)
            val (entityUndoes, undoesComplete) = entityUndoesAt(log, oldestEntityAt(entities), until)
            val kept = keptItems(slots + thrown, rows)
            val items = if (query.count) kept else kept.take(depth)
            val planes = planeLines(world, rows, entities, keeps, Later(undoes, entityUndoes))
            val lines = withTwins(entryLines(wholeTransactions(ledger, items), query.asOf), planes, query.rolledBack) + planes
            val complete = own.all { it.complete } && slots.all { it.complete } && thrown.all { it.complete } && undoesComplete
            val stop = maxOf(
                stoppedByRows(own, slots + thrown),
                if (items.size < kept.size) items.minOfOrNull { it.timestamp } ?: Long.MIN_VALUE else Long.MIN_VALUE,
            )
            return Found(
                lines,
                complete,
                Ui.text(""),
                horizon = stop,
                walkedOut = (box != null || reach.broken != null) && own.any { !it.complete } ||
                    (slots + thrown).any { ranOutAt(it, stop) },
            )
        }

        private fun inBox(at: WorldBlock?) = box == null || at != null && at.world == world && box.holds(at.x, at.y, at.z)

        private fun ownRows(): List<ActorRows> {
            // `depth + 1` below tells a read that stopped short from one that came to exactly that many rows.
            val walk = if (box == null) GLOBAL_WALK else BOX_STEPS
            // Breaks of named blocks are read by the block, the players told apart in its index: a miner's own index is
            // mostly stone. Their item rows are left unread, as no break is one.
            return reach.broken?.let { states -> listOf(log.broken.rows(states, users, fromTs..toTs, depth + 1, keeps::keeps)) }
                ?: users.map { log.byActor(it, fromTs, toTs, depth + 1, walk, keeps::keeps, box, keeps::keeps) }
        }

        private fun traderSlots(): List<EntryPage> = traders.flatMap { ownHolders(it) }.map { holder ->
            holderRows(listOf(holder), fromTs..toTs, query, itemDepth) { inBox(it.spot ?: it.counterparty.block) }
        }

        private fun thrownRows(): List<EntryPage> = traders.map { user ->
            // A throw straight out of somebody's container touches none of their slots and names them only as its actor.
            // This world's only: another world's throws would use the read up.
            val here = { at: LedgerEntry -> (at.spot ?: at.holder.block).let { it?.world == world && inBox(it) } && keeps.keeps(at) }
            ledger.actorPage(user, fromTs..toTs, itemDepth, here, HOLDER_STEPS)
        }

        private fun stoppedByRows(own: List<ActorRows>, pages: List<EntryPage>): Long {
            // A read that stopped short having kept nothing says nothing of where it stopped; its `complete` tells that.
            fun stoppedAt(times: List<Long>, short: Boolean) = if (short) times.minOrNull() ?: Long.MIN_VALUE else Long.MIN_VALUE
            return maxOf(
                own.maxOfOrNull { read ->
                    val short = read.cut || read.blocks.size + read.entities.size > depth || !read.complete
                    stoppedAt(read.blocks.map { it.timestamp } + read.entities.map { it.timestamp }, short)
                } ?: Long.MIN_VALUE,
                pages.maxOfOrNull { page -> stoppedAt(page.entries.map { it.timestamp }, !page.complete) } ?: Long.MIN_VALUE,
            )
        }

        private fun keptItems(pages: List<EntryPage>, rows: List<BlockRow>): List<LedgerEntry> {
            val traded = pages.flatMap { it.entries }.filter(::tradedHere)
            return filter((traded + droppedAt(rows)).distinctBy { it.ref }, query).sortedByDescending { it.timestamp }
        }

        // Drops, pickups and eating have no position in old rows: they are kept when they left a player's own slots, as
        // CoreProtect shows them; a click between two of their own slots is not shown.
        private fun tradedHere(entry: LedgerEntry): Boolean {
            fun ownerOf(holder: Holder) = (holder as? PlayerHolder)?.uuid ?: (holder as? EntitySlot)?.uuid?.takeIf { it in users }
            val at = entry.spot ?: entry.counterparty.block
            if (at != null) return at.world == world && inBox(at)
            val mine = ownerOf(entry.counterparty)
            return box == null && (mine == null || mine != ownerOf(entry.holder))
        }

        private fun droppedAt(rows: List<BlockRow>): List<LedgerEntry> {
            // A block put down drops nothing, so only the places changed otherwise are read for what fell out.
            val broken = oldestAt(rows) { it.cause != Cause.BLK_PLAYER_PLACE && it.cause != Cause.BLK_CREATIVE_PLACE }
            return broken.takeUnless { reach.broken != null }.orEmpty().flatMap { (at, ts) ->
                holdersAt(world, at.first, at.second, at.third).flatMap {
                    ledger.holderPage(it, ts, toTs, reverse = true, limit = LATER_READ).entries
                }
            }
        }

        // For every row read rather than the page's: a line a later read loses shifts every run after it.
        private fun oldestAt(rows: List<BlockRow>, keep: (BlockRow) -> Boolean = { true }) =
            rows.filter(keep).groupBy { Triple(it.x, it.y, it.z) }.mapValues { (_, here) -> here.minOf { it.timestamp } }

        private fun oldestEntityAt(rows: List<EntityRow>) =
            rows.groupBy { Triple(it.x, it.y, it.z) }.mapValues { (_, here) -> here.minOf { it.timestamp } }
    }

    // ponytail: the newest LATER_READ rows of the place only; a rollback behind more changes than that leaves no
    // mark, and a read for rollback rows alone would walk a clock's whole history.
    private fun undoesAt(log: BlockLog, places: Map<Triple<Int, Int, Int>, Long>, toTs: Long): List<BlockRow> = places.flatMap { (at, ts) ->
        log.at(at.first, at.second, at.third, ts, toTs, limit = LATER_READ, reverse = true).filter { it.cause == Cause.ROLLBACK }
    }

    private fun entityUndoesAt(log: BlockLog, places: Map<Triple<Int, Int, Int>, Long>, toTs: Long): Pair<List<EntityRow>, Boolean> {
        val reads = places.map { (at, ts) -> log.entitiesAt(at.first, at.second, at.third, ts, toTs, MAX_ENTITY_WALK) }
        return reads.flatMap { read -> read.rows.filter { it.cause == Cause.ROLLBACK } } to reads.all { it.complete }
    }

    private fun findPlayers(query: LookupQuery): Found {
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
        val (page, readCut) = pagesOf(holders, query)
        fun owner(holder: Holder) = playerOf(holder) ?: (holder as? EntitySlot)?.uuid
        val groups = groupsOf(query.players)
        val between = page.entries.filter { entry ->
            groups.any { group -> group.all { it == owner(entry.holder) || it == owner(entry.counterparty) } }
        }
        val keeps = rowFilter(query)
        val died = { victim: UUID, row: EntityRow ->
            (row.kind == EntityKind.PLAYER_DIED || row.kind == EntityKind.TOTEM_POPPED) && row.uuid == victim && keeps.keeps(row)
        }
        val deaths = if (wantsDeaths(query)) {
            deathsOf(players, query, died) { world, rows -> planeLines(world, emptyList(), rows, keeps, Later()) }
        } else {
            Deaths(emptyList<Line>(), complete = true)
        }
        val (items, itemCut) = itemLines(between, query)
        val who = query.players.joinToString(", ")
        val horizon = maxOf(readCut, itemCut, deaths.cut)
        return Found(
            items + deaths.found,
            page.complete && deaths.complete,
            Ui.text(tr("what $who carried", "вещи $who")),
            horizon = horizon,
            walkedOut = page.spentAt(readCut, horizon),
        )
    }

    // Walking a player's whole index per world for `a:pickup` would find nothing and could only mark the
    // answer cut short. A kill is filed under its culprit's cause, an explosion or a fire too, so any cause
    // of the entity or block plane may name a death; `a:-entity` names deaths by kind with no cause.
    private fun wantsDeaths(query: LookupQuery) = query.causes?.any { it in ENTITY_PLANE_CAUSES || it in BLOCK_CAUSES } ?: true ||
        query.kinds.any { it == EntityKind.PLAYER_DIED || it == EntityKind.TOTEM_POPPED }

    internal fun resolveAll(sender: CommandSender, names: List<String>): Set<UUID>? = try {
        idsOf(names)
    } catch (refused: PfauProtectException) {
        sender.say(refused.chatText())
        null
    }

    internal fun requireKnown(names: List<String>) {
        idsOf(names)
    }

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
        return entryLines(wholeTransactions(ledger, reachable), query.asOf) to cut
    }

    // A pinned page is marked by what was given back up to its moment, as its block rows are: marked apart since, they would
    // fold otherwise than on the page before.
    private fun entryLines(entries: List<LedgerEntry>, asOf: Long? = null): List<Line> {
        val given = ledger.compensated(entries.map { it.ref }, asOf ?: Long.MAX_VALUE).keys
        return entries.map { entry ->
            val who = whoOf(entry)
            val ends = "${slotless(entry.holder)} ${slotless(entry.counterparty)}"
            val same = "i ${entry.cause} $who ${entry.itemFormId} ${entry.qty > 0} $ends"
            val places = listOfNotNull(entry.holder.block, entry.counterparty.block, entry.spot)
            val fold = Fold(same, abs(entry.qty), entry.ref in given)
            Line(entry.timestamp, entry.cause, who, fold, Anchor(places = places, source = entry)) { amount, rows, hide, _ ->
                rowView.drawMovement(entry, who, amount, hide, folded = rows > 1)
            }
        }
    }

    private fun lineOf(world: UUID, row: BlockRow, back: Boolean): Line {
        val change = rowView.blockChange(row)
        val same = "b ${row.cause} ${row.actor} ${row.confidence} ${change.sign} ${change.from} ${change.to}"
        val event = EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world)
        val anchor = Anchor(event, listOf(WorldBlock(world, row.x, row.y, row.z)), row, change.sign)
        return Line(row.timestamp, row.cause, row.actor, Fold(same, 1, back), anchor) { _, rows, _, run ->
            rowView.drawBlock(row, change, rows, run)
        }
    }

    private fun lineOf(world: UUID, row: EntityRow, back: Boolean): Line {
        val same = "e ${row.cause} ${row.actor} ${row.confidence} ${signOf(ledger, row)} ${row.kind} ${row.type}"
        val event = EventRef(row.eventId, row.x, row.y, row.z, row.timestamp, world)
        val anchor = Anchor(event, listOf(WorldBlock(world, row.x, row.y, row.z)), row)
        return Line(row.timestamp, row.cause, row.actor, Fold(same, 1, back), anchor) { _, rows, _, _ ->
            val line = rowView.drawEntity(row, rows)
            view.storyButton(world, row, rows)?.let { line.append(Component.text("  ")).append(it) } ?: line
        }
    }

    private fun blockLines(target: LookupTarget, query: LookupQuery, steps: Steps): Triple<List<Line>, Boolean, Long> {
        val log = blocks.get(target.world) ?: return Triple(emptyList(), true, Long.MIN_VALUE)
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        val radius = query.radius
        if (radius == null && query.part == Part.CONTENTS) return Triple(emptyList(), true, Long.MIN_VALUE)
        val keeps = rowFilter(query)
        val rows: List<BlockRow>
        val entities: List<EntityRow>
        var complete = true
        var cut = Long.MIN_VALUE
        if (radius == null) {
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
        // A window that ends in the past still has to say what a rollback after it put back: each place is read on
        // from the window's end, for its rollback rows alone.
        fun after(places: List<Triple<Int, Int, Int>>) =
            if (!query.hasUntil || toTs == Long.MAX_VALUE) emptyMap() else places.associateWith { toTs + 1 }
        val until = query.asOf?.minus(1) ?: Long.MAX_VALUE
        val later = undoesAt(log, after(rows.map { Triple(it.x, it.y, it.z) }), until)
        val (laterEntities, laterComplete) = entityUndoesAt(log, after(entities.map { Triple(it.x, it.y, it.z) }), until)
        // Not cut to the page: runs fold only afterwards, and a cut before them shifts every later page.
        return Triple(planeLines(target.world, rows, entities, keeps, Later(later, laterEntities)), complete && laterComplete, cut)
    }

    private class Later(val rows: List<BlockRow> = emptyList(), val entities: List<EntityRow> = emptyList())

    private fun planeLines(world: UUID, rows: List<BlockRow>, entities: List<EntityRow>, keeps: RowFilter, later: Later): List<Line> {
        val blockRows = marks.ofBlocks(world, rows, later.rows).filter { keeps.keeps(it.first) }
        val entityRows = mobMarks.ofEntities(world, entities, later.entities).filter { keeps.keeps(it.first) }
        return blockRows.map { (row, back) -> lineOf(world, row, back) } + entityRows.map { (row, back) -> lineOf(world, row, back) }
    }

    private fun read(target: LookupTarget, query: LookupQuery, steps: Steps): Pair<EntryPage, Long> {
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        val radius = query.radius
        if (radius == null) {
            val holders = holdersAt(target.world, target.x, target.y, target.z, query.part) +
                listOfNotNull(target.twin?.takeIf { query.part != Part.BLOCK }?.let { Container(it.world, it.x, it.y, it.z, 0) })
            return pagesOf(holders, query)
        }
        val keeps = rowFilter(query)
        val page = ledger.boxPage(target.world, target.box(radius), fromTs, toTs, boxWanted(query), steps, keeps::keeps)
        // The slots of a cart, a boat or a donkey stand nowhere, and the box holds none of their rows. Asked for by name they are
        // read of whichever was opened there; without a word its own row says it was changed.
        val named = query.causes.orEmpty().any { it == Cause.CONTAINER_REMOVE || it == Cause.CONTAINER_ADD }
        val carts = { row: EntityRow -> row.cause == Cause.ENTITY_CHANGED && CARRIERS.any(row.type::endsWith) }
        val opened = blocks.get(target.world)?.takeIf { named }
            ?.newestInBox(target.box(radius), fromTs, toTs, boxWanted(query), steps, { false }, carts)
        val rows = opened?.entities.orEmpty().filter(carts)
        val (inside, cut) = pagesOf(rows.map { it.uuid }.distinct().map { EntitySlot(it, 0) }, query)
        val whole = page.complete && inside.complete && opened?.complete != false
        val openedCut = if (opened?.complete != false) Long.MIN_VALUE else rows.minOfOrNull { it.timestamp } ?: Long.MIN_VALUE
        val stopped = maxOf(stoppedAt(page), cut, openedCut)
        val entries = (page.entries + inside.entries).distinctBy { it.ref }
        return EntryPage(entries, whole, walkedOut = inside.spentAt(cut, stopped)) to stopped
    }

    // Each holder apart: each stops at its own depth.
    private fun pagesOf(holders: List<Holder>, query: LookupQuery): Pair<EntryPage, Long> {
        val pages = holders.map { holderRows(listOf(it), query.fromTs()..query.toTs(), query) }
        val cut = pages.maxOfOrNull(::stoppedAt) ?: Long.MIN_VALUE
        return EntryPage(pages.flatMap { it.entries }, pages.all { it.complete }, walkedOut = pages.any { ranOutAt(it, cut) }) to cut
    }

    private fun stoppedAt(page: EntryPage) =
        if (page.complete) Long.MIN_VALUE else page.entries.minOfOrNull { it.timestamp } ?: Long.MIN_VALUE

    // Whether what stopped the lines at [horizon] is this read, [cut] short there, that gets no further however deep.
    private fun EntryPage.spentAt(cut: Long, horizon: Long) = walkedOut && cut == horizon

    // Whether that is where the lines are cut, by a read that gets no further however deep.
    private fun ranOutAt(page: EntryPage, cut: Long) = page.walkedOut && cut != Long.MIN_VALUE && stoppedAt(page) == cut

    private fun boxWanted(query: LookupQuery) = if (query.count) query.fetch else query.wanted + 1

    private fun holdersAt(world: UUID, x: Int, y: Int, z: Int, part: Part = Part.ALL): List<Holder> = listOfNotNull(
        Container(world, x, y, z, 0).takeIf { part != Part.BLOCK },
        WorldBlock(world, x, y, z).takeIf { part != Part.CONTENTS },
    )

    private fun holderRows(
        holders: List<Holder>,
        window: LongRange,
        query: LookupQuery,
        limit: Int = query.fetch,
        also: (LedgerEntry) -> Boolean = { true },
    ): EntryPage {
        val keeps = rowFilter(query)
        val pages = holders.map { holder ->
            val keep = { entry: LedgerEntry -> keeps.keeps(entry) && also(entry) }
            ledger.holderPage(holder, window.first, window.last, reverse = true, limit = limit, keep = keep, steps = HOLDER_STEPS)
        }
        return EntryPage(pages.flatMap { it.entries }, pages.all { it.complete }, walkedOut = pages.any { it.walkedOut })
    }

    private fun filter(entries: List<LedgerEntry>, query: LookupQuery): List<LedgerEntry> {
        val keeps = rowFilter(query)
        // `steal` is one element of the list like any other: a row another element takes stays, stolen or not.
        // It takes withdrawals only, so any other row `keeps` let through came from another element.
        val rest = if (query.steal) withoutSteal(query)?.let(::rowFilter) else null
        val stolen = query.stolen ?: thefts.among()
        return entries.filter {
            keeps.keeps(it) && (!query.steal || !Action.REMOVE.takes(it) || rest?.keeps(it) == true || stolen(it))
        }
    }

    private fun withoutSteal(query: LookupQuery): LookupQuery? {
        val groups = query.actions.filter { group -> allOf(group).none { Action.of(it) == Action.STEAL } }
        if (groups.isEmpty()) return null
        val named = groups.flatMap(::allOf).mapNotNull { Action.of(it) }
        return query.copy(
            causes = named.flatMap { it.reads }.toSet(),
            kinds = named.flatMap { it.kinds }.toSet(),
            actions = groups,
            steal = false,
        )
    }

    // Passed over, a mistyped player would have what they built rolled back with the rest.
    private fun requireNamed(words: List<String>) {
        val unknown = words.filterNot { Action.of(it) != null || namesThing(ledger, it) }
        if (unknown.isEmpty()) return
        val listed = unknown.joinToString(", ")
        refuse(
            Phrase(
                "exclude: names no player, item, block, entity or action: $listed",
                "exclude: – нет такого игрока, предмета, блока, сущности или действия: $listed",
            ),
        )
    }

    internal fun rowFilter(query: LookupQuery, rollback: Boolean = false): RowFilter {
        val excluded = query.excluded.flatMap(::allOf).mapNotNull { word -> idOf(word)?.let { word.lowercase() to it } }.toMap()
        requireNamed(query.excluded.flatMap(::allOf).filterNot { it.lowercase() in excluded })
        val seen = ConcurrentHashMap<UUID, Boolean>()
        return RowFilter(
            ledger,
            query,
            groupsOf(query.users),
            excluded,
            rollback,
            Known({ uuid -> seen.computeIfAbsent(uuid) { knownName(it) != null } }, ::hungBy),
        )
    }

    // The row does not say which world it is of: the frame's own id does, and it hangs where it was hung.
    private fun hungBy(row: EntityRow): UUID? = blocks.worlds.firstNotNullOfOrNull { world ->
        blocks.get(world)?.entitiesAt(row.x, row.y, row.z, 0, row.timestamp, MAX_ENTITY_WALK)?.rows
            ?.firstOrNull { it.uuid == row.uuid && it.kind == EntityKind.CREATED && it.cause != Cause.ROLLBACK }?.actor
    }

    /**
     * The other half of the double chest that stands here by the newest rows, for where the chunk is not in memory. The half put
     * down first has no row of being joined: the later one beside it says so. Nor has one of being left alone, once a blast took
     * the other: what stands there since says that.
     */
    fun twinOf(target: LookupTarget): WorldBlock? {
        val log = blocks.get(target.world) ?: return null
        fun newest(at: BlockPos) = log.at(at.x, at.y, at.z, 0, Long.MAX_VALUE, limit = 1, reverse = true).firstOrNull()

        // One this game no longer reads tells nothing.
        fun joined(at: BlockPos, row: BlockRow): BlockPos? =
            runCatching { BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, stateOf(ledger, row.stateAfter), false).blockState() }
                .getOrNull()?.let { connectedChestPos(at, it) }

        val here = BlockPos(target.x, target.y, target.z)
        val own = newest(here)
        val twin = own?.let { row ->
            joined(here, row)?.takeIf { at ->
                val since = newest(at)?.takeIf { it.isAfter(row) }
                since == null || joined(at, since) == here
            }
        } ?: Direction.Plane.HORIZONTAL.map(here::relative).firstOrNull { beside ->
            newest(beside)?.takeIf { own == null || it.isAfter(own) }?.let { joined(beside, it) } == here
        }
        return twin?.let { WorldBlock(target.world, it.x, it.y, it.z) }
    }

    internal fun chatFilter(query: LookupQuery): (ChatLine) -> Boolean = chatFilter(query, idOf)

    internal fun deaths(query: LookupQuery): Pair<List<Pair<UUID, EntityRow>>, Boolean> {
        val groups = groupsOf(query.users)
        fun died(row: EntityRow) = row.kind == EntityKind.PLAYER_DIED && groups.any { g -> g.all { it == row.uuid || it == row.actor } }
        val everyone = groups.flatten().toSet()
        val read = deathsOf(everyone, query, { _, row -> died(row) }) { world, rows -> rows.map { world to it } }
        return read.found.distinctBy { (_, row) -> row.eventId to row.uuid }.sortedByDescending { it.second.timestamp } to read.complete
    }

    // [cut] is where the first of the reads stopped, Long.MIN_VALUE where all of them went to the end.
    private class Deaths<T>(val found: List<T>, val complete: Boolean, val cut: Long = Long.MIN_VALUE)

    private fun <T> deathsOf(
        players: Collection<UUID>,
        query: LookupQuery,
        keep: (UUID, EntityRow) -> Boolean,
        lines: (UUID, List<EntityRow>) -> List<T>,
    ): Deaths<T> {
        val fromTs = query.fromTs()
        val toTs = query.toTs()
        var complete = true
        var cut = Long.MIN_VALUE
        val found = blocks.worlds.flatMap { world ->
            val log = blocks.get(world) ?: return@flatMap emptyList()
            players.flatMap { player ->
                val read = log.byActor(player, fromTs, toTs, query.wanted + 1, GLOBAL_WALK, { false }) { keep(player, it) }
                complete = complete && read.complete
                if (read.entities.size > query.wanted) cut = maxOf(cut, read.entities.minOf { it.timestamp })
                lines(world, read.entities)
            }
        }
        return Deaths(found, complete, cut)
    }

    private fun groupsOf(names: List<String>): List<Set<UUID>> = names.map { group -> allOf(group).mapNotNullTo(HashSet(), idOf) }

    // An offline player's name can come off disk, once per printed row and holder otherwise.
    // ponytail: never evicted, so a rename shows after a restart; a timed cache if that matters.
    private val names = ConcurrentHashMap<UUID, String>()

    internal fun knownName(uuid: UUID): String? = names[uuid] ?: nameOf(uuid)?.also { names[uuid] = it }
}
