package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.model.Confidence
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

private const val HOVER_PAGES = 5
private const val HOVER_PAGE_CHARS = 300

internal fun Plugin.chatLookup(lookups: Lookups, log: ChatLog, sender: CommandSender, query: LookupQuery) {
    // Read here: the lines are drawn off the region threads, where the Bukkit API is not asked.
    val asked = query.askedBy(sender)
    offThread(sender, "the chat lookup failed", Texts.chatFailed) {
        lookups.resolveAll(sender, chatPlayers(asked)) ?: return@offThread
        val read = readChat(log, asked, lookups.chatFilter(asked))
        val runs = read.runs
        val lines = runs.drop(asked.limit * (asked.page - 1)).take(asked.limit)
        if (lines.isEmpty()) return@offThread sender.say(Texts.nothingSaid)
        showPage(
            sender,
            asked,
            Ui.text(tr("chat and commands", "чат и команды")),
            lines.map { drawRun(it, asked) },
            emptyList(),
            back = asked.pageCommand("chat", asked.page - 1).takeIf { asked.page > 1 },
            forward = asked.pageCommand("chat", asked.page + 1).takeIf { runs.size > asked.limit * asked.page },
            // A read that stopped at its cap may have left older lines behind it, so the page is not called the last.
            more = runs.size > asked.limit * asked.page || read.cut,
        )
    }
}

// A run reads at its first hit: who started is what it is looked up for. The place goes first, as on a lookup's lines.
private fun drawRun(run: ChatRun, asked: LookupQuery): Component {
    val line = run.first
    val out = Component.text().append(Ui.text(" "))
    if (line.world.isNotEmpty()) {
        out.append(Ui.place(line.world, line.x, line.y, line.z, asked.teleports, asked.hide)).append(Ui.text(" "))
    }
    return out.append(Ui.ago(run.oldest)).append(Ui.text("  ")).append(whoOf(line)).append(whatOf(run, asked.hide)).build()
}

private fun whoOf(line: ChatLine): Component = when (line.hit?.confidence) {
    Confidence.INFERRED -> Ui.hover(
        Ui.text("${nameOrId(line.player)}?", Ui.WHO),
        tr("worked out, not seen", "вычислено, не видели напрямую"),
    )
    Confidence.AGGRO -> Ui.hover(
        Ui.text("${nameOrId(line.player)}*", Ui.WHO),
        tr("a creeper went off at them; they did not light it", "крипер взорвался на нём, сам не поджигал"),
    )
    else -> Ui.text(nameOrId(line.player), Ui.WHO)
}

private fun whatOf(run: ChatRun, hide: Boolean): Component {
    val line = run.first
    return when (line.kind) {
        ChatKind.CHAT -> Ui.text(": " + line.text)
        ChatKind.CHAT_GLOBAL -> half(" G", Ui.CHANGED, tr("global chat", "глобальный чат"), line.text)
        ChatKind.CHAT_LOCAL -> half(" L", Ui.MUTED, tr("local chat", "локальный чат"), line.text)
        ChatKind.COMMAND -> commandPart(line.text, hide)
        ChatKind.JOIN -> presence(joined = true)
        ChatKind.QUIT -> presence(joined = false)
        ChatKind.HIT, ChatKind.TOTEM -> hitOf(run)
        ChatKind.BOOK -> bookOf(line.text)
        // Brought over from CoreProtect, which knew no halves of chat: marked, so nobody takes them for ours.
        ChatKind.CP_CHAT -> half(" CP", Ui.MUTED, tr("chat, from CoreProtect", "чат, из CoreProtect"), line.text)
        ChatKind.CP_COMMAND -> fromCoreProtect(commandPart(line.text, hide))
        ChatKind.CP_JOIN -> fromCoreProtect(presence(joined = true))
        ChatKind.CP_QUIT -> fromCoreProtect(presence(joined = false))
    }
}

// A teleport link clicked before the setting was turned on left numbers in the journal.
private fun commandPart(text: String, hide: Boolean): Component = Ui.text(" " + if (hide) Places.redactTeleport(text) else text, Ui.CHANGED)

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
private fun bookOf(text: String): Component {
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
private fun hitOf(run: ChatRun): Component {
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
