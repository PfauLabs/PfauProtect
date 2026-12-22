package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.rollback.nameOrId
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.storage.BookEdit
import io.pfaumc.pfauprotect.storage.ChatKind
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
        val drawn = lines.map { run ->
            val line = run.first
            val who = when (line.hit?.confidence) {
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
            val what = when (line.kind) {
                ChatKind.CHAT -> Ui.text(": " + line.text)
                ChatKind.CHAT_GLOBAL -> half(" G", Ui.CHANGED, tr("global chat", "глобальный чат"), line.text)
                ChatKind.CHAT_LOCAL -> half(" L", Ui.MUTED, tr("local chat", "локальный чат"), line.text)
                // A teleport link clicked before the setting was turned on left numbers in the journal.
                ChatKind.COMMAND -> Ui.text(" " + if (asked.hide) Places.redactTeleport(line.text) else line.text, Ui.CHANGED)
                ChatKind.JOIN -> Ui.text(tr(" joined", " · вход"), Ui.GAINED)
                ChatKind.QUIT -> Ui.text(tr(" left", " · выход"), Ui.MUTED)
                ChatKind.HIT, ChatKind.TOTEM -> hitOf(run)
                ChatKind.BOOK -> bookOf(line.text)
                // Brought over from CoreProtect, which knew no halves of chat: marked, so nobody takes them for ours.
                ChatKind.CP_CHAT -> half(" CP", Ui.MUTED, tr("chat, from CoreProtect", "чат, из CoreProtect"), line.text)
                ChatKind.CP_COMMAND -> Component.text().append(
                    cpMark(),
                ).append(Ui.text(" " + if (asked.hide) Places.redactTeleport(line.text) else line.text, Ui.CHANGED)).build()
                ChatKind.CP_JOIN -> Component.text().append(cpMark()).append(Ui.text(tr(" joined", " · вход"), Ui.GAINED)).build()
                ChatKind.CP_QUIT -> Component.text().append(cpMark()).append(Ui.text(tr(" left", " · выход"), Ui.MUTED)).build()
            }
            // A run reads at its first hit: who started is what it is looked up for. The place goes first, as on
            // a lookup's lines.
            val out = Component.text().append(Ui.text(" "))
            if (line.world.isNotEmpty()) {
                out.append(
                    Ui.place(line.world, line.x, line.y, line.z, asked.teleports, asked.hide),
                ).append(Ui.text(" "))
            }
            out.append(Ui.ago(run.oldest)).append(Ui.text("  ")).append(who).append(what).build()
        }
        showPage(
            sender,
            asked,
            Ui.text(tr("chat and commands", "чат и команды")),
            drawn,
            emptyList(),
            back = asked.pageCommand("chat", asked.page - 1).takeIf { asked.page > 1 },
            forward = asked.pageCommand("chat", asked.page + 1).takeIf { runs.size > asked.limit * asked.page },
            // A read that stopped at its cap may have left older lines behind it, so the page is not called the last.
            more = runs.size > asked.limit * asked.page || read.cut,
        )
    }
}

// " G: text": the half of chat a line was said in, named on the hover.
private fun cpMark(): Component = Ui.hover(Ui.text(" CP", Ui.MUTED), tr("from CoreProtect", "из CoreProtect"))

private fun half(mark: String, color: TextColor, name: String, text: String): Component =
    Component.text().append(Ui.hover(Ui.text(mark, color), name)).append(Ui.text(": $text")).build()

// " ✎ #3f2a1c signed «Title» p. 2, 5": the book, the title it was signed under, the pages changed, and on the
// hover each of them as it was and as it became.
private fun bookOf(text: String): Component {
    val edit = BookEdit.of(text) ?: return Ui.text(" ✎", Ui.CHANGED)
    val out = Component.text().append(Ui.text(" ✎ ", Ui.CHANGED)).append(Ui.text(edit.book.ifEmpty { tr("book", "книга") }, Ui.MUTED))
    edit.title?.let { out.append(Ui.text(tr(" signed «$it»", " подписал «$it»"), Ui.GAINED)) }
    if (edit.pages.isNotEmpty()) {
        // The hover goes out in the page's packet: a rewritten hundred-page book is cut short there, kept whole in the log.
        fun short(text: String) = if (text.length <= HOVER_PAGE_CHARS) text.ifEmpty { "∅" } else text.take(HOVER_PAGE_CHARS) + "…"
        val pages = edit.pages.take(HOVER_PAGES).flatMap { page ->
            listOf(tr("page ${page.number}:", "стр. ${page.number}:"), "− " + short(page.before), "+ " + short(page.after))
        } + listOfNotNull(
            tr("and ${edit.pages.size - HOVER_PAGES} more pages", "и ещё страниц: ${edit.pages.size - HOVER_PAGES}").takeIf {
                edit.pages.size > HOVER_PAGES
            },
        )
        val numbers = tr(" p. ", " стр. ") + edit.pages.joinToString(", ") { it.number.toString() }
        out.append(Ui.hover(Ui.text(numbers, Ui.CHANGED), *pages.toTypedArray()))
    }
    return out.build()
}

// " ⚔ Bob  netherite sword  7.0 ×3": whom, with what, how much after armour all told.
private fun hitOf(run: ChatRun): Component {
    val hit = run.first.hit ?: return Component.empty()
    val out = Component.text()
        .append(Ui.hover(Ui.text(" ⚔ ", Ui.LOST), tr("hit", "удар")))
        .append(Ui.text(nameOrId(hit.victim), Ui.WHO))
    if (run.first.text.isNotEmpty()) out.append(Ui.text("  ")).append(Ui.any(run.first.text))
    // A totem line follows the hit that cost it, whose damage that line already shows.
    if (run.first.kind != ChatKind.TOTEM) {
        out.append(
            Ui.text("  "),
        ).append(
            Ui.hover(Ui.text(String.format(Locale.ROOT, "%.1f", run.damage), Ui.LOST), tr("damage after armour", "урон после брони")),
        )
    }
    if (run.rows > 1) {
        out.append(
            Ui.hover(
                Ui.text(" ×${run.rows}", Ui.MUTED),
                tr("${run.rows} in a row; #all shows each", "${run.rows} подряд; #all покажет каждое"),
            ),
        )
    }
    if (run.first.kind == ChatKind.TOTEM) out.append(Ui.text(tr("  totem popped", "  сбит тотем"), Ui.LOST))
    return out.build()
}
