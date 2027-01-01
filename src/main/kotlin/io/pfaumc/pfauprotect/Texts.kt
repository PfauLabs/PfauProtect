package io.pfaumc.pfauprotect

import org.bukkit.command.CommandSender

/** Says a line as it is given: the caller wrote it with tr(), in the language config.yml names. */
fun CommandSender.say(text: String) = sendMessage(text)

/** The same, with the item ids it names drawn as the game's names of the items, in the reader's language. */
fun CommandSender.sayNamed(text: String) = sendMessage(Ui.named(text))

/**
 * A line made in both languages, for a reader that takes English whatever config.yml says (the API, the server log)
 * and chat, which takes [text]. [toString] is the English, so a template can carry it on.
 */
class Phrase(val en: String, val ru: String) {
    val text get() = tr(en, ru)

    override fun toString() = en
}

/** Phrases several callers say; each reads the language when asked, never once at start-up. */
object Texts {
    /** The English of [blockLogClosed], which the API hands out as a note whatever the language. */
    const val BLOCK_LOG_CLOSED_EN = "This world's block log is not open."

    val blockLogClosed get() = tr(BLOCK_LOG_CLOSED_EN, "Журнал блоков этого мира не открыт.")
    val lookupFailed get() = tr("The lookup failed; the server log has the details.", "Поиск не удался; подробности в логе сервера.")

    /** The English of [rollbackFailed], which the API hands out as a refusal whatever the language. */
    const val ROLLBACK_FAILED_EN = "The rollback failed; the server log has the details."

    val rollbackFailed get() = tr(ROLLBACK_FAILED_EN, "Откат не удался; подробности в логе сервера.")
    val onlyPlayerInspects get() = tr("Only a player can use the inspector.", "Инспектором может пользоваться только игрок.")
    val chatFailed
        get() = tr("The chat lookup failed; the server log has the details.", "Поиск по чату не удался; подробности в логе сервера.")
    val page get() = tr("page", "стр.")
    val close get() = tr("Close", "Закрыть")

    fun slot(slot: Int) = tr("slot $slot", "слот $slot")

    val chatReadCut get() = tr(
        "No such page in what was read, and the read stopped before the whole log was seen; narrow it with time: or user:.",
        "В прочитанном такой страницы нет, а чтение остановилось раньше, чем увидело весь журнал; сузь его через time: или user:.",
    )
    val nothingSaid get() = tr("Nothing said or run matches.", "Ничего сказанного или выполненного не найдено.")
    val teleportSpectatorOnly get() = tr("Teleport only works in spectator mode.", "Телепорт работает только в режиме наблюдателя.")
    val creativeRefused get() = tr("That is not available in creative mode.", "Это недоступно в творческом режиме.")
    val creativeBlockRefused get() = tr("That block is not available in creative mode.", "Этот блок недоступен в творческом режиме.")
}
