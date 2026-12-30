package io.pfaumc.pfauprotect.api

import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.lookupsOf
import io.pfaumc.pfauprotect.storage.ChatLine
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.stub
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** The API over both planes, and what is asked of it. */
@ExtendWith(Vanilla::class)
internal open class ApiFixture : BothPlanes() {
    protected val carol: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000c0")
    protected val players = mapOf("Alice" to alice, "Bob" to bob, "Carol" to carol)
    protected val form = byteArrayOf(3)
    private var chat: ChatLog? = null

    protected fun api(
        ask: (Access, String) -> Boolean? = { _, _ -> true },
        playerOf: (UUID) -> Player? = { null },
        preview: (CommandSender, LookupTarget, LookupQuery, (PreviewResult) -> Unit) -> Unit = { _, _, _, _ -> },
        pendingSince: (UUID) -> Long? = { null },
        plugin: Plugin = stub(Plugin::class.java),
    ): Api {
        val names = players.entries.associate { (name, id) -> id to name }
        val lookups = lookupsOf(shared, logs, idOfName = players::get, nameOf = names::get)
        val log = chat ?: ChatLog(dir.resolve("chat")).also { chat = it }
        val changes = PluginChanges(logs, shared)
        return Api(plugin, lookups, log, changes, preview, pendingSince, playerOf, ask)
    }

    // The chat log writes on a thread of its own and has nothing to wait on but its close.
    protected fun said(vararg lines: ChatLine) {
        ChatLog(dir.resolve("chat")).use { log -> lines.forEach(log::submit) }
    }

    @AfterEach
    fun closeChat() {
        chat?.close()
    }

    protected fun <T> CompletableFuture<T>.answer(): T = get(30, TimeUnit.SECONDS)

    protected fun CompletableFuture<*>.refusal(): PfauProtectException =
        assertThrows<ExecutionException> { answer() }.cause as PfauProtectException

    protected fun at(words: String = "", since: Long? = null, until: Long? = null) = LookupRequest(world, 10, 64, -3, words, since, until)
}
