package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.rollback.nameOrId
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BookEdit
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLine
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.command.CommandSender
import org.bukkit.plugin.Plugin
import java.util.Locale
import java.util.UUID

private const val HOVER_PAGES = 5
private const val HOVER_PAGE_CHARS = 300
private const val MAX_CHAT_READ = 4096
private const val CHAT_READ_GROWTH = 4

internal fun Plugin.chatLookup(lookups: Lookups, log: ChatLog, sender: CommandSender, query: LookupQuery) {
    // Read here: the lines are drawn off the region threads, where the Bukkit API is not asked.
    val asked = query.askedBy(sender)
    offThread(sender, "the chat lookup failed", Texts.chatFailed) {
        lookups.resolveAll(sender, chatPlayers(asked)) ?: return@offThread
        val read = readChat(log, asked, lookups.chatFilter(asked))
        val runs = read.runs
        val lines = runs.drop(asked.limit * (asked.page - 1)).take(asked.limit)
        if (lines.isEmpty()) return@offThread sender.say(if (read.cut) Texts.chatReadCut else Texts.nothingSaid)
        val page = ShownPage(
            Ui.text(tr("chat and commands", "чат и команды")),
            lines.map { ChatLines.draw(it, asked) },
            back = asked.pageCommand("chat", asked.page - 1).takeIf { asked.page > 1 },
            forward = asked.pageCommand("chat", asked.page + 1).takeIf { runs.size > asked.limit * asked.page },
            // A read that stopped at its cap may have left older lines behind it, so the page is not called the last.
            more = runs.size > asked.limit * asked.page || read.cut,
        )
        showPage(sender, asked, page)
    }
}

/** Hit after hit by one player on another with one thing, which folds like a lookup's run; a hit back breaks it. */
internal class ChatRun(val first: ChatLine, var rows: Int, var damage: Float, var oldest: Long) {
    fun takes(line: ChatLine): Boolean {
        val hit = line.hit ?: return false
        // The run is drawn as its first hit, so one worked out and one seen do not share a line.
        val started = first.hit ?: return false
        val sameHit = started.victim == hit.victim && started.confidence == hit.confidence
        val sameLine = first.kind == line.kind && first.player == line.player && first.text == line.text
        return sameHit && sameLine && oldest - line.timestamp <= FOLD_MILLIS
    }
}

internal val CHAT_ACTIONS: Map<Action, (ChatLine) -> Boolean> = linkedMapOf(
    Action.PVP to { line -> line.kind.struck },
    Action.BOOK to { line -> line.kind == ChatKind.BOOK },
    Action.GLOBAL to { line -> line.kind == ChatKind.CHAT_GLOBAL },
    Action.LOCAL to { line -> line.kind == ChatKind.CHAT_LOCAL },
    Action.COREPROTECT to { line -> line.kind in COREPROTECT_KINDS },
)

private val COREPROTECT_KINDS = setOf(ChatKind.CP_CHAT, ChatKind.CP_COMMAND, ChatKind.CP_JOIN, ChatKind.CP_QUIT)

/** An action the chat log has nothing for makes its group never hold. */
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
            // As it is shown: found by the numbers left out of it, the place would be told digit by digit.
            (texts == null || saidIn(line, query.hide).lowercase().let { text -> texts.all { it in text } }) &&
            excluded.none { group -> group.all { it(line) } }
    }
}

/** What a line says to who asks; with [hide] a teleport typed in a command names no place, like the line's own. */
internal fun saidIn(line: ChatLine, hide: Boolean): String {
    val typed = line.kind == ChatKind.COMMAND || line.kind == ChatKind.CP_COMMAND
    return if (hide && typed) Places.redactTeleport(line.text) else line.text
}

/** The words of a `/pp chat` asking that have to be players: an action among `exclude:`'s may be one or not. */
internal fun chatPlayers(query: LookupQuery): List<String> {
    val maybe = query.excluded.flatMap(::allOf).filter { Action.of(it) == null }
    return query.users + maybe
}

internal fun chatRuns(lines: List<ChatLine>, all: Boolean): List<ChatRun> {
    val out = ArrayList<ChatRun>()
    for (line in lines) {
        val run = out.lastOrNull()
        if (!all && run != null && run.takes(line)) {
            run.rows++
            run.damage += line.hit?.damage ?: 0f
            run.oldest = line.timestamp
        } else {
            out += ChatRun(line, 1, line.hit?.damage ?: 0f, line.timestamp)
        }
    }
    return out
}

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
        reading = minOf(reading * CHAT_READ_GROWTH, MAX_CHAT_READ)
        read = chat.read(query.fromTs(), query.toTs(), reading, keeps)
        runs = chatRuns(read, query.all)
    }
    return ChatRead(runs, read.size == reading)
}

private object ChatLines {
    // A run reads at its first hit: who started is what it is looked up for. The place goes first, as on a lookup's lines.
    fun draw(run: ChatRun, asked: LookupQuery): Component {
        val line = run.first
        val out = Component.text().append(Ui.text(" "))
        if (line.world.isNotEmpty()) {
            out.append(Ui.place(line.world, line.x, line.y, line.z, asked.teleports, asked.hide)).append(Ui.text(" "))
        }
        return out.append(Ui.ago(run.oldest)).append(Ui.text("  ")).append(who(line)).append(what(run, asked.hide)).build()
    }

    private fun who(line: ChatLine): Component {
        val name = nameOrId(line.player)
        return flaggedName(name, line.hit?.confidence) ?: Ui.text(name, Ui.WHO)
    }

    private fun what(run: ChatRun, hide: Boolean): Component {
        val line = run.first
        return when (line.kind) {
            ChatKind.CHAT -> Ui.text(": " + line.text)
            ChatKind.CHAT_GLOBAL -> half(" G", Ui.CHANGED, tr("global chat", "глобальный чат"), line.text)
            ChatKind.CHAT_LOCAL -> half(" L", Ui.MUTED, tr("local chat", "локальный чат"), line.text)
            ChatKind.COMMAND -> commandPart(saidIn(line, hide))
            ChatKind.JOIN -> presence(joined = true)
            ChatKind.QUIT -> presence(joined = false)
            ChatKind.HIT, ChatKind.TOTEM -> hit(run)
            ChatKind.BOOK -> book(line.text)
            // Brought over from CoreProtect, which knew no halves of chat: marked, so nobody takes them for ours.
            ChatKind.CP_CHAT -> half(" CP", Ui.MUTED, tr("chat, from CoreProtect", "чат, из CoreProtect"), line.text)
            ChatKind.CP_COMMAND -> fromCoreProtect(commandPart(saidIn(line, hide)))
            ChatKind.CP_JOIN -> fromCoreProtect(presence(joined = true))
            ChatKind.CP_QUIT -> fromCoreProtect(presence(joined = false))
        }
    }

    // A teleport link clicked before the setting was turned on left numbers in the journal.
    private fun commandPart(text: String): Component = Ui.text(" $text", Ui.CHANGED)

    private fun presence(joined: Boolean): Component =
        if (joined) Ui.text(tr(" joined", " · вход"), Ui.GAINED) else Ui.text(tr(" left", " · выход"), Ui.MUTED)

    private fun fromCoreProtect(part: Component): Component {
        val mark = Ui.hover(Ui.text(" CP", Ui.MUTED), tr("from CoreProtect", "из CoreProtect"))
        return Component.text().append(mark).append(part).build()
    }

    // " G: text": the half of chat a line was said in, named on the hover.
    private fun half(mark: String, color: TextColor, name: String, text: String): Component =
        Component.text().append(Ui.hover(Ui.text(mark, color), name)).append(Ui.text(": $text")).build()

    // " ✎ #3f2a1c signed «Title» p. 2, 5": the book, the title it was signed under, the pages changed, and on the
    // hover each of them as it was and as it became.
    private fun book(text: String): Component {
        val edit = BookEdit.of(text) ?: return Ui.text(" ✎", Ui.CHANGED)
        val out = Component.text().append(Ui.text(" ✎ ", Ui.CHANGED)).append(Ui.text(edit.book.ifEmpty { tr("book", "книга") }, Ui.MUTED))
        edit.title?.let { out.append(Ui.text(tr(" signed «$it»", " подписал «$it»"), Ui.GAINED)) }
        if (edit.pages.isNotEmpty()) {
            val numbers = tr(" p. ", " стр. ") + edit.pages.joinToString(", ") { it.number.toString() }
            out.append(Ui.hover(Ui.text(numbers, Ui.CHANGED), pageHover(edit.pages)))
        }
        return out.build()
    }

    // The hover goes out in the page's packet: a rewritten hundred-page book is cut short there, kept whole in the log.
    private fun pageHover(pages: List<BookEdit.Page>): List<String> {
        fun short(chunk: String) = if (chunk.length <= HOVER_PAGE_CHARS) chunk.ifEmpty { "∅" } else chunk.take(HOVER_PAGE_CHARS) + "…"
        val shown = pages.take(HOVER_PAGES).flatMap { page ->
            listOf(tr("page ${page.number}:", "стр. ${page.number}:"), "− " + short(page.before), "+ " + short(page.after))
        }
        val more = pages.size - HOVER_PAGES
        return if (more > 0) shown + tr("and $more more pages", "и ещё страниц: $more") else shown
    }

    // " ⚔ Bob  netherite sword  7.0 ×3": whom, with what, how much after armour all told.
    private fun hit(run: ChatRun): Component {
        val hit = run.first.hit ?: return Component.empty()
        val totem = run.first.kind == ChatKind.TOTEM
        val out = Component.text()
            .append(Ui.hover(Ui.text(" ⚔ ", Ui.LOST), tr("hit", "удар")))
            .append(Ui.text(nameOrId(hit.victim), Ui.WHO))
        if (run.first.text.isNotEmpty()) out.append(Ui.text("  ")).append(Ui.any(run.first.text))
        // A totem line follows the hit that cost it, whose damage that line already shows.
        if (!totem) {
            val damage = String.format(Locale.ROOT, "%.1f", run.damage)
            out.append(Ui.text("  ")).append(Ui.hover(Ui.text(damage, Ui.LOST), tr("damage after armour", "урон после брони")))
        }
        if (run.rows > 1) {
            out.append(
                Ui.hover(
                    Ui.text(" ×${run.rows}", Ui.MUTED),
                    tr("${run.rows} in a row; #all shows each", "${run.rows} подряд; #all покажет каждое"),
                ),
            )
        }
        if (totem) out.append(Ui.text(tr("  totem popped", "  сбит тотем"), Ui.LOST))
        return out.build()
    }
}
