package io.pfaumc.pfauprotect.command

import com.mojang.brigadier.LiteralMessage
import com.mojang.brigadier.StringReader
import com.mojang.brigadier.arguments.ArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType
import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.argument.CustomArgumentType
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.SECONDS_PER_UNIT
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.UNKNOWN_PLACE
import io.pfaumc.pfauprotect.tr
import org.bukkit.Bukkit
import org.bukkit.Material
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.jvm.optionals.getOrNull

// The longest span, in seconds, whose milliseconds still fit a Long.
private const val MAX_SPAN_SECONDS = Long.MAX_VALUE / 1000

private val GLOBAL_WORDS = setOf("global", "none", "off", "false", "-1")
private val TIME_EXAMPLES = listOf("10m", "1h", "6h", "1d", "3d", "1w", "12:00-13:00")
private val RADIUS_EXAMPLES = listOf("0", "5", "10", "20", "50", "global")
private val LIMIT_EXAMPLES = listOf("10", "25", "50", "100")

// Rebuilt per keystroke otherwise: completion is asked for candidates on every character typed.
// Lazy because reading the material registry needs a running server, and parsing does not.
private val ITEM_NAMES: List<String> by lazy { Material.entries.filter { it.isItem }.map { it.key.key } }

// A block plane row names a block, and plenty of blocks are no item (fire, a liquid, a piston head),
// so completion offers those too or the rows about them cannot be asked for.
private val BLOCK_NAMES: List<String> by lazy {
    Material.entries.filter { it.isBlock && !it.isItem }.map { it.key.key }
}

private val DURATION = Regex("(\\d+)(mo|[ymwdhs])")

// Brigadier tells the player these itself, past say(): each is worded in the language asked for as it is made.
private fun said(text: String) = LiteralMessage(text)

private val UNKNOWN_PARAMETER = DynamicCommandExceptionType {
    said(tr("unknown parameter '$it:', expected one of ${Param.help}", "неизвестный параметр '$it:'; ожидается один из: ${Param.help}"))
}
private val EMPTY_VALUE = DynamicCommandExceptionType { said(tr("'$it:' has no value", "у '$it:' нет значения")) }
private val BAD_TIME = DynamicCommandExceptionType {
    said(
        tr(
            "'$it' is not a time, expected 1h, 2h-1h, 14:00, 03.11 or 03.11_14:00-03.11_18:00",
            "'$it' – не время; ожидается 1h, 2h-1h, 14:00, 03.11 или 03.11_14:00-03.11_18:00",
        ),
    )
}
private val BAD_RADIUS = DynamicCommandExceptionType {
    said(
        tr(
            "'$it' is not a radius, expected 0 to ${Settings.maxRadius} blocks or 'global'",
            "'$it' – не радиус; ожидается от 0 до ${Settings.maxRadius} блоков или 'global'",
        ),
    )
}
private val BAD_ACTION = DynamicCommandExceptionType {
    said(
        tr(
            "'$it' is not an action, expected one of ${Action.names.joinToString(" ")}",
            "'$it' – не действие; ожидается одно из: ${Action.names.joinToString(" ")}",
        ),
    )
}
private val BAD_PAGE = DynamicCommandExceptionType {
    said(tr("'$it' is not a page number between 1 and $MAX_PAGE", "'$it' – не номер страницы от 1 до $MAX_PAGE"))
}
private val BAD_YES_NO = DynamicCommandExceptionType { said(tr("'$it' is neither yes nor no", "'$it' – ни 'yes', ни 'no'")) }
private val BAD_AMOUNT = DynamicCommandExceptionType {
    said(
        tr(
            "'$it' is not an amount, expected 5, >=5, <10 or 5-10",
            "'$it' – не количество; ожидается 5, >=5, <10 или 5-10",
        ),
    )
}
private val BAD_EVENT = DynamicCommandExceptionType {
    said(
        tr(
            "'$it' is not an event, click a lookup line to fill one in",
            "'$it' – не событие; нажми на строку поиска, чтобы подставить его",
        ),
    )
}
private val UNKNOWN_FLAG = DynamicCommandExceptionType {
    said(
        tr(
            "unknown flag '$it', expected #count, #sum or #all",
            "неизвестный флаг '$it'; ожидается #count, #sum или #all",
        ),
    )
}
private val BAD_POSITION = DynamicCommandExceptionType {
    said(tr("'$it' is not a position, expected x,y,z", "'$it' – не позиция; ожидается x,y,z"))
}
private val BAD_MOMENT = DynamicCommandExceptionType {
    said(tr("'$it' is not a moment; the page buttons fill it in", "'$it' – не момент времени; его подставляют кнопки страниц"))
}

private val BAD_PART = DynamicCommandExceptionType {
    said(tr("'$it' is not a part, expected part:block or part:contents", "'$it' – не часть; ожидается part:block или part:contents"))
}
private val STEAL_EXCLUDED = DynamicCommandExceptionType {
    said(
        tr(
            "'$it': a theft is worked out for each withdrawal, so exclude:steal is not taken; use exclude:withdraw instead",
            "'$it': кражу вычисляют для каждого изъятия отдельно, поэтому exclude:steal не принимается; вместо него exclude:withdraw",
        ),
    )
}
private val CHAT_ONLY_ACTION = DynamicCommandExceptionType {
    said(tr("'$it' is a half of chat, which only /pp chat reads", "'$it' – половина чата, её читает только /pp chat"))
}
private val BAD_LIMIT = DynamicCommandExceptionType {
    said(tr("'$it' is not a row count between 1 and $MAX_LIMIT", "'$it' – не число строк от 1 до $MAX_LIMIT"))
}

fun parseLookupQuery(input: String, now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()), chat: Boolean = false): LookupQuery =
    parseLookupQuery(StringReader(input), now, chat)

// Walks the caller's reader so every exception carries the real cursor and the client underlines the offending token.
// `chat` is for /pp chat: elsewhere the halves of chat are refused, since neither plane has rows of them.
fun parseLookupQuery(reader: StringReader, now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()), chat: Boolean = false): LookupQuery {
    var query = LookupQuery(words = reader.remaining)
    // The `time:` value as typed: `asof:` may come after it, and the moment it names is resolved against that.
    var rawTime: String? = null
    while (true) {
        while (reader.canRead() && reader.peek() == ' ') reader.skip()
        if (!reader.canRead()) {
            // Page buttons ask again with `asof:` pinned: `t:14:00` typed at 13:59 is yesterday's, and must stay so at 14:01.
            val pinned = query.asOf?.let { Instant.ofEpochMilli(it).atZone(now.zone) } ?: now
            val timed = rawTime?.let { raw ->
                timeSpanOrNull(raw, pinned)?.let { query.withSpan(it) }
            } ?: query
            return timed.userEverywhere()
        }
        val tokenStart = reader.cursor
        while (reader.canRead() && reader.peek() != ' ') reader.skip()
        val token = reader.string.substring(tokenStart, reader.cursor)
        if (token.startsWith("#")) {
            query = when (token.lowercase()) {
                "#count", "#sum", "#summary" -> query.copy(count = true)
                "#all", "#nogroup" -> query.copy(all = true)
                else -> {
                    reader.cursor = tokenStart
                    throw UNKNOWN_FLAG.createWithContext(reader, token)
                }
            }
            continue
        }
        val colon = token.indexOf(':')
        // A bare word is a player, as CoreProtect reads `/co rollback Notch t:1d`; a misspelt
        // parameter then fails as an unknown player rather than passing as a filter.
        if (colon < 0) {
            if (values(token).isEmpty()) {
                reader.cursor = tokenStart
                throw EMPTY_VALUE.createWithContext(reader, token)
            }
            query = query.copy(users = query.users + values(token))
            continue
        }
        val key = token.substring(0, colon).lowercase()
        val value = token.substring(colon + 1)
        val param = Param.of(key)
        if (param == null) {
            reader.cursor = tokenStart
            throw UNKNOWN_PARAMETER.createWithContext(reader, key)
        }
        val valueStart = tokenStart + colon + 1
        // Separators alone are no value: `u:&` read as no list at all would leave a rollback every row of its radius.
        // In `filter:` a comma is text.
        val terms = if (param == Param.FILTER) allOf(value) else value.split(',', '&').filter { it.isNotBlank() }
        if (terms.isEmpty()) {
            reader.cursor = valueStart
            throw EMPTY_VALUE.createWithContext(reader, key)
        }
        reader.cursor = valueStart
        query = when (param) {
            Param.USER -> query.copy(users = query.users + values(value))
            Param.PLAYER -> query.copy(players = query.players + values(value))
            Param.TIME -> timeSpanOrNull(value, now)?.let {
                rawTime = value
                query.withSpan(it)
            } ?: fail(reader, BAD_TIME, value)
            Param.RADIUS -> query.copy(radius = radiusOrNull(value) ?: fail(reader, BAD_RADIUS, value))
            Param.ACTION -> {
                val named = actions(reader, valueStart, value, chat)
                query.copy(
                    causes = (query.causes ?: emptySet()) + named.flatMap { it.reads },
                    kinds = query.kinds + named.flatMap { it.kinds },
                    steal = query.steal || Action.STEAL in named,
                    actions = query.actions + values(value),
                )
            }
            Param.INCLUDE -> query.copy(included = query.included + values(value))
            // A theft is worked out by reading who put the container down, not from the row itself, so leaving
            // it out could only leave out every withdrawal.
            Param.EXCLUDE -> if (value.split(',', '&').any { Action.of(it) == Action.STEAL }) {
                fail(reader, STEAL_EXCLUDED, value)
            } else {
                query.copy(excluded = query.excluded + values(value))
            }
            Param.LIMIT -> query.copy(rows = limitOrNull(value) ?: fail(reader, BAD_LIMIT, value))
            Param.PAGE -> query.copy(page = value.toIntOrNull()?.takeIf { it in 1..MAX_PAGE } ?: fail(reader, BAD_PAGE, value))
            Param.ROLLEDBACK -> query.copy(rolledBack = yesNoOrNull(value) ?: fail(reader, BAD_YES_NO, value))
            Param.AMOUNT -> query.copy(amount = amountOrNull(value) ?: fail(reader, BAD_AMOUNT, value))
            Param.EVENT -> query.copy(event = EventRef.parse(value) ?: fail(reader, BAD_EVENT, value))
            Param.FILTER -> query.copy(filter = value)
            Param.AT -> (positionOrNull(value) ?: fail(reader, BAD_POSITION, value)).let { query.copy(at = Triple(it.x, it.y, it.z), atWorld = it.world) }
            Param.ASOF -> query.copy(asOf = value.toLongOrNull()?.takeIf { it > 0 } ?: fail(reader, BAD_MOMENT, value))
            Param.PART -> query.copy(part = Part.entries.firstOrNull { it.word == value.lowercase() } ?: fail(reader, BAD_PART, value))
        }
        reader.cursor = tokenStart + token.length
    }
}

private fun fail(reader: StringReader, type: DynamicCommandExceptionType, value: String): Nothing =
    throw type.createWithContext(reader, value)

// `,` is either, `&` is all of them in one row (`u:A&B,C`); each element keeps its `&` and whoever reads the list splits it with allOf.
private fun values(value: String): List<String> =
    value.split(',').map { allOf(it).joinToString("&") }.filter { it.isNotEmpty() }

private fun actions(reader: StringReader, valueStart: Int, value: String, chat: Boolean): List<Action> {
    val found = mutableListOf<Action>()
    var offset = valueStart
    for (name in value.split(',', '&')) {
        if (name.isNotBlank()) {
            val action = Action.of(name)
            if (action == null || !chat && action in CHAT_ONLY) {
                reader.cursor = offset
                throw (if (action == null) BAD_ACTION else CHAT_ONLY_ACTION).createWithContext(reader, name)
            }
            found += action
        }
        offset += name.length + 1
    }
    return found
}

// `world` is only there for a token, which names its own; plain x,y,z is read in the command's world.
internal class Spot(val world: UUID?, val x: Int, val y: Int, val z: Int)

internal fun positionOrNull(value: String): Spot? {
    if (Places.looksLikeToken(value)) return Places.decode(value)?.let { Spot(it.world, it.x, it.y, it.z) }
    return value.split(',').takeIf { it.size == 3 }?.map { it.toIntOrNull() ?: return null }?.let { (x, y, z) -> Spot(null, x, y, z) }
}

private fun yesNoOrNull(value: String): Boolean? = when (value.lowercase()) {
    "yes", "true", "y", "1" -> true
    "no", "false", "n", "0" -> false
    else -> null
}

/** `5`, `>=5`, `>5`, `<=10`, `<10` or `5-10`, as the range of amounts it allows. */
internal fun amountOrNull(value: String): IntRange? {
    fun n(text: String) = text.toIntOrNull()?.takeIf { it >= 0 }
    return when {
        value.startsWith(">=") -> n(value.drop(2))?.let { it..Int.MAX_VALUE }
        value.startsWith(">") -> n(value.drop(1))?.let { it + 1..Int.MAX_VALUE }
        value.startsWith("<=") -> n(value.drop(2))?.let { 0..it }
        value.startsWith("<") -> n(value.drop(1))?.let { 0 until it }
        '-' in value -> value.split('-').takeIf { it.size == 2 }?.let { (a, b) -> n(a)?.let { x -> n(b)?.let { y -> x..y } } }
        else -> n(value)?.let { it..it }
    }
}

/** A time span: `2h` back to now, or `2h-1h` (either way round) from two hours ago to one. */
internal fun spanOrNull(value: String): Pair<Long, Long?>? {
    val ends = value.split('-')
    if (ends.size == 1) return durationOrNull(value)?.let { it to null }
    if (ends.size != 2) return null
    val a = durationOrNull(ends[0]) ?: return null
    val b = durationOrNull(ends[1]) ?: return null
    return if (a == b) null else maxOf(a, b) to minOf(a, b)
}

/** Both ends of a `time:` value, each end either relative (seconds back) or absolute (epoch millis). */
internal data class TimeSpan(
    val secondsBack: Long? = null,
    val secondsUntil: Long? = null,
    val fromMillis: Long? = null,
    val untilMillis: Long? = null,
)

// One end as typed: where it falls (a date alone: its start), and what it stands for as the near end.
// [today] is the same clock time taken today, kept when it was ahead of now and so taken as yesterday.
private class End(val at: Long, val relative: Long?, val nearAt: Long, val today: End? = null, val wholeDay: Boolean = false)

private val DATE = Regex("""(\d{1,2})\.(\d{1,2})(?:\.(\d{4}))?""")
private val CLOCK = Regex("""(\d{1,2}):(\d{2})(?::(\d{2}))?""")

private fun endOrNull(text: String, now: ZonedDateTime): End? {
    durationOrNull(text)?.let { return End(now.toInstant().toEpochMilli() - it * 1000, it, 0) }
    val parts = text.split('_')
    if (parts.size > 2) return null
    val date = parts.firstOrNull()?.takeIf { '.' in it }
    val clock = parts.getOrNull(if (date != null) 1 else 0)
    if (date == null && clock == null || parts.size == 2 && (date == null || clock == null)) return null
    try {
        val time = if (clock == null) null else CLOCK.matchEntire(clock)?.let { LocalTime.of(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].ifEmpty { "0" }.toInt()) } ?: return null
        val zone = now.zone
        fun at(day: LocalDate) = day.atTime(time ?: LocalTime.MIDNIGHT).atZone(zone)
        val day = if (date == null) now.toLocalDate() else DATE.matchEntire(date)?.let { m ->
            // No year: this year, or last if that lands ahead of now.
            m.groupValues[3].takeIf { it.isNotEmpty() }?.let { LocalDate.of(it.toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt()) }
                ?: LocalDate.of(now.year, m.groupValues[2].toInt(), m.groupValues[1].toInt()).let { d ->
                    if (at(d).isAfter(now)) LocalDate.of(now.year - 1, d.monthValue, d.dayOfMonth) else d
                }
        } ?: return null
        // A clock time alone: today, or yesterday if that is still ahead.
        val ahead = date == null && at(day).isAfter(now)
        val moment = at(if (ahead) day.minusDays(1) else day)
        val start = moment.toInstant().toEpochMilli()
        // A date without a time is the whole day, a time without seconds its whole minute: as the near end it
        // stops at their last millisecond, so `t:14:00-14:05` takes what happened at 14:05:30.
        val whole = when {
            time == null -> 24 * 3600_000L
            CLOCK.matchEntire(clock!!)!!.groupValues[3].isEmpty() -> 60_000L
            else -> 1L
        }
        val nearAt = start + whole - 1
        val today = at(day).toInstant().toEpochMilli().takeIf { ahead }?.let { End(it, null, it + whole - 1) }
        return End(start, null, nearAt, today, wholeDay = time == null)
    } catch (_: DateTimeException) {
        return null
    }
}

/** A `time:` value: durations as [spanOrNull] reads them, or clock times and dates in the server's zone, alone or mixed. */
internal fun timeSpanOrNull(value: String, now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())): TimeSpan? {
    spanOrNull(value)?.let { (back, until) -> return TimeSpan(secondsBack = back, secondsUntil = until) }
    val ends = value.split('-').map { endOrNull(it, now) ?: return null }
    if (ends.size == 1) {
        val end = ends[0]
        return TimeSpan(fromMillis = end.at, untilMillis = end.nearAt.takeIf { end.wholeDay })
    }
    if (ends.size != 2) return null
    // `t:00:24-00:29` at 00:27 runs to a minute still ahead, not from yesterday's 00:29: an end typed second that is ahead of
    // now stays today when that keeps it after the first.
    val second = ends[1].today?.takeIf { it.at > ends[0].at } ?: ends[1]
    if (ends[0].at == second.at) return null
    val (far, near) = listOf(ends[0], second).sortedBy { it.at }
    return TimeSpan(
        secondsBack = far.relative, fromMillis = far.at.takeIf { far.relative == null },
        secondsUntil = near.relative, untilMillis = near.nearAt.takeIf { near.relative == null },
    )
}

fun durationOrNull(value: String): Long? {
    val text = value.lowercase()
    var total = 0L
    var covered = 0
    for (match in DURATION.findAll(text)) {
        covered += match.value.length
        val count = match.groupValues[1].toLongOrNull()
        val unit = SECONDS_PER_UNIT[match.groupValues[2]] ?: 1L
        // Wrapped around, a purge cutoff lands in the future and takes the whole history.
        if (count == null || count > (MAX_SPAN_SECONDS - total) / unit) return null
        total += count * unit
    }
    return if (covered == text.length && total > 0) total else null
}

private fun radiusOrNull(value: String): Int? {
    val text = value.lowercase().removePrefix("#")
    if (text in GLOBAL_WORDS) return GLOBAL_RADIUS
    return text.toIntOrNull()?.takeIf { it in 0..Settings.maxRadius }
}

private fun limitOrNull(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1..MAX_LIMIT }

// The halves of chat, which no plane has rows of: a lookup is not offered them.
private val CHAT_ONLY = setOf(Action.GLOBAL, Action.LOCAL)

// A rollback reads by place and time, so the words that only shape a lookup's answer are not offered for it.
// `chat` offers only what `/pp chat` reads: otherwise the client showed a bare <words>, which reads as asking for message text.
class LookupArgument(
    private val rollback: Boolean = false,
    private val chat: Boolean = false,
    private val names: () -> List<String> = ::knownNames,
) : CustomArgumentType<LookupQuery, String> {
    override fun getNativeType(): ArgumentType<String> = StringArgumentType.greedyString()

    override fun parse(reader: StringReader): LookupQuery = parseLookupQuery(reader, chat = chat)

    private val starts: List<String> = when {
        chat -> CHAT_PARAMS.map { "${it.canonical}:" } + "#all"
        rollback -> Param.entries.filter { it !in ANSWER_ONLY }.map { "${it.canonical}:" }
        else -> Param.prefixes + listOf("#count", "#all")
    }

    override fun <S : Any> listSuggestions(
        context: CommandContext<S>,
        builder: SuggestionsBuilder,
    ): CompletableFuture<Suggestions> {
        val whole = builder.remaining
        val tokenStart = whole.lastIndexOf(' ') + 1
        val token = whole.substring(tokenStart)
        val colon = token.indexOf(':')
        if (colon < 0) {
            // What is already said, under any spelling, is not offered again, except lists of names: another name extends the first.
            val said = whole.substring(0, tokenStart).split(' ').map { it.lowercase() }
            val keys = said.mapNotNullTo(HashSet()) { word -> Param.of(word.substringBefore(':')).takeIf { ':' in word && it !in REPEATABLE } }
            return offer(builder, tokenStart, starts.filter { it !in said && Param.of(it.removeSuffix(":")) !in keys })
        }
        // After `&` as after `,`: another value of the same list.
        val comma = maxOf(token.lastIndexOf(','), token.lastIndexOf('&'))
        val param = Param.of(token.substring(0, colon).lowercase())
        // A position is one value with commas in it, not a list.
        if (param == Param.AT) {
            val source = context.source as? CommandSourceStack
            val at = source?.location
            val hide = Places.hidden(source?.sender)
            // No token to offer when the key is unusable: `at:?` would not parse.
            return offer(builder, tokenStart + colon + 1, listOfNotNull(at?.let {
                if (hide) Places.text(it.world.uid, it.blockX, it.blockY, it.blockZ) else "${it.blockX},${it.blockY},${it.blockZ}"
            }?.takeIf { it != UNKNOWN_PLACE }))
        }
        val valueStart = if (comma > colon) comma + 1 else colon + 1
        return offer(builder, tokenStart + valueStart, valuesFor(param))
    }

    private fun offer(
        builder: SuggestionsBuilder,
        offset: Int,
        candidates: List<String>,
    ): CompletableFuture<Suggestions> {
        val out = builder.createOffset(builder.start + offset)
        val typed = out.remainingLowerCase
        // Typed is lowercased and a name is not: Brigadier's own matching is case-blind too.
        for (candidate in candidates) if (candidate.lowercase().startsWith(typed)) out.suggest(candidate)
        return out.buildFuture()
    }

    private fun valuesFor(param: Param?): List<String> = when (param) {
        Param.USER, Param.PLAYER -> names()
        // Takes players, actions and items in one list; the chat log has only players and hits.
        Param.EXCLUDE -> if (chat) names() + CHAT_ACTIONS.keys.map { it.keys.first() } else names() + EXCLUDABLE + ITEM_NAMES + BLOCK_NAMES
        Param.TIME -> TIME_EXAMPLES
        Param.RADIUS -> RADIUS_EXAMPLES
        Param.ACTION -> if (chat) CHAT_ACTIONS.keys.map { it.keys.first() } else Action.names.filter { Action.of(it) !in CHAT_ONLY }
        Param.INCLUDE -> ITEM_NAMES + BLOCK_NAMES
        Param.LIMIT -> LIMIT_EXAMPLES
        Param.PAGE -> listOf("2", "3")
        Param.ROLLEDBACK -> listOf("no", "yes")
        Param.AMOUNT -> listOf(">=8", ">=64", "<4")
        Param.EVENT, Param.FILTER, Param.AT, Param.ASOF, Param.PART, null -> emptyList()
    }
}

// A griefer is looked up after they have gone, so everyone who ever played is offered. Listing the player files on every
// keystroke costs a big server, so the names who are off are read once a minute at most.
private const val NAMES_MILLIS = 60_000L

@Volatile private var offlineNames: Pair<Long, List<String>> = 0L to emptyList()
private val namesLock = Any()

private fun knownNames(): List<String> {
    fun fresh() = offlineNames.takeIf { System.currentTimeMillis() - it.first < NAMES_MILLIS }?.second
    // Two completions that find the list stale at once read the files once: the second waits and takes it.
    val offline = fresh() ?: synchronized(namesLock) {
        fresh() ?: Bukkit.getOfflinePlayers().mapNotNull { it.name }.also { offlineNames = System.currentTimeMillis() to it }
    }
    return (Bukkit.getOnlinePlayers().map { it.name } + offline).distinct()
}

private val CHAT_PARAMS = listOf(Param.USER, Param.TIME, Param.FILTER, Param.ACTION, Param.EXCLUDE, Param.PAGE)

// An `exclude:` word that is also an item, block or entity is read as the thing, so each action is offered under
// the first of its names no thing has: `burn`, `pistons`, `hoppers`.
private val EXCLUDABLE: List<String> by lazy {
    Action.entries.filter { it != Action.STEAL && it !in CHAT_ONLY }.mapNotNull { action -> action.keys.firstOrNull { it !in THING_NAMES } }
}

private val REPEATABLE = setOf(Param.USER, Param.PLAYER, Param.INCLUDE, Param.EXCLUDE)

private val ANSWER_ONLY = setOf(Param.PLAYER, Param.LIMIT, Param.PAGE, Param.FILTER, Param.AMOUNT, Param.ROLLEDBACK, Param.ASOF, Param.PART)
