package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.capture.shown
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLine

private const val CHAT_TAG = 0
private const val COMMAND_TAG = 1
private const val SESSION_TAG = 2

/** Chat, commands, joins and quits: what a player said and did, from `co_chat`, `co_command` and `co_session`. */
internal class CoreProtectChats(private val run: CoreProtectRun) {
    fun chat(rows: List<CpMessage>) = write("co_chat", CHAT_TAG, rows, { ChatKind.CP_CHAT }, { it.text })

    // A login carries a password, as it does when the capture takes it.
    fun commands(rows: List<CpMessage>) =
        write("co_command", COMMAND_TAG, rows, { ChatKind.CP_COMMAND }, { shown(it.text, Settings.hiddenCommands) })

    fun sessions(rows: List<CpSession>) =
        write("co_session", SESSION_TAG, rows, { if (it.joined) ChatKind.CP_JOIN else ChatKind.CP_QUIT }, { "" })

    private fun <R : CpRow> write(name: String, tag: Int, rows: List<R>, kind: (R) -> ChatKind, text: (R) -> String) {
        val lines = rows.mapNotNull { row ->
            val player = run.player(row.user)
            if (player == null) run.counts.add("$name not a player")
            player?.let {
                val line = ChatLine(row.millis, kind(row), it, text(row), run.maps.worlds[row.wid].orEmpty(), row.x, row.y, row.z)
                line to CoreProtectImport.chatSequence(tag, row.rowid)
            }
        }
        run.journals.chat.importLines(lines)
        run.counts.add("chat lines", lines.size.toLong())
    }
}
