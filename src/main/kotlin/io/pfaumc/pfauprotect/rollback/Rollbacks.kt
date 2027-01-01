package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.api.PreviewResult
import io.pfaumc.pfauprotect.capture.item.withContents
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.EVENT_MILLIS
import io.pfaumc.pfauprotect.command.EVENT_RADIUS
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.Lookups
import io.pfaumc.pfauprotect.command.Part
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.command.allOf
import io.pfaumc.pfauprotect.command.offThread
import io.pfaumc.pfauprotect.command.offlineName
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.command.targetOr
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BlockLog
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.RunNote
import io.pfaumc.pfauprotect.tr
import net.minecraft.world.item.ItemStack
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.sqrt

// How long a preview waits for `apply`. The world goes on changing under it, so apply reads it all
// again; this only bounds how stale the question can be.
internal const val PENDING_MILLIS = 5 * 60_000L

internal fun nameOrId(uuid: UUID): String = offlineName(uuid) ?: uuid.toString()

private val CLONED = setOf(Cause.BLK_COMMAND, Cause.CMD_CLONE_CONTAINER)

private const val NANOS_PER_MILLI = 1_000_000L

private val TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern(Ui.DATE_PATTERN).withZone(ZoneId.systemDefault())

internal fun refusalOf(query: LookupQuery): Phrase? = when {
    // A player's hands have no position, and a block or a chest undone beside them is a rollback of its own.
    query.crosses && (query.event != null || query.users.isEmpty() || query.radius != null && !query.global || !query.handsOnly) ->
        Phrase(
            "action:inventory and action:item roll back what crossed the hands of the players user: names, " +
                "wherever they were: give user:, and no radius:, event: or other action:.",
            "action:inventory и action:item откатывают то, что прошло через руки игроков из user:, " +
                "где бы они ни были: укажи user:, без radius:, event: и других action:.",
        )
    query.event != null -> narrowingRefusal(query)
    !query.hasFrom -> Phrase(
        "A rollback needs time: how far back to undo, for example time:1h.",
        "Откату нужно time: насколько назад отменять, например time:1h.",
    )
    query.players.isNotEmpty() -> Phrase(
        "player: reads what a player carries and has no place to roll back; use user:.",
        "player: читает то, что игрок несёт, и откатывать там нечего; используй user:.",
    )
    query.radius == null && !query.crosses -> Phrase(
        "A rollback needs radius: the blocks around you it covers, or user: for all they did.",
        "Откату нужен radius: сколько блоков вокруг тебя он охватывает, или user: – тогда всё, что сделал игрок.",
    )
    else -> lookupOnlyRefusal(query)
}

private fun lookupOnlyRefusal(query: LookupQuery): Phrase? = when {
    query.global && query.users.isEmpty() -> Phrase(
        "radius:global undoes what named players did; give user: as well.",
        "radius:global отменяет сделанное названными игроками; укажи и user:.",
    )
    else -> narrowingRefusal(query)
}

private fun narrowingRefusal(query: LookupQuery): Phrase? = when {
    // These narrow only what a lookup shows: a rollback would read past them and undo more, or less, than
    // the lookup it was checked against.
    query.amount != null -> Phrase(
        "amount: narrows a lookup to item rows; a rollback does not take it.",
        "amount: сужает поиск до строк предметов; откат его не принимает.",
    )
    query.rolledBack != null -> Phrase(
        "rolledback: narrows what a lookup shows; a rollback does not take it.",
        "rolledback: сужает только то, что показывает поиск; откат его не принимает.",
    )
    query.part != Part.ALL -> Phrase(
        "part: narrows what a lookup shows; a rollback does not take it.",
        "part: сужает только то, что показывает поиск; откат его не принимает.",
    )
    query.steal -> Phrase(
        "action:steal is worked out for a lookup only; roll back action:withdraw instead.",
        "action:steal вычисляется только для поиска; для отката укажи action:withdraw.",
    )
    else -> null
}

// A rollback of what players handled reads their rows in every world; this is the read that went past the limit.
private fun tooManyHands() = Refused(
    Phrase(
        "those players did more in that window than one rollback reads; narrow the time",
        "эти игроки сделали за окно больше, чем читает один откат; сузь время",
    ),
)

// A plan read a move behind a running clock takes the clock's own move for somebody's
// later change, and leaves its blocks where they stand.
private fun unfiled() = Phrase(
    "Rollback refused: a running clock could not file the moves it held back in time, " +
        "and the journal would be read a move behind; try again.",
    "Откат отклонён: работающие часы не успели дописать отложенные ходы, " +
        "и журнал прочитался бы с отставанием на ход; попробуй ещё раз.",
)

private class Refusal(val why: Phrase, val hint: String? = null)

/**
 * The query as [sender] may read it, and the target labelled the way their heading says it: a token for someone
 * hidden from coordinates.
 */
internal fun previewAsk(sender: CommandSender, target: LookupTarget, query: LookupQuery): Pair<LookupQuery, LookupTarget> {
    val asked = query.copy(hide = Places.hidden(sender))
    return asked to asked.targetOr(target)
}

/** Where a rollback looks and between what moments, and how its heading says that. */
private class Span(val from: Long, val to: Long, val at: LookupTarget, val radius: Int?, val where: Phrase) {
    fun saw(run: RunNote) = run.start <= to && (run.end == 0L || run.end >= from)
}

// One event: a second either side of it, around where it happened. A window that ends in the
// past, an event's or a span's, treats what came after as somebody's later change, which stops it.
private fun spanOf(target: LookupTarget, query: LookupQuery, now: Long): Span {
    val event = query.event ?: return windowOf(target, query, now)
    val world = event.world ?: target.world
    val place = placeText(world, event.x, event.y, event.z, query.hide)
    val at = LookupTarget(world, event.x, event.y, event.z, "event ${event.id} at $place")
    val where = Phrase(at.label, "событие ${event.id} в $place")
    return Span(event.at - EVENT_MILLIS, event.at + EVENT_MILLIS, at, query.radius ?: EVENT_RADIUS, where)
}

/**
 * This for the other ends of what a `/clone … move` carried. One event is asked for by a number the other end's rows do not
 * have: there it is what a command did within the window of the event, or what a rollback did where one is undone.
 */
internal fun LookupQuery.forHalves(): LookupQuery =
    if (event == null) this else copy(event = null, causes = causes?.takeIf { Cause.ROLLBACK in it } ?: CLONED)

// A rollback files each chunk as it gets to it: of one the window cuts through, the other ends may be on the far side of the cut.
internal fun RocksItemLog.wholeRuns(from: Long, to: Long): LongRange {
    val cut = runsAt(from) + runsAt(to)
    val ends = cut.map { if (it.end == 0L) Long.MAX_VALUE else it.last }
    return (cut.map { it.start } + from).min()..(ends + to).max()
}

/**
 * Reads what was done within the [window] at the other halves of what stands across the edge of a rollback. Where an earlier
 * rollback the window cuts through wrote there on the far side of the cut, that is read by its [runs]: whole.
 */
internal class OtherHalves(
    private val ledger: RocksItemLog,
    private val reader: RollbackReader,
    private val window: LongRange,
    private val runs: LongRange,
    private val keeps: RowFilter,
) {
    private val past = listOf(runs.first until window.first, window.last + 1..runs.last).filterNot { it.isEmpty() }

    /** All of [spots] are of the world of [log]. */
    fun at(log: BlockLog, spots: Set<WorldBlock>): Reading? {
        val (cut, whole) = spots.partition { spot -> past.any { undoneThere(log, spot, it) } }
        val read = listOf(whole to Within(window), cut to Within(runs, own = window)).filter { it.first.isNotEmpty() }
            .map { (there, within) -> reader.at(there.first().world, there.toSet(), within, keeps, halves = true) }
        return read.firstOrNull { it is Refused } ?: read.filterIsInstance<Planned>().reduceOrNull(Planned::with)
    }

    // Of a chest that stood there as it was before, only what is in it was put back.
    private fun undoneThere(log: BlockLog, spot: WorldBlock, span: LongRange): Boolean {
        val chest = Container(spot.world, spot.x, spot.y, spot.z, 0)
        return log.at(spot.x, spot.y, spot.z, span.first, span.last, WALKS.last(), reverse = true).any { it.cause == Cause.ROLLBACK } ||
            ledger.holderPage(chest, span.first, span.last, limit = 1, keep = { it.cause == Cause.ROLLBACK }, steps = WALKS.last())
                .entries.isNotEmpty()
    }
}

private fun windowOf(target: LookupTarget, query: LookupQuery, now: Long): Span {
    val from = query.fromTs(now)
    val to = minOf(query.toTs(now), now)
    val sinceFrom = TIME_FORMAT.format(Instant.ofEpochMilli(from))
    val sinceTo = if (query.hasUntil) TIME_FORMAT.format(Instant.ofEpochMilli(to)) else null
    val since = Phrase(sinceFrom + sinceTo?.let { " until $it" }.orEmpty(), sinceFrom + sinceTo?.let { " до $it" }.orEmpty())
    val names = query.users.joinToString(", ")
    val where = when {
        query.crosses -> Phrase(
            "what crossed the hands of $names since ${since.en}",
            "что прошло через руки $names, с ${since.ru}",
        )
        query.global -> Phrase("everything $names did since ${since.en}", "всё, что сделал $names, с ${since.ru}")
        else -> Phrase(
            "${query.radius} blocks around ${target.label} since ${since.en}",
            "${query.radius} блоков вокруг ${target.label} с ${since.ru}",
        )
    }
    return Span(from, to, target, query.radius, where)
}

/** The ledger and the block logs as a rollback reads them: whole, with nothing on its way to them left out. */
class Journal(
    val ledger: RocksItemLog,
    val blocks: BlockLogs,
    // Around every reading: what the captures hold back from the journal is filed first, and nothing more
    // is held back until the reading is done. False when some of it could not be filed in time.
    private val holdStill: () -> Boolean,
    private val letGo: () -> Unit,
) {
    // The writers run on threads of their own, and what they still hold is history the
    // rollback would not see; so is a clock's move held back.
    /** Null, with nothing read, when what was held back could not be filed in time. */
    internal fun <T : Any> read(reading: () -> T): T? = try {
        if (holdStill()) {
            ledger.drain()
            blocks.drain()
            reading()
        } else {
            null
        }
    } finally {
        letGo()
    }
}

/**
 * `/pp rollback`, `apply` and `cancel`. A rollback is previewed first and applied on a second word; the
 * preview is the same reading run against the world without touching it, and apply reads it all again.
 */
class Rollbacks(
    private val plugin: Plugin,
    private val journal: Journal,
    private val lookups: Lookups,
    private val runner: Runner,
    codec: ItemFormCodec,
) {
    private val ledger = journal.ledger
    private val slot = RollbackSlot()
    private val reader = RollbackReader(
        ledger,
        journal.blocks,
        itemOf = { form, damage, at -> withContents(ledger, codec, form, damage, at) },
        formOf = { item -> ledger.forms.lookup(codec.encode(ItemStack(item)).form) },
    )
    val ghosts: Ghosts get() = runner.ghosts

    /** Before the ledger closes: what was settled with players goes on record. */
    fun close() = runner.close()

    /**
     * [done] hears what the preview would do once it has read it, or why it was refused; a preview waiting for
     * apply is said to lapse [PENDING_MILLIS] after it was read.
     */
    fun preview(sender: CommandSender, where: LookupTarget, wanted: LookupQuery, done: (PreviewResult) -> Unit = {}) {
        // The one place that decides what the sender may read: the heading and every later line of this rollback,
        // apply included (the slot keeps what was asked here), come off this query and target.
        val (query, target) = previewAsk(sender, where, wanted)
        val key = keyOf(sender)
        // The one before is not to be applied any more, whether this one comes to be shown or is refused.
        hide(sender)
        refusalOf(query)?.let {
            slot.drop(key)
            sender.say(it.text)
            done(PreviewResult("refused", it.en))
            return
        }
        val asked = slot.preview(key, target, query)
        // Once: a failure after the counts were told must not take them back.
        val told = AtomicBoolean()
        val answer = { result: PreviewResult ->
            if (told.compareAndSet(false, true)) done(settled(key, asked, result))
        }
        run(Ask(sender, target, asked.query, apply = false, Ends(done = answer, wanted = { slot.waits(key, asked) })))
    }

    private fun settled(key: String, asked: Asked, result: PreviewResult): PreviewResult {
        if (result.blocks == null) {
            slot.failed(key, asked)
            return result
        }
        return slot.ready(key, asked)?.let { result.copy(expiresAt = it + PENDING_MILLIS) } ?: DROPPED
    }

    /** When the preview of [player] waiting for apply was asked, or null when none waits. */
    fun pendingSince(player: UUID): Long? = slot.pendingAt(player.toString())

    fun applyPreview(sender: CommandSender) {
        when (val taken = slot.take(keyOf(sender))) {
            Taking.NothingPending -> sender.say(
                tr(
                    "Nothing to apply: preview a rollback with /pp rollback first.",
                    "Нечего применять: сначала предпросмотр через /pp rollback.",
                ),
            )
            Taking.Reading -> sender.say(
                tr(
                    "The preview is still being read; apply once it has reported.",
                    "Предпросмотр ещё читается; примени, когда он отчитается.",
                ),
            )
            Taking.Busy -> sender.say(
                tr(
                    "Another rollback or a purge is still running; apply again once it has reported.",
                    "Ещё идёт другой откат или очистка; примени снова, когда они отчитаются.",
                ),
            )
            is Taking.Started -> {
                val tellReal = (sender as? Player)?.let(ghosts::takeDown)
                // The permission may have been taken away since the preview: the place and filters stay, the heading is drawn again.
                val (query, target) = previewAsk(sender, taken.asked.target, taken.asked.query)
                val release: () -> Unit = {
                    slot.turn.release(taken.at)
                    tellReal?.invoke()
                }
                run(Ask(sender, target, query, apply = true, Ends(release, turn = Running(slot.turn, taken.at))))
            }
        }
    }

    fun runningSince(): Long? = slot.turn.runningSince()

    /** Whether a rollback runs, or a purge: another purge has to wait. */
    fun busy(): Boolean = slot.turn.busy()

    /** [work] with no rollback beside it; false, and nothing done, while one runs. */
    fun alone(work: () -> Unit): Boolean {
        val held = slot.turn.hold() ?: return false
        try {
            work()
        } finally {
            slot.turn.release(held)
        }
        return true
    }

    fun cancelPreview(sender: CommandSender) {
        if (slot.drop(keyOf(sender))) {
            hide(sender)
            return sender.say(tr("Rollback preview dropped.", "Предпросмотр отката сброшен."))
        }
        if (slot.turn.stop()) {
            return sender.say(
                tr(
                    "Stopping the rollback that runs now: the chunks it has not reached yet stay as they are.",
                    "Останавливаю идущий откат: чанки, до которых он не дошёл, останутся как есть.",
                ),
            )
        }
        sender.say(tr("No rollback preview to drop.", "Нет предпросмотра отката."))
    }

    private fun keyOf(sender: CommandSender) = (sender as? Player)?.uniqueId?.toString() ?: sender.name

    private fun run(ask: Ask) {
        val target = ask.target
        plugin.offThread(ask.sender, "the rollback at ${target.label} failed", Texts.rollbackFailed) {
            // From before the read, which on a long window is most of the time a rollback takes.
            val began = System.nanoTime()
            Debug.log { "rollback ${if (ask.apply) "apply" else "preview"} by ${ask.sender.name} at ${target.label}: ${ask.query}" }
            var handed = false
            try {
                read(ask, began)?.let { runner.start(ask, it) }
                handed = true
            } finally {
                if (!handed) {
                    ask.done(PreviewResult("refused", Texts.ROLLBACK_FAILED_EN))
                    ask.release()
                }
            }
        }
    }

    // What there is to do; null when it was refused, and the asker told why.
    private fun read(ask: Ask, began: Long): Found? {
        val query = ask.query
        val (users, keeps) = named(ask) { lookups.idsOf(query.users) to lookups.rowFilter(query, rollback = true) } ?: return null
        val span = spanOf(ask.target, query, System.currentTimeMillis())
        Debug.log { "  users $users, window ${span.from}..${span.to}, radius ${span.radius} around ${span.at.label}" }
        val read = journal.read {
            val (undone, partly) = undoneHands(query, span, keeps)
            val there = lookups.rowFilter(query.forHalves(), rollback = true)
            val within = span.from..span.to
            val runs = if (query.causes?.contains(Cause.ROLLBACK) == true) ledger.wholeRuns(span.from, span.to) else within
            val others = OtherHalves(ledger, reader, within, runs, there)
            val halves = Halves { world, spots -> journal.blocks.get(world)?.let { others.at(it, spots) } }
            Read(handsOf(query, span, users, keeps), undone, partly, halves.joined(readingsOf(query, span, users, keeps)))
        }
        val refusal = if (read == null) Refusal(unfiled()) else refusalIn(read, query, span.radius)
        Debug.log { "  read in ${(System.nanoTime() - began) / NANOS_PER_MILLI} ms" }
        if (refusal != null) ask.refuse(refusal.why, refusal.hint)
        return read?.takeIf { refusal == null }?.let {
            val plans = it.readings.filterIsInstance<Planned>()
            val leftBefore = if (ask.apply || users.isEmpty()) 0 else reader.leftByThemBefore(plans, users, span.from)
            Found(span.where, span.from, plans, Crossed(it.hands.filterNotNull().flatten(), it.undone, it.partly), leftBefore, began)
        }
    }

    // What came of one reading: a null among the hands is a player who did more than one rollback reads.
    private class Read(val hands: List<List<HandMove>?>, val undone: List<HandNote>, val partly: Int, val readings: List<Reading>)

    private fun refusalIn(read: Read, query: LookupQuery, radius: Int?): Refusal? {
        val hands = read.hands
        val readings = read.readings
        val positions = readings.sumOf { (it as? Planned)?.positions ?: 0 }
        val limit = Settings.maxRollbackPositions
        val refused = if (null in hands) tooManyHands() else readings.firstNotNullOfOrNull { it as? Refused }
        Debug.log { "  ${readings.size} worlds, $positions positions, ${refused?.reason?.let { "refused: $it" } ?: "limit $limit"}" }
        val over = refused ?: tooMany(positions).takeIf { positions > limit } ?: return null
        val around = query.event == null && !query.global
        return Refusal(
            Phrase("Rollback refused: ${over.phrase.en}.", "Откат отклонён: ${over.phrase.ru}."),
            over.positions?.takeIf { around }?.let { cutUp(it, radius) },
        )
    }

    // A word that names nobody and nothing is said to the asker, not run over.
    private fun <T> named(ask: Ask, read: () -> T): T? = try {
        read()
    } catch (unknown: PfauProtectException) {
        ask.refuse(Phrase(unknown.message.orEmpty(), unknown.ru))
        null
    }

    // What crossed each player's hands, for a rollback of that; a null is one who did more than it reads.
    private fun handsOf(query: LookupQuery, span: Span, users: Set<UUID>, keeps: RowFilter): List<List<HandMove>?> {
        if (!query.crosses) return emptyList()
        val crossings = query.actions.flatMap(::allOf).mapNotNull { Action.of(it)?.crossing }
        val reader = HandReader(
            ledger,
            span.from..span.to,
            users,
            crossings.any { it.inward },
            crossings.any { it.outward },
            keeps::keeps,
        )
        return users.map(reader::movesOf)
    }

    // What the earlier rollbacks asked for gave back to players or took from them, by where that happened: no row at a place
    // says so. Each is undone whole: how many are not, for moving what is not asked for as well, is told beside them.
    private fun undoneHands(query: LookupQuery, span: Span, keeps: RowFilter): Pair<List<HandNote>, Int> {
        if (query.crosses || query.event != null || !keeps.keepsRollbacks) return emptyList<HandNote>() to 0
        val runs = ledger.runs().filter(span::saw).filter { !keeps.namesUsers || it.actor?.let(keeps::names) == true }
        val box = span.radius?.takeIf { !query.global }?.let(span.at::box)?.let { if (keeps.namesUsers) it.column() else it }
        // What lay in a world that is not open now cannot be put down there: that waits till it is.
        val open = journal.blocks.worlds
        val inside = { at: WorldBlock? ->
            if (box == null) at == null || at.world in open else at?.world == span.at.world && box.holds(at.x, at.y, at.z)
        }
        val notes = runs.flatMap { run -> ledger.handsOf(run.start).filter { inside(it.spot) }.map { it to run.actor } }
        if (query.included.isEmpty() && query.excluded.isEmpty()) return notes.map { it.first } to 0
        val forms = formsMoved(ledger, notes.map { it.first })
        val kept = notes.map { (note, actor) -> note to keeps.keepsMoved(actor, forms.getValue(note)) }
        // One undone already is not left as it is: nothing of it stands.
        val partly = kept.filter { it.second == null }.map { it.first.mark }
        return kept.filter { it.second == true }.map { it.first } to partly.count(ledger.compensated(partly)::containsKey)
    }

    private fun readingsOf(query: LookupQuery, span: Span, users: Set<UUID>, keeps: RowFilter): List<Reading> {
        if (query.crosses) return emptyList()
        if (query.global) return everywhere(users, span, keeps)
        val at = span.at
        val radius = checkNotNull(span.radius) { "a rollback around a place was asked without a radius" }
        // The whole height of the square: a rollback of named players touches only their rows, and lava
        // they poured thirty blocks over the house is part of what burnt it. Without names it stays a
        // cube, so somebody else's build high above is not undone with it.
        val box = at.box(radius).let { if (users.isEmpty()) it else it.column() }
        return listOf(reader.around(at.world, box, span.from, span.to, keeps))
    }

    // Every loaded world, read at the positions the players' rows stand at.
    private fun everywhere(users: Set<UUID>, span: Span, keeps: RowFilter): List<Reading> {
        val touched = reader.touchedBy(users, span.from, span.to)
        Debug.log {
            val counts = touched?.mapValues { it.value.size }
            "  positions the players touched: ${counts ?: "more than $MAX_ROLLBACK_ROWS rows, refused"}"
        }
        if (touched == null) return listOf(tooManyHands())
        return touched.map { (world, positions) -> reader.at(world, positions, Within(span.from..span.to), keeps) }
    }

    // How to go over a square of too many positions piece by piece.
    private fun cutUp(positions: Int, radius: Int?): String? {
        if (radius == null) return null
        val pieces = ceil(sqrt(positions.toDouble() / Settings.maxRollbackPositions)).toInt()
        val side = Math.ceilDiv(2 * radius + 1, pieces)
        return tr(
            "  cut it into $pieces×$pieces squares: radius:${side / 2} around points $side apart.",
            "  раздели на квадраты $pieces×$pieces: radius:${side / 2}, центры шагом $side.",
        )
    }

    private fun hide(sender: CommandSender) {
        (sender as? Player)?.let(ghosts::hide)
    }
}
