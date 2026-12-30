package io.pfaumc.pfauprotect.command

import com.mojang.brigadier.Command
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Running
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.bytesUnder
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.tr
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.plugin.Plugin
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import java.util.logging.Level

// The youngest history a purge may delete: a day, so a rollback of today always has its rows.
private const val PURGE_MIN_SECONDS = 86_400L
private const val BYTES_PER_MEGABYTE = 1_048_576.0

internal fun Plugin.purgeHistory(running: Running, sender: CommandSender, age: String, confirm: Boolean): Int {
    val seconds = durationOrNull(age)?.takeIf { it >= PURGE_MIN_SECONDS }
    if (seconds == null || confirm && running.rollbacks.runningSince() != null) {
        sender.say(purgeRefusal(seconds))
        return 0
    }
    sender.say(purgeStarting(age, confirm))
    offThread(
        sender,
        "the purge failed",
        tr("The purge failed; the server log has the details.", "Очистка не удалась; подробности в логе сервера."),
    ) {
        val work = { purge(running, sender, age, seconds, confirm) }
        // Counting deletes nothing, and a rollback may run beside it.
        if (!confirm) work() else if (!running.rollbacks.alone(work)) sender.say(purgeRefusal(seconds))
    }
    return Command.SINGLE_SUCCESS
}

private fun purge(running: Running, sender: CommandSender, age: String, seconds: Long, confirm: Boolean) {
    val cutoff = System.currentTimeMillis() - seconds * MILLIS_PER_SECOND
    running.drainAll()
    val (entries, openings) = running.ledger.purgeBefore(cutoff, dryRun = !confirm)
    var rows = 0
    var entities = 0
    for (world in running.blocks.worlds) {
        val (r, e) = running.blocks.get(world)?.purgeBefore(cutoff, dryRun = !confirm) ?: continue
        rows += r
        entities += e
    }
    val lines = running.chat.purgeBefore(cutoff, dryRun = !confirm)
    sender.say(purged(confirm, age, PurgeCounts(entries, rows, entities, lines, openings)))
}

// A task that dies off the region threads would leave the sender staring at a command that answered nothing, so any
// failure is logged and told to them.
@Suppress("TooGenericExceptionCaught")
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

// What stops a purge before it starts: an age that is no age, or else a rollback that is running.
private fun purgeRefusal(seconds: Long?) = if (seconds == null) {
    tr(
        "Purge refused: give an age of at least a day, for example 90d.",
        "Очистка отклонена: укажи возраст не меньше дня, например 90d.",
    )
} else {
    tr("Purge refused: a rollback or another purge is running.", "Очистка отклонена: идёт откат или другая очистка.")
}

private fun purgeStarting(age: String, confirm: Boolean) = if (confirm) {
    tr("Purging everything older than $age; this walks the whole journal.", "Удаляю всё старше $age; это проход по всему журналу.")
} else {
    tr("Counting what a purge of everything older than $age would delete.", "Считаю, что удалит очистка всего старше $age.")
}

private class PurgeCounts(val items: Number, val blocks: Number, val entities: Number, val chat: Number, val openings: Number)

private fun purged(confirm: Boolean, age: String, counts: PurgeCounts): String = with(counts) {
    if (confirm) {
        tr(
            "Purged $items item rows, $blocks block rows, $entities entity rows, $chat chat lines; " +
                "$openings opening balances written.",
            "Удалено строк: предметов $items, блоков $blocks, сущностей $entities, чата $chat; " +
                "записано начальных остатков: $openings.",
        )
    } else {
        tr(
            "A purge would delete $items item rows, $blocks block rows, $entities entity rows, $chat chat lines; " +
                "$openings opening balances to write. /pp purge $age confirm runs it.",
            "Очистка удалит строк: предметов $items, блоков $blocks, сущностей $entities, чата $chat; " +
                "запишет начальных остатков: $openings. /pp purge $age confirm запустит её.",
        )
    }
}

internal fun Plugin.showStatus(running: Running, sender: CommandSender) {
    offThread(
        sender,
        "the status failed",
        tr("The status failed; the server log has the details.", "Состояние не удалось получить; подробности в логе сервера."),
    ) {
        val folder = dataFolder.toPath()
        sender.sendMessage(Ui.text("PfauProtect ${pluginMeta.version} · " + tr("status", "состояние"), Ui.FAINT))
        val ledgerSize = megabytes(folder.resolve("ledger"))
        sender.say(
            tr(
                "  ledger $ledgerSize, ${running.ledger.backlog} transfers waiting to be written",
                "  журнал предметов $ledgerSize, ждут записи перемещений: ${running.ledger.backlog}",
            ),
        )
        for (world in server.worlds) {
            val log = running.blocks.get(world.uid)
            sender.say(
                if (log == null) {
                    tr("  ${world.name}: not recorded (config.yml)", "  ${world.name}: не записывается (config.yml)")
                } else {
                    val size = megabytes(folder.resolve("blocks").resolve(world.uid.toString()))
                    tr(
                        "  ${world.name}: $size, ${log.backlog} changes waiting to be written",
                        "  ${world.name}: $size, ждут записи изменений: ${log.backlog}",
                    )
                },
            )
        }
        val unexplained = running.uncovered.peek()
        sender.say(
            if (unexplained == null) {
                tr("  unexplained since the last report: nothing", "  необъяснённое с прошлого отчёта: ничего")
            } else {
                tr("  unexplained since the last report: $unexplained", "  необъяснённое с прошлого отчёта: $unexplained")
            },
        )
        for (warning in running.ledger.registries.fillPhrases()) sender.say("  " + warning.text)
        val since = running.rollbacks.runningSince()
        if (since == null) {
            sender.say(tr("  rollback: none running", "  откат: не идёт"))
        } else {
            val seconds = (System.currentTimeMillis() - since) / MILLIS_PER_SECOND
            sender.say(tr("  rollback: one running for $seconds s", "  откат: идёт уже $seconds с"))
        }
    }
}

private fun megabytes(dir: Path): String = "%.1f MB".format(Locale.ROOT, bytesUnder(dir) / BYTES_PER_MEGABYTE)

// Waits for every writer first, so a hand-run check does not report the last thing done as a finding. The
// passes are the caller's: they live in check/, which this package may not depend on.
internal fun Plugin.runSelfChecks(
    running: Running,
    sender: CommandSender,
    passes: (report: (String, String) -> Unit, hide: Boolean) -> Unit,
) {
    sender.say(
        tr(
            "Running both self-checks to the end; this reads the whole journal.",
            "Запускаю обе самопроверки до конца; это читает весь журнал.",
        ),
    )
    offThread(
        sender,
        "the self-checks failed",
        tr("The self-checks failed; the server log has the details.", "Самопроверки не удались; подробности в логе сервера."),
    ) {
        running.drainAll()
        passes({ en, ru -> sender.say(tr(en, ru)) }, Places.hidden(sender))
    }
}

// Everything from where this journal begins is in it already; brought over again it would be here twice.
internal fun importRefusal(moment: Long, journalStart: Long?, from: String, path: String): String? = when {
    journalStart != null && moment > journalStart -> {
        val begins = Instant.ofEpochMilli(journalStart)
        tr(
            "Import refused: this journal begins at $begins; until may not be later.",
            "Импорт отклонён: этот журнал начинается в $begins; 'until' не может быть позже.",
        )
    }
    from != "copy" && from != "live" -> tr(
        "Import refused: say copy for a copy of the file, live for the file CoreProtect writes.",
        "Импорт отклонён: укажи 'copy' для копии файла или 'live' для файла, в который пишет CoreProtect.",
    )
    !Files.isRegularFile(Path.of(path)) -> tr("Import refused: there is no file $path.", "Импорт отклонён: файла $path нет.")
    else -> null
}
