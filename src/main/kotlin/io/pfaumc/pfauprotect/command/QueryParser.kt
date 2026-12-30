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

private const val MAX_SPAN_SECONDS = Long.MAX_VALUE / MILLIS_PER_SECOND
private const val AXES = 3
private const val MINUTE_MILLIS = 60_000L

private val GLOBAL_WORDS = setOf("global", "none", "off", "false", "-1")
private val YES_NO = listOf("yes", "true", "y", "1").associateWith { true } + listOf("no", "false", "n", "0").associateWith { false }
private val TIME_EXAMPLES = listOf("10m", "1h", "6h", "1d", "3d", "1w", "12:00-13:00")
private val RADIUS_EXAMPLES = listOf("0", "5", "10", "20", "50", "global")
private val LIMIT_EXAMPLES = listOf("10", "25", "50", "100")

// Lazy: reading the material registry needs a running server, and parsing does not.
private val ITEM_NAMES: List<String> by lazy { Material.entries.filter { it.isItem }.map { it.key.key } }

// Plenty of blocks are no item (fire, a liquid, a piston head), and the rows about them cannot be asked for otherwise.
private val BLOCK_NAMES: List<String> by lazy { Material.entries.filter { it.isBlock && !it.isItem }.map { it.key.key } }

private val DURATION = Regex("(\\d+)(mo|[ymwdhs])")

// A longer sign goes first: `>=` would otherwise read as `>`.
private val BOUNDS: List<Pair<String, (Int) -> IntRange>> = listOf(
    ">=" to { n -> n..Int.MAX_VALUE },
    ">" to { n -> if (n == Int.MAX_VALUE) IntRange.EMPTY else n + 1..Int.MAX_VALUE },
    "<=" to { n -> 0..n },
    "<" to { n -> 0 until n },
)

private val CHAT_ONLY = setOf(Action.GLOBAL, Action.LOCAL)

// Brigadier tells the player these itself, past say(): each is worded in the language asked for as it is made.
private val UNKNOWN_PARAMETER = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "unknown parameter '$it:', expected one of ${Param.help}",
            "неизвестный параметр '$it:'; ожидается один из: ${Param.help}",
        ),
    )
}
private val EMPTY_VALUE = DynamicCommandExceptionType { LiteralMessage(tr("'$it:' has no value", "у '$it:' нет значения")) }
private val BAD_TIME = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not a time, expected 1h, 2h-1h, 14:00, 03.11 or 03.11_14:00-03.11_18:00",
            "'$it' – не время; ожидается 1h, 2h-1h, 14:00, 03.11 или 03.11_14:00-03.11_18:00",
        ),
    )
}
private val BAD_RADIUS = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not a radius, expected 0 to ${Settings.maxRadius} blocks or 'global'",
            "'$it' – не радиус; ожидается от 0 до ${Settings.maxRadius} блоков или 'global'",
        ),
    )
}
private val BAD_ACTION = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not an action, expected one of ${Action.names.joinToString(" ")}",
            "'$it' – не действие; ожидается одно из: ${Action.names.joinToString(" ")}",
        ),
    )
}
private val BAD_PAGE = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it' is not a page number between 1 and $MAX_PAGE", "'$it' – не номер страницы от 1 до $MAX_PAGE"))
}
private val BAD_YES_NO = DynamicCommandExceptionType { LiteralMessage(tr("'$it' is neither yes nor no", "'$it' – ни 'yes', ни 'no'")) }
private val BAD_AMOUNT = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not an amount, expected 5, >=5, <10 or 5-10",
            "'$it' – не количество; ожидается 5, >=5, <10 или 5-10",
        ),
    )
}
private val BAD_EVENT = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not an event, click a lookup line to fill one in",
            "'$it' – не событие; нажми на строку поиска, чтобы подставить его",
        ),
    )
}
private val UNKNOWN_FLAG = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "unknown flag '$it', expected #count, #sum or #all",
            "неизвестный флаг '$it'; ожидается #count, #sum или #all",
        ),
    )
}
private val BAD_POSITION = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it' is not a position, expected x,y,z", "'$it' – не позиция; ожидается x,y,z"))
}
private val BAD_MOMENT = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not a moment; the page buttons fill it in",
            "'$it' – не момент времени; его подставляют кнопки страниц",
        ),
    )
}
private val BAD_PART = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it' is not a part, expected part:block or part:contents",
            "'$it' – не часть; ожидается part:block или part:contents",
        ),
    )
}
private val STEAL_EXCLUDED = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it': a theft is worked out for each withdrawal, so exclude:steal is not taken; use exclude:withdraw instead",
            "'$it': кражу вычисляют для каждого изъятия отдельно, поэтому exclude:steal не принимается; вместо него exclude:withdraw",
        ),
    )
}
private val CHAT_ONLY_ACTION = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it' is a half of chat, which only /pp chat reads", "'$it' – половина чата, её читает только /pp chat"))
}
private val EVENT_AND_PLAYER = DynamicCommandExceptionType {
    LiteralMessage(
        tr(
            "'$it': one event is asked for by its place, so player: is not taken beside it; use user:",
            "'$it': событие ищут по его месту, поэтому player: рядом с ним не принимается; вместо него user:",
        ),
    )
}
private val CHAT_ONLY_FILTER = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it:' searches chat, which only /pp chat reads", "'$it:' ищет в чате, его читает только /pp chat"))
}
private val NOT_IN_CHAT = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it' says nothing of chat lines", "'$it' к строкам чата не относится"))
}
private val BAD_LIMIT = DynamicCommandExceptionType {
    LiteralMessage(tr("'$it' is not a row count between 1 and $MAX_LIMIT", "'$it' – не число строк от 1 до $MAX_LIMIT"))
}

private class Setter<T : Any>(
    val bad: DynamicCommandExceptionType,
    private val read: (String) -> T?,
    private val put: LookupQuery.(T) -> LookupQuery,
) {
    fun applyTo(query: LookupQuery, value: String): LookupQuery? = read(value)?.let { query.put(it) }
}

private val SETTERS: Map<Param, Setter<*>> = mapOf(
    Param.RADIUS to Setter(BAD_RADIUS, ::radiusOrNull) { copy(radius = it) },
    Param.LIMIT to Setter(BAD_LIMIT, { it.toIntOrNull()?.takeIf { n -> n in 1..MAX_LIMIT } }) { copy(rows = it) },
    Param.PAGE to Setter(BAD_PAGE, { it.toIntOrNull()?.takeIf { n -> n in 1..MAX_PAGE } }) { copy(page = it) },
    Param.ROLLEDBACK to Setter(BAD_YES_NO, { YES_NO[it.lowercase()] }) { copy(rolledBack = it) },
    Param.AMOUNT to Setter(BAD_AMOUNT, ::amountOrNull) { copy(amount = it) },
    Param.EVENT to Setter(BAD_EVENT, { EventRef.parse(it) }) { copy(event = it) },
    Param.AT to Setter(BAD_POSITION, ::positionOrNull) { copy(at = Triple(it.x, it.y, it.z), atWorld = it.world) },
    Param.ASOF to Setter(BAD_MOMENT, { it.toLongOrNull()?.takeIf { n -> n > 0 } }) { copy(asOf = it) },
    Param.PART to Setter(BAD_PART, { word -> Part.entries.firstOrNull { it.word == word.lowercase() } }) { copy(part = it) },
)

fun parseLookupQuery(input: String, now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()), chat: Boolean = false): LookupQuery =
    parseLookupQuery(StringReader(input), now, chat)

// Walks the caller's reader so every exception carries the real cursor and the client underlines the offending token.
fun parseLookupQuery(
    reader: StringReader,
    now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()),
    chat: Boolean = false,
): LookupQuery = QueryParse(reader, now, chat).parse()

private class QueryParse(private val reader: StringReader, private val now: ZonedDateTime, private val chat: Boolean) {
    private var query = LookupQuery(words = reader.remaining)

    // The `time:` value as typed: `asof:` may come after it, and the moment it names is resolved against that.
    private var rawTime: String? = null

    fun parse(): LookupQuery {
        while (true) {
            while (reader.canRead() && reader.peek() == ' ') reader.skip()
            if (!reader.canRead()) return finished()
            val start = reader.cursor
            while (reader.canRead() && reader.peek() != ' ') reader.skip()
            val token = reader.string.substring(start, reader.cursor)
            query = when {
                token.startsWith("#") -> flag(token, start)
                // A bare word is a player, as CoreProtect reads `/co rollback Notch t:1d`.
                ':' !in token -> query.copy(users = query.users + values(token).ifEmpty { fail(EMPTY_VALUE, token, start) })
                else -> keyed(token, start)
            }
            reader.cursor = start + token.length
        }
    }

    private fun fail(type: DynamicCommandExceptionType, value: String, at: Int = reader.cursor): Nothing {
        reader.cursor = at
        throw type.createWithContext(reader, value)
    }

    private fun flag(token: String, start: Int): LookupQuery = when (token.lowercase()) {
        "#count", "#sum", "#summary" -> if (chat) fail(NOT_IN_CHAT, token, start) else query.copy(count = true)
        "#all", "#nogroup" -> query.copy(all = true)
        else -> fail(UNKNOWN_FLAG, token, start)
    }

    private fun keyed(token: String, start: Int): LookupQuery {
        val colon = token.indexOf(':')
        val key = token.substring(0, colon).lowercase()
        val value = token.substring(colon + 1)
        val param = Param.of(key) ?: fail(UNKNOWN_PARAMETER, key, start)
        // Taken and passed over, it would leave a rollback undoing more than was asked.
        if (param == Param.FILTER && !chat) fail(CHAT_ONLY_FILTER, key, start)
        if (chat && param !in CHAT_READS) fail(NOT_IN_CHAT, "$key:", start)
        val valueStart = start + colon + 1
        // Separators alone are no value: `u:&` read as no list would leave a rollback every row of its radius. A `filter:` comma is text.
        val terms = if (param == Param.FILTER) allOf(value) else value.split(',', '&').filter { it.isNotBlank() }
        if (terms.isEmpty()) fail(EMPTY_VALUE, key, valueStart)
        reader.cursor = valueStart
        return apply(param, value, valueStart)
    }

    private fun apply(param: Param, value: String, valueStart: Int): LookupQuery = when (param) {
        Param.USER -> query.copy(users = query.users + values(value))
        Param.PLAYER -> query.copy(players = query.players + values(value))
        Param.INCLUDE -> query.copy(included = query.included + values(value))
        Param.EXCLUDE -> excluding(value)
        Param.ACTION -> acted(value, valueStart)
        Param.TIME -> timed(value)
        Param.FILTER -> query.copy(filter = value)
        else -> SETTERS.getValue(param).let { it.applyTo(query, value) ?: fail(it.bad, value) }
    }

    private fun timed(value: String): LookupQuery {
        val span = timeSpanOrNull(value, now) ?: fail(BAD_TIME, value)
        rawTime = value
        return query.withSpan(span)
    }

    // A theft is worked out from who put the container down, so leaving it out could only leave out every withdrawal.
    private fun excluding(value: String): LookupQuery {
        if (value.split(',', '&').any { Action.of(it) == Action.STEAL }) fail(STEAL_EXCLUDED, value)
        return query.copy(excluded = query.excluded + values(value))
    }

    private fun acted(value: String, valueStart: Int): LookupQuery {
        val named = actions(value, valueStart)
        return query.copy(
            causes = query.causes.orEmpty() + named.flatMap { it.reads },
            kinds = query.kinds + named.flatMap { it.kinds },
            steal = query.steal || Action.STEAL in named,
            actions = query.actions + values(value),
        )
    }

    private fun actions(value: String, valueStart: Int): List<Action> {
        val found = mutableListOf<Action>()
        var offset = valueStart
        for (name in value.split(',', '&')) {
            if (name.isNotBlank()) {
                val action = Action.of(name) ?: fail(BAD_ACTION, name, offset)
                if (!chat && action in CHAT_ONLY) fail(CHAT_ONLY_ACTION, name, offset)
                found += action
            }
            offset += name.length + 1
        }
        return found
    }

    private fun finished(): LookupQuery {
        // Page buttons ask again with `asof:` pinned: `t:14:00` typed at 13:59 is yesterday's, and must stay so at 14:01.
        val pinned = query.asOf?.let { Instant.ofEpochMilli(it).atZone(now.zone) } ?: now
        // By its number alone: whoever may not see coordinates typed a token for them.
        query.event?.let { if (query.players.isNotEmpty()) fail(EVENT_AND_PLAYER, "event:${it.id}") }
        val timed = rawTime?.let { raw -> timeSpanOrNull(raw, pinned)?.let { query.withSpan(it) } } ?: query
        return timed.userEverywhere()
    }
}

// `,` is either, `&` is all of them in one row (`u:A&B,C`); each element keeps its `&` and whoever reads the list splits it with allOf.
private fun values(value: String): List<String> = value.split(',').map { allOf(it).joinToString("&") }.filter { it.isNotEmpty() }

internal fun allOf(group: String): List<String> = group.split('&').filter { it.isNotBlank() }

internal class Spot(val world: UUID?, val x: Int, val y: Int, val z: Int)

internal fun positionOrNull(value: String): Spot? {
    if (Places.looksLikeToken(value)) return Places.decode(value)?.let { Spot(it.world, it.x, it.y, it.z) }
    return value.split(',').takeIf { it.size == AXES }?.map { it.toIntOrNull() ?: return null }?.let { (x, y, z) -> Spot(null, x, y, z) }
}

internal fun amountOrNull(value: String): IntRange? {
    fun n(text: String) = text.toIntOrNull()?.takeIf { it >= 0 }
    val bound = BOUNDS.firstOrNull { (sign, _) -> value.startsWith(sign) }
    return when {
        bound != null -> n(value.drop(bound.first.length))?.let(bound.second)
        '-' in value -> value.split('-').takeIf { it.size == 2 }?.map(::n)?.let { (x, y) -> if (x == null || y == null) null else x..y }
        else -> n(value)?.let { it..it }
    }?.takeUnless { it.isEmpty() }
}

internal fun spanOrNull(value: String): Pair<Long, Long?>? {
    val ends = value.split('-').map(::durationOrNull)
    return when (ends.size) {
        1 -> ends[0]?.let { it to null }
        2 -> ends[0]?.let { a -> ends[1]?.takeIf { it != a }?.let { b -> maxOf(a, b) to minOf(a, b) } }
        else -> null
    }
}

internal data class TimeSpan(
    val secondsBack: Long? = null,
    val secondsUntil: Long? = null,
    val fromMillis: Long? = null,
    val untilMillis: Long? = null,
)

internal fun timeSpanOrNull(value: String, now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())): TimeSpan? =
    spanOrNull(value)?.let { (back, until) -> TimeSpan(secondsBack = back, secondsUntil = until) } ?: Ends.spanOrNull(value, now)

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
    return if (text in GLOBAL_WORDS) GLOBAL_RADIUS else text.toIntOrNull()?.takeIf { it in 0..Settings.maxRadius }
}

// [today] is the same clock time taken today, kept when it was ahead of now and so taken as yesterday.
private class End(val at: Long, val relative: Long?, val nearAt: Long, val today: End? = null, val wholeDay: Boolean = false)

private class Clock(val time: LocalTime, val covers: Long)

private object Ends {
    private val DATE = Regex("""(\d{1,2})\.(\d{1,2})(?:\.(\d{4}))?""")
    private val CLOCK = Regex("""(\d{1,2}):(\d{2})(?::(\d{2}))?""")

    fun spanOrNull(value: String, now: ZonedDateTime): TimeSpan? {
        val parts = value.split('-')
        val ends = parts.mapNotNull { endOrNull(it, now) }
        return when {
            ends.size != parts.size -> null
            ends.size == 1 -> TimeSpan(fromMillis = ends[0].at, untilMillis = ends[0].nearAt.takeIf { ends[0].wholeDay })
            ends.size == 2 -> between(ends[0], ends[1])
            else -> null
        }
    }

    // `t:00:24-00:29` at 00:27 runs to a minute still ahead, not from yesterday's 00:29: an end typed second that is
    // ahead of now stays today when that keeps it after the first.
    private fun between(first: End, typedSecond: End): TimeSpan? {
        val second = typedSecond.today?.takeIf { it.at > first.at } ?: typedSecond
        if (first.at == second.at) return null
        val (far, near) = listOf(first, second).sortedBy { it.at }
        return TimeSpan(
            secondsBack = far.relative,
            fromMillis = far.at.takeIf { far.relative == null },
            secondsUntil = near.relative,
            untilMillis = near.nearAt.takeIf { near.relative == null },
        )
    }

    private fun endOrNull(text: String, now: ZonedDateTime): End? =
        durationOrNull(text)?.let { End(now.toInstant().toEpochMilli() - it * MILLIS_PER_SECOND, it, 0) } ?: stampOrNull(text, now)

    private fun stampOrNull(text: String, now: ZonedDateTime): End? {
        val (date, clockText) = dateAndClock(text) ?: return null
        return try {
            val clock = clockText?.let { clockOrNull(it) }
            when {
                clockText != null && clock == null -> null
                date == null -> endOf(now.toLocalDate(), clock, ofToday = true, now)
                else -> dateOrNull(date, clock, now)?.let { endOf(it, clock, ofToday = false, now) }
            }
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun dateAndClock(text: String): Pair<String?, String?>? {
        val parts = text.split('_')
        return when {
            parts.size == 1 -> if ('.' in text) text to null else null to text
            parts.size == 2 && '.' in parts[0] -> parts[0] to parts[1]
            else -> null
        }
    }

    private fun clockOrNull(text: String): Clock? = CLOCK.matchEntire(text)?.destructured?.let { (hour, minute, second) ->
        Clock(LocalTime.of(hour.toInt(), minute.toInt(), second.ifEmpty { "0" }.toInt()), if (second.isEmpty()) MINUTE_MILLIS else 1L)
    }

    private fun dateOrNull(text: String, clock: Clock?, now: ZonedDateTime): LocalDate? {
        val (day, month, year) = DATE.matchEntire(text)?.destructured ?: return null
        val given = year.toIntOrNull()
        val inYear = LocalDate.of(given ?: now.year, month.toInt(), day.toInt())
        val ahead = given == null && at(inYear, clock, now.zone).isAfter(now)
        return if (ahead) LocalDate.of(now.year - 1, inYear.monthValue, inYear.dayOfMonth) else inYear
    }

    private fun at(day: LocalDate, clock: Clock?, zone: ZoneId) = day.atTime(clock?.time ?: LocalTime.MIDNIGHT).atZone(zone)

    // A date alone is the whole day, a time without seconds its whole minute: as the near end it stops at their last millisecond.
    private fun endOf(day: LocalDate, clock: Clock?, ofToday: Boolean, now: ZonedDateTime): End {
        fun millis(on: LocalDate) = at(on, clock, now.zone).toInstant().toEpochMilli()

        // Up to the next midnight and not for 24 hours: a day the clocks change on is an hour longer or shorter.
        fun on(date: LocalDate, today: End? = null): End {
            val next = clock?.let { millis(date) + it.covers } ?: millis(date.plusDays(1))
            return End(millis(date), null, next - 1, today, wholeDay = clock == null)
        }
        val ahead = ofToday && at(day, clock, now.zone).isAfter(now)
        return if (ahead) on(day.minusDays(1), today = on(day)) else on(day)
    }
}

// `chat` offers only what `/pp chat` reads: otherwise the client showed a bare <words>, which reads as asking for message text.
class LookupArgument(
    private val rollback: Boolean = false,
    private val chat: Boolean = false,
    private val names: () -> List<String> = OfflineNames::known,
) : CustomArgumentType<LookupQuery, String> {
    override fun getNativeType(): ArgumentType<String> = StringArgumentType.greedyString()

    override fun parse(reader: StringReader): LookupQuery = parseLookupQuery(reader, chat = chat)

    private val starts: List<String> = when {
        chat -> CHAT_PARAMS.map { "${it.canonical}:" } + "#all"
        rollback -> Param.entries.filter { it !in ANSWER_ONLY }.map { "${it.canonical}:" }
        else -> Param.prefixes - "${Param.FILTER.canonical}:" + listOf("#count", "#all")
    }

    override fun <S : Any> listSuggestions(context: CommandContext<S>, builder: SuggestionsBuilder): CompletableFuture<Suggestions> {
        val whole = builder.remaining
        val tokenStart = whole.lastIndexOf(' ') + 1
        val token = whole.substring(tokenStart)
        val colon = token.indexOf(':')
        val param = Param.of(token.substringBefore(':').lowercase())
        return when {
            colon < 0 -> offer(builder, tokenStart, unsaid(whole.substring(0, tokenStart)))
            // A position is one value with commas in it, not a list.
            param == Param.AT -> offer(builder, tokenStart + colon + 1, here(context))
            else -> {
                val comma = maxOf(token.lastIndexOf(','), token.lastIndexOf('&'))
                offer(builder, tokenStart + maxOf(comma, colon) + 1, valuesFor(param))
            }
        }
    }

    // What is already said, under any spelling, is not offered again, except lists of names: another name extends the first.
    private fun unsaid(before: String): List<String> {
        val said = before.split(' ').map { it.lowercase() }
        val used = said.mapNotNullTo(HashSet()) { word ->
            Param.of(word.substringBefore(':')).takeIf { ':' in word && it !in REPEATABLE }
        }
        return starts.filter { it !in said && Param.of(it.removeSuffix(":")) !in used }
    }

    // No token to offer when the key is unusable: `at:?` would not parse.
    private fun <S : Any> here(context: CommandContext<S>): List<String> {
        val source = context.source as? CommandSourceStack
        val at = source?.location ?: return emptyList()
        val text = if (Places.hidden(source.sender)) {
            Places.text(at.world.uid, at.blockX, at.blockY, at.blockZ)
        } else {
            "${at.blockX},${at.blockY},${at.blockZ}"
        }
        return listOf(text).filter { it != UNKNOWN_PLACE }
    }

    private fun offer(builder: SuggestionsBuilder, offset: Int, candidates: List<String>): CompletableFuture<Suggestions> {
        val out = builder.createOffset(builder.start + offset)
        val typed = out.remainingLowerCase
        // Typed is lowercased and a name is not: Brigadier's own matching is case-blind too.
        for (candidate in candidates) if (candidate.lowercase().startsWith(typed)) out.suggest(candidate)
        return out.buildFuture()
    }

    private fun valuesFor(param: Param?): List<String> = when (param) {
        Param.USER, Param.PLAYER -> names()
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

// Listing the player files on every keystroke costs a big server, so the names who are off are read once a minute at most.
private object OfflineNames {
    private const val MAX_AGE_MILLIS = 60_000L

    @Volatile private var cached: Pair<Long, List<String>> = 0L to emptyList()
    private val lock = Any()

    fun known(): List<String> {
        fun fresh() = cached.takeIf { System.currentTimeMillis() - it.first < MAX_AGE_MILLIS }?.second
        // Two completions that find the list stale at once read the files once: the second waits and takes it.
        val offline = fresh() ?: synchronized(lock) {
            fresh() ?: Bukkit.getOfflinePlayers().mapNotNull { it.name }.also { cached = System.currentTimeMillis() to it }
        }
        return (Bukkit.getOnlinePlayers().map { it.name } + offline).distinct()
    }
}

private val CHAT_PARAMS = listOf(Param.USER, Param.TIME, Param.FILTER, Param.ACTION, Param.EXCLUDE, Param.PAGE)

// With what the page buttons add.
private val CHAT_READS = CHAT_PARAMS + Param.LIMIT + Param.ASOF

// An `exclude:` word that is also an item, block or entity is the thing, so each action is offered under its first name no thing has.
private val EXCLUDABLE: List<String> by lazy {
    Action.entries.filter { it != Action.STEAL && it !in CHAT_ONLY }.mapNotNull { action -> action.keys.firstOrNull { it !in THING_NAMES } }
}

private val REPEATABLE = setOf(Param.USER, Param.PLAYER, Param.INCLUDE, Param.EXCLUDE)

private val ANSWER_ONLY = setOf(Param.PLAYER, Param.LIMIT, Param.PAGE, Param.FILTER, Param.AMOUNT, Param.ROLLEDBACK, Param.ASOF, Param.PART)
