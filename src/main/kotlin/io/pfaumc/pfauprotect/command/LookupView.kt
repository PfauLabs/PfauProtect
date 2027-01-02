package io.pfaumc.pfauprotect.command

import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.type.DialogType
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.UNKNOWN_PLACE
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.attribution.AIRS
import io.pfaumc.pfauprotect.capture.entity.TRANSFORMED
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.contentsLink
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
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
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.model.block
import io.pfaumc.pfauprotect.rollback.pageOf
import io.pfaumc.pfauprotect.rollback.spot
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.TextDecoration
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.NbtOps
import net.minecraft.server.MinecraftServer
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.entity.SignText
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Player
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

// A stored form or payload is kept byte for byte and may not read on a later game version: the line goes without the
// part that failed, and the reason is in the debug log.
private inline fun <T> attempt(what: String, block: () -> T): T? =
    runCatching(block).onFailure { Debug.log { "$what failed: $it" } }.getOrNull()

private const val POT = "minecraft:decorated_pot"

private const val WHOLE_HOVER_BYTES = 2048

// Rows that are no entity's story: a player's death, a totem, the items a gone mob spilled.
private val NOT_A_STORY = setOf(EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED, EntityKind.DROPPED)

internal val EntityKind.sign: String
    get() = when (this) {
        EntityKind.CREATED -> "+"
        EntityKind.CHANGED, EntityKind.MOVED -> "~"
        else -> "-"
    }

private fun sign(text: String) = Ui.text(
    text,
    when (text) {
        "-" -> Ui.LOST
        "+" -> Ui.GAINED
        else -> Ui.CHANGED
    },
)

private fun times(n: Int): Component = if (n > 1) Ui.text(" ×$n", Ui.MUTED) else Component.empty()

private fun row(vararg parts: Component?): Component =
    Component.join(JoinConfiguration.separator(Component.text("  ")), parts.filterNotNull().filter { it != Component.empty() })

internal fun flaggedName(name: String, confidence: Confidence?): Component? = when (confidence) {
    Confidence.INFERRED -> Ui.hover(Ui.text("$name?", Ui.WHO), tr("worked out, not seen", "вычислено, не видели напрямую"))
    Confidence.AGGRO -> Ui.hover(
        Ui.text("$name*", Ui.WHO),
        tr("a creeper went off at them; they did not light it", "крипер взорвался на нём, сам не поджигал"),
    )
    else -> null
}

// GUI pixels: a lookup line seldom wraps at this, and it still fits a 1080p screen at GUI scale 4, which is 480 wide.
// The knob to turn if lines wrap or get cut.
private const val DIALOG_WIDTH = 460
private const val BUTTON_WIDTH = 100
private const val TEXT_PADDING = 4

internal class ShownPage(
    val title: Component,
    val lines: List<Component>,
    val back: String?,
    val forward: String?,
    val place: Component? = null,
    val more: Boolean = forward != null,
)

/**
 * A dialog for a player who reads in one (it stays up where chat would scroll the page away), else line by line in chat
 * between two rules.
 */
internal fun showPage(sender: CommandSender, query: LookupQuery, page: ShownPage, legend: Boolean = false) {
    if (query.dialog && sender is Player) dialogPage(sender, query, page) else chatPage(sender, query, page, legend)
}

private fun chatPage(sender: CommandSender, query: LookupQuery, page: ShownPage, legend: Boolean) {
    val top = Component.text()
        .append(Ui.hover(RULE, "PfauProtect"))
        .append(Ui.text(" "))
        .append(page.title)
        .append(Ui.text(" "))
        .append(RULE)
    if (page.place != null) top.append(Ui.text(" ")).append(page.place)
    if (legend && sender is Player) {
        val help = Ui.hover(Ui.text("[?]", Ui.WHO), legendLines(query.hide, query.teleports, query.rollbacks))
        top.append(Ui.text(" ")).append(help)
    }
    sender.sendMessage(top.build())
    page.lines.forEach(sender::sendMessage)
    sender.sendMessage(footer(query.page, page.back, page.forward, sender is Player, page.more))
}

private fun dialogPage(player: Player, query: LookupQuery, page: ShownPage) {
    fun arrow(mark: String, to: Int, command: String?) = command?.let {
        val turn = DialogAction.staticAction(ClickEvent.runCommand(it))
        ActionButton.create(Ui.text(mark, Ui.WHO), Ui.text(tr("Page $to", "Стр. $to")), BUTTON_WIDTH, turn)
    }
    val arrows = listOfNotNull(arrow("«", query.page - 1, page.back), arrow("»", query.page + 1, page.forward))
    val close = ActionButton.create(Ui.text(Texts.close), null, BUTTON_WIDTH, null)
    val heading = Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(page.title)
    if (page.back != null || page.forward != null) heading.append(Ui.text(" · ${Texts.page} ${query.page}", Ui.MUTED))
    // A window's title takes no click, so the place opens the body. One block rather than one per line: each block of a body
    // is set apart by a gap that would scroll the arrows out of sight. The body centres each line, so lines are padded to one width.
    val rows = TextWidth.aligned(listOfNotNull(page.place) + page.lines, player.locale(), DIALOG_WIDTH - TEXT_PADDING * 2)
    val body = DialogBody.plainMessage(Component.join(JoinConfiguration.newlines(), rows), DIALOG_WIDTH)
    val base = DialogBase.builder(heading.build()).body(listOf(body)).build()
    // Escape runs the exit button, so Close is the exit: a confirmation's pinned pair would turn the page on Escape.
    // A multi-action dialog needs a button besides its exit; a single page has nothing else to offer.
    val type = if (arrows.isEmpty()) {
        DialogType.notice(close)
    } else {
        DialogType.multiAction(arrows).exitAction(close).columns(arrows.size).build()
    }
    player.showDialog(Dialog.create { it.empty().base(base).type(type) })
}

// In a window the click runs the rollback (a preview until /pp apply), in chat it is typed out. No button where the
// token cannot be made: coordinates would reach the chat log.
private fun undo(event: EventRef, dialog: Boolean, token: Boolean): Component? {
    val command = "/pp rollback ${event.text(token) ?: return null}"
    return Ui.hover(Ui.text("↶", Ui.MUTED), tr("Roll back this one event: a preview first", "Откатить это событие: сначала предпросмотр"))
        .decoration(TextDecoration.STRIKETHROUGH, false)
        .clickEvent(if (dialog) ClickEvent.runCommand(command) else ClickEvent.suggestCommand(command))
}

private val RULE = Ui.text("-----", Ui.FAINT)

private fun legendLines(hide: Boolean, teleports: Boolean, rollbacks: Boolean): List<String> = listOfNotNull(
    tr("How to read a line:", "Как читать строку:"),
    tr("5m: how long ago (hover: the date)", "5мин: сколько времени прошло (наведи: дата)"),
    tr("Name: who did it", "Имя: кто это сделал"),
    tr("  Name? worked out, not seen", "  Имя? вычислено, не видели напрямую"),
    tr("  (Name) was only nearby", "  (Имя) был только рядом"),
    tr("  Name* a creeper went off at them", "  Имя* на нём взорвался крипер"),
    tr("A hopper: first who put the item in, last who placed it", "Воронка: в начале кто положил предмет, в конце кто её поставил"),
    tr("+ added, - removed, ~ changed", "+ появилось, - убрано, ~ изменилось"),
    tr("then what was done and to what (hover: more)", "дальше что сделано и с чем (наведи: подробнее)"),
    tr("×5: that many times", "×5: столько раз"),
    tr("A code like K7QM-2XFA-…: the place, click copies it", "Код вида K7QM-2XFA-…: место, клик копирует его").takeIf { hide },
    tr("⌖: where it happened (click: teleport)", "⌖: где это было (клик: телепорт)").takeIf { teleports },
    tr("Struck through: already rolled back", "Зачёркнуто: уже откачено"),
    tr("↶: roll this one event back", "↶: откатить это событие").takeIf { rollbacks },
)

// The last page is said to be the last only when [more] is false: no page count is kept, it would read every row.
private fun footer(page: Int, back: String?, forward: String?, player: Boolean, more: Boolean): Component {
    val last = if (more) "" else tr(", the last", ", последняя")
    val said = when {
        player && (back != null || forward != null) -> {
            fun arrow(mark: String, to: Int, command: String?) =
                if (command != null) Ui.button(mark, command, Ui.WHO, tr("Page $to", "Стр. $to")) else Ui.text(mark, Ui.FAINT)
            Component.text().append(arrow("«", page - 1, back)).append(Ui.text(" ${Texts.page} $page$last ", Ui.MUTED))
                .append(arrow("»", page + 1, forward)).build()
        }
        forward != null -> Ui.text(
            tr("page $page · older rows: page:${page + 1}", "стр. $page · старые строки: page:${page + 1}"),
            Ui.MUTED,
        )
        else -> Ui.text("${Texts.page} $page$last", Ui.MUTED)
    }
    return Component.text().append(RULE).append(Ui.text(" ")).append(said).append(Ui.text(" ")).append(RULE).build()
}

internal class BlockChange(val sign: String, val from: String, val to: String? = null)

internal class LookupView(private val names: Names, private val senders: Senders) {
    // The place goes as a token whoever reads: a click lands in the chat log, which hidden readers see too.
    internal fun storyButton(world: UUID, row: EntityRow, rows: Int): Component? {
        val place = Places.text(world, row.x, row.y, row.z)
        if (rows > 1 || row.kind in NOT_A_STORY || place == UNKNOWN_PLACE) return null
        val hint = tr("Everything about this entity nearby", "Всё об этой сущности поблизости")
        return Ui.button(tr("[history]", "[история]"), "/pp entity ${row.uuid} $place ${row.type}", Ui.MUTED, hint)
    }

    internal fun answer(sender: CommandSender, found: Found, query: LookupQuery, target: LookupTarget, pages: Boolean = true) {
        val place = if (query.global || query.players.isNotEmpty()) {
            null
        } else {
            Ui.coordinates(target.world, target.x, target.y, target.z, query.teleports, query.hide)
        }
        val title = if (place != null || query.players.isNotEmpty()) {
            found.where
        } else {
            found.where.append(Ui.text(" · ${Ui.worldName(target.world)}", Ui.MUTED))
        }
        val placed = place?.let { title.append(Ui.text(" ")).append(it) } ?: title
        if (query.count) return summary(sender, countedRows(found.lines, query), found.complete, placed)
        val page = paged(found, query)
        val stopped = stoppedWords(query, pages)
        if (page.runs.isEmpty()) return nothingFound(sender, found.complete, stopped, placed)
        val here = WorldBlock(target.world, target.x, target.y, target.z).takeIf { place != null && (query.radius ?: 0) == 0 }
        senders.tell(page.runs, query.asOf)
        val drawn = page.runs.map { drawnRun(sender, query, target, it, here) }
        showPage(
            sender,
            query,
            ShownPage(
                title,
                drawn + notesOf(page.more, found.complete, pages, stopped),
                back = query.pageCommand(target, query.page - 1)?.takeIf { pages && query.page > 1 },
                forward = query.pageCommand(target, query.page + 1)?.takeIf { pages && page.more },
                place = place,
                more = page.more || !found.complete,
            ),
            legend = true,
        )
    }

    private fun countedRows(found: List<Line>, query: LookupQuery): List<Pair<Cause, UUID?>> {
        val kept = query.rolledBack?.let { wanted -> found.filter { it.fold.undone == wanted } } ?: found
        return kept.map { it.cause to it.who } + kept.flatMap { line -> told(line.twins).map { it.cause to whoOf(it) } }
    }

    // Only one place reads as deep as its page asks, so only there does a larger limit: help. A radius and a player's history
    // stop at a budget of steps no limit: raises; a smaller radius, a narrower time: or user: leaves them less to step over.
    private fun stoppedWords(query: LookupQuery, pages: Boolean): String {
        val wider = minOf(query.limit * 4, MAX_LIMIT)
        val deeper = query.radius == null && !query.global && query.players.isEmpty() && wider > query.limit
        return tr(
            "the read stopped before the whole history was seen",
            "чтение остановилось раньше, чем увидело всю историю",
        ) + when {
            !pages -> ""
            deeper -> tr("; ask for more with limit:$wider", "; запроси больше через limit:$wider")
            query.radius != null -> tr("; narrow the radius, time: or user:", "; сузь радиус, time: или user:")
            else -> tr("; narrow it with time:", "; сузь его через time:")
        }
    }

    private fun nothingFound(sender: CommandSender, complete: Boolean, stopped: String, placed: Component) {
        val why = if (complete) {
            tr("nothing recorded", "ничего не записано")
        } else {
            tr("nothing matched, but ", "ничего не найдено, но ") + stopped
        }
        sender.sendMessage(
            Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(placed).append(Ui.text(" – $why", Ui.MUTED)).build(),
        )
    }

    private fun drawnRun(sender: CommandSender, query: LookupQuery, target: LookupTarget, run: Folded, here: WorldBlock?): Component {
        val line = run.first
        val out = struck(sender, run, line.draw(run, query.hide))
        val mark = eventMark(sender, query, target, line.anchor.event?.takeIf { run.rows == 1 })
        val marked = if (mark != null) out.append(Ui.text("  ")).append(mark) else out
        // First on the line, where it is found in the same place on every line and a wrap cannot leave it alone
        // on a line of its own; and outside the strike and the hover, which are the row's.
        val spot = line.anchor.places.firstOrNull { it != here }?.let { Ui.place(it.world, it.x, it.y, it.z, query.teleports, query.hide) }
        val start = Component.text().append(Ui.text(" "))
        if (spot != null) start.append(spot).append(Ui.text(" "))
        return start.append(marked).build()
    }

    private fun struck(sender: CommandSender, run: Folded, drawn: Component): Component {
        val undone = run.first.fold.undone
        val back = if (undone) listOf(tr("rolled back", "откачено")) else emptyList()
        val out = when {
            !undone -> drawn
            sender is Player -> drawn.decorate(TextDecoration.STRIKETHROUGH)
            else -> drawn.append(Ui.text("  (${back[0]})", Ui.FAINT))
        }
        return when {
            run.rows > 1 -> Ui.hover(out, back + tr("${run.rows} times; #all shows each", "повторов: ${run.rows}; #all покажет каждое"))
            undone && sender is Player -> Ui.hover(out, back)
            else -> out
        }
    }

    private fun eventMark(sender: CommandSender, query: LookupQuery, target: LookupTarget, event: EventRef?): Component? {
        if (event == null) return null
        val pinned = query.hide || query.atWorld != null || event.elsewhere(target.world)
        return when {
            // A command typed from here must keep the world a token pinned, even for a reader of coordinates, and
            // with the setting on carry a token for every reader: the click is logged in chat.
            query.rollbacks -> undo(event, query.dialog, Settings.hideCoordinates || pinned)
            sender !is Player -> event.text(pinned)?.let { Ui.text(it, Ui.FAINT) }
            else -> null
        }
    }

    private fun notesOf(more: Boolean, complete: Boolean, pages: Boolean, stopped: String): List<Component> = when {
        !pages -> if (more || !complete) {
            listOf(Ui.text(tr("  … older rows are cut off", "  … старые строки обрезаны"), Ui.MUTED))
        } else {
            emptyList()
        }
        // The next page starts past every row matched so far and would be empty: only a narrower or a bigger read sees
        // what the cut hid.
        !more && !complete -> listOf(Ui.text("  … $stopped", Ui.MUTED))
        else -> emptyList()
    }

    private fun summary(sender: CommandSender, found: List<Pair<Cause, UUID?>>, complete: Boolean, where: Component) {
        if (found.isEmpty()) {
            // A read cut short may have stopped before the rows asked for; "nothing" would clear whoever they name.
            val why = if (complete) {
                tr("nothing recorded", "ничего не записано")
            } else {
                tr("nothing matched, but the read stopped early", "ничего не найдено, но чтение остановилось раньше")
            }
            sender.sendMessage(Component.text().append(where).append(Ui.text(" – $why", Ui.MUTED)).build())
            return
        }
        val heading = Ui.text(tr("Count of ${found.size} rows: ", "Сводка, строк ${found.size}: "), Ui.FAINT)
        sender.sendMessage(Component.text().append(heading).append(where).build())
        for ((key, n) in found.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }) {
            val cause = Ui.hover(verb(key.first), key.first.name.lowercase())
            sender.sendMessage(row(Ui.text("  $n", Ui.MUTED), cause, names.who(key.second, Confidence.FACT)))
        }
        if (!complete) {
            val early = tr(
                "  … the read stopped early; these are counts of what it saw",
                "  … чтение остановилось раньше; это сводка прочитанного",
            )
            sender.sendMessage(Ui.text(early, Ui.MUTED))
        }
    }
}

internal class RowView(private val ledger: RocksItemLog, private val names: Names) {
    private fun act(sign: String, cause: Cause, more: List<String> = emptyList(), worded: Cause = cause): Component = Ui.hover(
        Component.text().append(sign(sign)).append(Component.text(" ")).append(verb(worded)).build(),
        listOf(Words.signWords(sign), cause.name.lowercase()) + more,
    )

    internal fun drawMovement(entry: LedgerEntry, who: UUID?, run: Folded, hide: Boolean): Component {
        val gained = entry.qty > 0
        // Both halves of a mutation face the Void, so without this they read as an item destroyed and
        // an unrelated item created at the same instant, which is the very thing they exist to deny.
        val inPlace = if (entry.kind == Kind.MUTATE) listOf(tr("changed in place", "изменён на месте")) else emptyList()
        val (from, to) = if (gained) entry.counterparty to entry.holder else entry.holder to entry.counterparty
        // Between a player's hands and a container, whichever click did it, the line says only which way, as CoreProtect's
        // added and removed do: the player is named before it and the container by its place, and the click waits on the hover.
        val into = boxedInto(entry)
        val worded = when (into) {
            null -> entry.cause
            true -> Cause.CONTAINER_ADD
            false -> Cause.CONTAINER_REMOVE
        }
        val act = act(if (gained) "+" else "-", entry.cause, inPlace, worded)
        // A cart or a donkey stands nowhere a line could name: it is said which.
        val flow = if (into != null && from !is EntitySlot && to !is EntitySlot) {
            null
        } else {
            Component.text().append(names.holder(from, hide)).append(Ui.text(" → ", Ui.FAINT)).append(names.holder(to, hide)).build()
        }
        val thing = names.item(entry.itemFormId, run.amount, whole = !hide && run.rows == 1, entry.damage)
        if (entry.cause !in CARRYING_CAUSES) return row(Ui.ago(entry.timestamp), names.who(who, entry.confidence), act, thing, flow)
        // The row's actor put the machine down and may never have seen the item: first on the line, they read as who put it in.
        return row(Ui.ago(entry.timestamp), names.sent(run.sent), act, thing, flow, entry.actor?.let(names::placer))
    }

    internal fun blockChange(row: BlockRow): BlockChange {
        val before = stateName(ledger, row.stateBefore)
        val after = stateName(ledger, row.stateAfter)
        return when {
            before in AIRS && after !in AIRS -> BlockChange("+", after)
            after in AIRS && before !in AIRS -> BlockChange("-", before)
            else -> BlockChange("~", before, after.takeIf { it != before })
        }
    }

    internal fun drawBlock(row: BlockRow, change: BlockChange, rows: Int, twins: List<LedgerEntry>): Component {
        val thing = Component.text().color(Ui.THING).append(Ui.block(change.from))
        if (change.to != null) thing.append(Ui.text(" → ", Ui.FAINT)).append(Ui.block(change.to))
        thing.append(times(rows))
        // The whole state is what makes a row restorable and is noise in a list, so it waits for a hover,
        // with which half of a door or a bed it was: two rows of one are otherwise the same row twice.
        val written = writtenOn(row, rows)
        val states = "${stateOf(ledger, row.stateBefore)} → ${stateOf(ledger, row.stateAfter)}"
        val details = listOfNotNull(
            tr("block, before → after: ", "блок, было → стало: ") + states,
            tr("the other half", "вторая половина").takeIf { row.alongside },
            tr("with contents", "с содержимым")
                .takeIf { (row.payloadBefore != null || row.payloadAfter != null) && written == null },
        )
        val pressed = if (row.cause == Cause.BLK_ENTITY_SWITCH) row.payloadAfter?.let(::pressedBy) else null
        // A folded line stands for several pots, each with faces of its own.
        val faces = if (rows == 1) potOf(row, change) else null
        val extra = when {
            pressed != null -> Component.text().color(Ui.MUTED).append(Ui.text("← ")).append(Ui.any(pressed.first)).build()
            faces != null -> Ui.text(tr("patterns: ${faces.size}", "узоры: ${faces.size}"), Ui.MUTED)
            else -> written?.let { Ui.text(it, Ui.MUTED) }
        }
        val hover = Component.text().append(Ui.text(details.joinToString("\n")))
        faces?.forEach { (side, key) -> hover.append(Component.newline()).append(Ui.text("${Words.potSide(side)}: ")).append(Ui.item(key)) }
        twinLines(twins).forEach { hover.append(Component.newline()).append(it) }
        val subject = thing.build().hoverEvent(HoverEvent.showText(hover.build()))
        return row(
            Ui.ago(row.timestamp),
            names.who(row.actor, row.confidence, pressed?.second),
            act(change.sign, row.cause),
            opens(subject, row.payloadBefore, row.payloadAfter, change.sign == "-", rows),
            extra,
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
            val thing = names.item(key.second, amount, whole = false)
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
            .clickEvent(ClickEvent.runCommand(contentsLink(payload)))
    }

    internal fun drawEntity(row: EntityRow, rows: Int): Component {
        val sign = signOf(ledger, row)
        val worded = when (framed(ledger, row)) {
            true -> Cause.CONTAINER_ADD
            false -> Cause.CONTAINER_REMOVE
            null -> row.cause
        }
        val subject = when (row.kind) {
            EntityKind.PLAYER_DIED, EntityKind.TOTEM_POPPED -> Ui.text(names.playerName(row.uuid), Ui.WHO)
            EntityKind.DROPPED -> Ui.text(Words.fellOut(row), Ui.THING)
            else -> Component.text().color(Ui.THING).append(Ui.entity(row.type)).append(times(rows)).build()
        }
        // A dog's kill is put on its owner, which reads as the owner's blow without the dog named.
        val via = row.via?.let { Component.text().color(Ui.MUTED).append(Ui.text("← ")).append(Ui.any(it)).build() }
        return row(
            Ui.ago(row.timestamp),
            names.who(row.actor, row.confidence),
            act(sign, row.cause, worded = worded),
            opens(Ui.hover(subject, Words.entityDetails(row)), row.payloadBefore, row.payloadAfter, sign == "-", rows),
            via,
        )
    }

    // Of a folded run only what its newest row left: the others changed it from and to something else.
    private fun writtenOn(row: BlockRow, rows: Int): String? {
        val before = row.payloadBefore?.let(::textOf)
        val after = row.payloadAfter?.let(::textOf)
        return when {
            rows > 1 || before == null || before == after -> after ?: before
            after == null -> before
            else -> "$before → $after"
        }
    }

    // The pot that went, on a line of its going, as `opens` reads it.
    private fun potOf(row: BlockRow, change: BlockChange): List<Pair<Int, String>>? {
        if (POT != change.from && POT != change.to) return null
        val gone = change.sign == "-"
        return (if (gone) listOf(row.payloadBefore, row.payloadAfter) else listOf(row.payloadAfter, row.payloadBefore)).filterNotNull()
            .firstNotNullOfOrNull { id -> ledger.payload(id)?.let { potFaces(it) { MinecraftServer.getServer().registryAccess() } } }
    }

    internal fun pressedBy(payloadId: Long): Pair<String, String?>? {
        val text = ledger.payload(payloadId)?.toString(Charsets.UTF_8) ?: return null
        return text.substringBefore(' ') to text.substringAfter(' ', "").ifEmpty { null }
    }

    // The letters of a sign, or the page a lectern was turned to, counted from one as the book itself does.
    private fun textOf(payloadId: Long): String? {
        val bytes = ledger.payload(payloadId) ?: return null
        val tag = attempt("reading payload $payloadId") { nbtOf(bytes) } ?: return null
        val sides = listOf("front_text", "back_text").mapNotNull { side ->
            val text = tag.get(side) ?: return@mapNotNull null
            SignText.CODEC.parse(NbtOps.INSTANCE, text).result().getOrNull()
                ?.getMessages(false)?.map { it.string }?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() }?.joinToString(" | ", "\"", "\"")
        }
        // The tag of a whole lectern names its book too: that is a lectern broken, not a page turned.
        val page = pageOf(bytes)?.takeUnless { tag.contains("Book") }?.let { tr("page ${it + 1}", "страница ${it + 1}") }
        return page ?: sides.takeIf { it.isNotEmpty() }?.joinToString(" / ")
    }
}

private object Words {
    fun signWords(sign: String) = when (sign) {
        "+" -> tr("+ added", "+ появилось, добавлено")
        "-" -> tr("- removed", "- убрано, взято")
        else -> tr("~ changed", "~ изменено")
    }

    fun potSide(side: Int) = when (side) {
        0 -> tr("front", "спереди")
        1 -> tr("left", "слева")
        2 -> tr("right", "справа")
        else -> tr("back", "сзади")
    }

    fun entityKindWords(row: EntityRow): String? = when (row.kind) {
        EntityKind.REMOVED -> tr("gone", "исчезновение")
        EntityKind.CREATED -> tr("brought in", "появление")
        EntityKind.CHANGED -> if (row.cause == Cause.ENTITY_HURT) tr("hurt", "ранение") else tr("changed", "изменение")
        EntityKind.MOVED -> if (row.cause == Cause.ENTITY_UNTIED) tr("untied", "отвязка") else tr("led away", "увод")
        EntityKind.TOTEM_POPPED -> tr("a totem took the death", "тотем спас от смерти")
        else -> null
    }

    // How it died says what nobody named cannot: dried out on land, crammed, fell.
    fun deathWords(death: String): String {
        val cause = death.removePrefix(TRANSFORMED)
        return if (death.startsWith(TRANSFORMED)) {
            tr("turned ($cause)", "превращение ($cause)")
        } else {
            tr("died of ${death.removePrefix("minecraft:")}", "причина смерти: ${death.removePrefix("minecraft:")}")
        }
    }

    fun fellOut(row: EntityRow) = tr("${row.drops.size} items fell out", "выпало предметов: ${row.drops.size}")

    fun entityDetails(row: EntityRow): List<String> = listOfNotNull(
        "${row.type} ${row.uuid}",
        entityKindWords(row),
        row.death?.let(::deathWords),
        fellOut(row).takeIf { row.kind != EntityKind.DROPPED && row.drops.isNotEmpty() },
    )
}

internal class Names(
    private val ledger: RocksItemLog,
    private val codec: ItemFormCodec,
    private val knownName: (UUID) -> String?,
) {
    internal fun who(actor: UUID?, confidence: Confidence, away: String? = null): Component {
        if (actor == null) return Ui.text(tr("nobody", "никто"), Ui.FAINT)
        if (actor == LIGHTNING) {
            val strike = tr("weather: a natural strike, no player", "гроза: природный удар, игрок ни при чём")
            return Ui.hover(Ui.text(tr("lightning", "молния"), Ui.MUTED), strike)
        }
        val name = playerName(actor)
        return flaggedName(name, confidence) ?: if (confidence == Confidence.NEARBY) {
            Ui.hover(
                Ui.text("($name)", Ui.MUTED),
                tr("only nearby", "был только рядом") + away?.let { tr(", $it blocks away", ", в $it блоках") }.orEmpty(),
            )
        } else {
            Ui.hover(Ui.text(name, Ui.WHO), tr("who did it", "кто это сделал"))
        }
    }

    /** Whose items a hopper carried; see [Senders]. */
    internal fun sent(sent: Sent?): Component {
        if (sent == null || sent.players.isEmpty()) {
            val why = tr("not traced to a player in the log", "по журналу не прослежено до игрока")
            return Ui.hover(Ui.text(tr("unknown", "неизвестно"), Ui.FAINT), why)
        }
        val said = Ui.text(sent.players.joinToString { "${playerName(it)}?" } + if (sent.whole) "" else "…", Ui.WHO)
        val how = tr(
            "whose it was: put in, thrown, or dropped at death; worked out from the log",
            "чей предмет: положил, бросил или выронил при смерти; вычислено по журналу",
        )
        val rest = tr("some of it came from elsewhere or was not traced", "часть пришла не от игроков или не прослежена")
        val older = tr("somebody's older stock may have lain in there too", "там мог лежать и чей-то более старый запас")
        return Ui.hover(said, listOfNotNull(how, rest.takeIf { !sent.whole }, older.takeIf { !sent.proven }))
    }

    internal fun placer(player: UUID): Component {
        val name = playerName(player)
        return Ui.hover(Ui.text(tr("placed by $name", "поставил $name"), Ui.MUTED), tr("who placed the hopper", "кто поставил воронку"))
    }

    /**
     * An item's name and amount (a named shulker box and a bare one are otherwise the same row), its hover the whole stack
     * when [whole], so the game draws what tells one from another: a pot's patterns, a book's enchantments, a tool's wear
     * ([damage], kept apart from the form). Not for a reader coordinates are hidden from (a lodestone compass carries its
     * lodestone's), nor for a folded line, whose rows may be worn differently, nor for a stack too big for a chat line.
     */
    internal fun item(itemFormId: Long, amount: Int, whole: Boolean, damage: Int? = null): Component {
        val key = itemKey(ledger, itemFormId) ?: return Ui.text("item form $itemFormId", Ui.THING)
        val shown = amount.coerceIn(1, 99)
        val form = ledger.form(itemFormId)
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

    internal fun customName(itemFormId: Long): String? {
        val form = ledger.form(itemFormId) ?: return null
        return attempt("decoding item form $itemFormId") { codec.decode(form, 1, null).get(DataComponents.CUSTOM_NAME)?.string }
    }

    internal fun holder(holder: Holder, hide: Boolean): Component = when (holder) {
        is PlayerInv, is PlayerEquip, is CreativeStash -> Ui.hover(Ui.text(playerName(holder.uuid), Ui.WHO), slotWords(holder))
        is PlayerCursor -> Ui.hover(Ui.text(playerName(holder.uuid), Ui.WHO), tr("cursor", "курсор"))
        is PlayerEnder -> Ui.hover(
            Component.text().append(Ui.text(playerName(holder.uuid), Ui.WHO)).append(Ui.text(" · ", Ui.FAINT))
                .append(Ui.block("minecraft:ender_chest").color(Ui.MUTED)).build(),
            Texts.slot(holder.slot),
        )
        is MenuSlot -> Ui.hover(Ui.text(menuName(holder.menuType), Ui.MUTED), tr("menu slot ${holder.slot}", "слот меню ${holder.slot}"))
        is Container -> Ui.hover(
            Ui.text(tr("container", "контейнер"), Ui.MUTED),
            placeText(holder.world, holder.x, holder.y, holder.z, hide),
            Texts.slot(holder.slot),
        )
        is WorldBlock -> Ui.hover(Ui.text(tr("block", "блок"), Ui.MUTED), placeText(holder.world, holder.x, holder.y, holder.z, hide))
        is EntitySlot -> entitySlot(holder)
        is ItemEntityRef -> Ui.hover(Ui.text(tr("on the ground", "на земле"), Ui.MUTED), "${holder.uuid}")
        is Nested -> Ui.hover(Ui.text(tr("inside", "внутри"), Ui.MUTED), "${holder.ownerId} #${holder.index}")
        Void -> Ui.hover(Ui.text("∅", Ui.FAINT), tr("nowhere: made or used up here", "нигде: появилось или израсходовано"))
    }

    private fun entitySlot(holder: EntitySlot): Component {
        val slot = Texts.slot(holder.slot)
        val name = knownName(holder.uuid)
            ?: return Ui.hover(Ui.text(tr("entity", "сущность"), Ui.MUTED), "${holder.uuid}", slot)
        return Ui.hover(Ui.text(name, Ui.WHO), tr("crafting grid, slot ${holder.slot}", "сетка крафта, слот ${holder.slot}"))
    }

    private fun menuName(id: Int): String = ledger.registries.keyOf(RegistryNamespace.MENU_TYPE, id)?.lowercase() ?: "type $id"

    private fun slotWords(holder: PlayerHolder): String = when (holder) {
        is PlayerInv -> tr("inventory, slot ${holder.slot}", "инвентарь, слот ${holder.slot}")
        is PlayerEquip -> tr("equipment, slot ${holder.slot}", "снаряжение, слот ${holder.slot}")
        else -> tr("creative stash, slot ${holder.slot}", "хранилище творчества, слот ${holder.slot}")
    }

    internal fun playerName(uuid: UUID): String = knownName(uuid) ?: uuid.toString()
}
