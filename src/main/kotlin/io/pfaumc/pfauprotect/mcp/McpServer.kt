package io.pfaumc.pfauprotect.mcp

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.pfaumc.pfauprotect.api.Access
import java.io.BufferedWriter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

// Longer than a request takes to come in and then waits for its turn and for its tool.
private val REQUEST_LIMIT = Duration.ofSeconds(45)
private val TURN_LIMIT = Duration.ofSeconds(10)

/**
 * Runs each request on a thread of its own, the reading of it included, and gives it up once [limit] is over: a caller who
 * never sends the rest of a request, with no key asked of them yet, would otherwise keep a thread from everybody else.
 */
internal fun timed(threads: ExecutorService, limit: Duration) = Executor { request ->
    threads.execute {
        val worker = Thread.currentThread()
        val watch = threads.submit {
            Thread.sleep(limit)
            worker.interrupt()
        }
        try {
            request.run()
        } finally {
            watch.cancel(true)
        }
    }
}

/**
 * The MCP add-on: Streamable HTTP at `/mcp`, every message a POST answered by one JSON body, with no sessions and
 * no stream. Who calls is told by `Authorization: Bearer`: a player's own token, or a trusted gateway's secret with
 * the player it acts for in `X-PfauProtect-Player` and, for an offline one, their permissions in
 * `X-PfauProtect-Permissions`. Every call goes into the audit log, without a token or a secret.
 */
internal class McpServer(
    address: String,
    port: Int,
    private val tools: McpTools,
    private val tokens: Tokens,
    private val secret: String,
    private val version: String,
    auditFile: Path,
    private val logger: Logger,
    private val nameOf: (UUID) -> String?,
) : AutoCloseable {
    private val secretBytes = secret.toByteArray(Charsets.UTF_8)
    private val audit: BufferedWriter = Files.newBufferedWriter(auditFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND)

    // Bound after the log is open, and a port already taken closes the log again: neither is left behind.
    private val server: HttpServer = try {
        HttpServer.create(InetSocketAddress(address, port), 0)
    } catch (failure: Exception) {
        audit.close()
        throw failure
    }

    // How many tool calls run at once: the lookups behind them share a few threads with everybody else's. Whose key is good is
    // known by then. The first to wait is the first to go.
    private val calls = Semaphore(CALLS, true)
    private val open = Openings()

    // Above `init`, as all the handler reads: a request may come in the moment the server starts.
    private val badCredentials = Refusals<Int>()
    private val tooMany = Refusals<UUID>()

    // No cap on how many at once: before the key is read all callers are alike, and strangers' slow requests would fill it.
    private val threads: ExecutorService = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("pfauprotect-mcp").factory())

    init {
        server.createContext("/mcp") { exchange ->
            try {
                handle(exchange)
            } catch (failure: Throwable) {
                logger.log(Level.WARNING, "an MCP request failed", failure)
                runCatching { send(exchange, 500, error(JsonNull.INSTANCE, INTERNAL_ERROR, "internal error")) }
            } finally {
                exchange.close()
            }
        }
        server.executor = timed(threads, REQUEST_LIMIT)
        server.start()
    }

    val port: Int get() = server.address.port

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
        synchronized(audit) { audit.close() }
    }

    private sealed interface Auth

    private class Caller(val access: Access, val mode: String) : Auth

    // The status that turns the request away.
    private class Rejected(val status: Int) : Auth

    private fun handle(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST") {
            exchange.responseHeaders.add("Allow", "POST")
            return send(exchange, 405, null)
        }
        when (val who = callerOf(exchange)) {
            is Rejected -> {
                if (who.status == 401) exchange.responseHeaders.add("WWW-Authenticate", "Bearer")
                rejected(who.status)
                send(exchange, who.status, null)
            }
            // Each holds its body until it is answered, and a caller may send any number at once.
            is Caller -> if (open.enter(who.access.player)) {
                try {
                    converse(exchange, who)
                } finally {
                    open.leave(who.access.player)
                }
            } else {
                tooMany.due(who.access.player)?.let { n -> record(who, exchange.requestId, "too_many") { addProperty("rejected", n) } }
                send(exchange, TOO_MANY, null)
            }
        }
    }

    private fun converse(exchange: HttpExchange, caller: Caller) {
        val body = exchange.requestBody.readNBytes(MAX_BODY + 1)
        if (body.size > MAX_BODY) {
            record(caller, exchange.requestId, "too_large")
            return send(exchange, 413, null)
        }
        val message = runCatching { JsonParser.parseString(body.toString(Charsets.UTF_8)) }.getOrNull()
        if (message == null || !message.isJsonObject) {
            record(caller, exchange.requestId, "bad_request")
            return send(
                exchange,
                400,
                error(JsonNull.INSTANCE, if (message == null) PARSE_ERROR else INVALID_REQUEST, "expected one JSON-RPC message"),
            )
        }
        reply(exchange, caller, message.asJsonObject)
    }

    private fun reply(exchange: HttpExchange, caller: Caller, request: JsonObject) {
        val method = request.get("method")?.takeIf { it.isJsonPrimitive }?.asString
        val id = request.get("id")
        // A notification, or a response to something this server never asks, wants no answer.
        if (method == null || id == null || id.isJsonNull) return send(exchange, 202, null)
        val params = request.get("params")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val answer = answer(id, method, params, caller, exchange.requestId)
        send(exchange, 200, answer)
    }

    // Which credential failed is not said.
    private fun callerOf(exchange: HttpExchange): Auth {
        val bearer = exchange.requestHeaders.getFirst("Authorization")?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()
            ?: return Rejected(401)
        return when {
            bearer.startsWith(Tokens.PREFIX) -> tokens.playerOf(bearer)?.let { Caller(Access(it), "token") } ?: Rejected(401)
            secret.isEmpty() || !MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), secretBytes) -> Rejected(401)
            else -> gatewayCaller(exchange)
        }
    }

    private fun gatewayCaller(exchange: HttpExchange): Auth {
        val player = exchange.requestHeaders.getFirst("X-PfauProtect-Player")
            ?.let { runCatching { UUID.fromString(it.trim()) }.getOrNull() }
            ?: return Rejected(400)
        // Present but empty is no permission at all: the gateway knows the player and found none.
        val granted = exchange.requestHeaders.getFirst("X-PfauProtect-Permissions")?.split(',')?.map {
            it.trim()
        }?.filter { it.isNotEmpty() }?.toSet()
        return Caller(Access(player, granted), "gateway")
    }

    private fun answer(id: JsonElement, method: String, params: JsonObject, caller: Caller, requestId: String?): JsonObject {
        var tool: String? = null
        var arguments: JsonObject? = null
        var outcome = "ok"
        val response = try {
            when (method) {
                "initialize" -> result(id, initialize(params))
                "ping" -> result(id, JsonObject())
                "tools/list" -> result(id, tree(mapOf("tools" to tools.list)))
                "tools/call" -> {
                    tool = params.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: throw BadArguments("tools/call needs a name")
                    arguments = params.get("arguments")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                    val done = calls.inTurn(TURN_LIMIT) { tools.call(tool, arguments, caller.access, token = caller.mode == "token") }
                    done.code?.let { outcome = it }
                    result(id, toolResult(done))
                }
                "resources/list" -> result(id, tree(mapOf("resources" to listOf(HOWTO_ENTRY))))
                "resources/read" -> {
                    val uri = params.get("uri")?.takeIf { it.isJsonPrimitive }?.asString
                    if (uri != HOWTO_URI) throw BadArguments("unknown resource: $uri")
                    val howto = mapOf("uri" to HOWTO_URI, "mimeType" to "text/markdown", "text" to tools.howto)
                    result(id, tree(mapOf("contents" to listOf(howto))))
                }
                else -> {
                    outcome = "unknown_method"
                    error(id, METHOD_NOT_FOUND, "unknown method: $method")
                }
            }
        } catch (bad: BadArguments) {
            outcome = "bad_arguments"
            error(id, INVALID_PARAMS, bad.message.orEmpty())
        } catch (failure: Exception) {
            logger.log(Level.WARNING, "the MCP tool $tool failed", failure)
            outcome = FAILED
            result(id, toolResult(refusal(FAILED, "The call failed; the server log has the details.")))
        }
        record(caller, requestId, outcome) { addCall(method, tool, arguments) }
        return response
    }

    // The version asked for when it is one of ours, else the newest we speak, as the protocol has it.
    private fun initialize(params: JsonObject): JsonObject {
        val asked = params.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
        return tree(
            mapOf(
                "protocolVersion" to (asked?.takeIf { it in PROTOCOL_VERSIONS } ?: PROTOCOL_VERSIONS.first()),
                "capabilities" to mapOf("tools" to mapOf("listChanged" to false), "resources" to emptyMap<String, Any>()),
                "serverInfo" to mapOf("name" to "PfauProtect", "version" to version),
                "instructions" to INSTRUCTIONS,
            ),
        )
    }

    private fun toolResult(done: ToolResult) = tree(
        mapOf(
            "content" to listOf(mapOf("type" to "text", "text" to GSON.toJson(done.structured))),
            "structuredContent" to done.structured,
            "isError" to done.isError,
        ),
    )

    // What was asked is left out where the request was turned away unread.
    private fun record(caller: Caller, requestId: String?, outcome: String, asked: JsonObject.() -> Unit = {}) {
        val line = JsonObject().apply {
            addProperty("time", Instant.now().toString())
            addProperty("mode", caller.mode)
            addProperty("player", caller.access.player.toString())
            nameOf(caller.access.player)?.let { addProperty("name", it) }
            asked()
            requestId?.let { addProperty("request_id", it.take(MAX_AUDIT_FIELD)) }
            addProperty("outcome", outcome)
        }
        write(line)
    }

    // Requests without a good credential: someone guessing tokens shows up without filling the disk.
    private fun rejected(status: Int) {
        val n = badCredentials.due(status) ?: return
        write(
            JsonObject().apply {
                addProperty("time", Instant.now().toString())
                addProperty("outcome", if (status == 401) "unauthorized" else "bad_request")
                addProperty("rejected", n)
            },
        )
    }

    private fun write(line: JsonObject) {
        runCatching {
            synchronized(audit) {
                audit.write(GSON.toJson(line))
                audit.newLine()
                audit.flush()
            }
        }.onFailure { logger.log(Level.WARNING, "the MCP audit log could not be written", it) }
    }

    private fun send(exchange: HttpExchange, status: Int, body: JsonObject?) {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1)
            return
        }
        // Gson leaves nulls out, and an answer to a message without an id to read has to say `"id":null`.
        val text = if (body.get("id")?.isJsonNull == true) body.toString() else GSON.toJson(body)
        val bytes = text.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun result(id: JsonElement, result: JsonObject) = tree(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))

    // The id is put in after the tree is built, which would leave a null out.
    private fun error(id: JsonElement, code: Int, message: String) =
        tree(mapOf("jsonrpc" to "2.0", "error" to mapOf("code" to code, "message" to message))).apply { add("id", id) }
}

/** Runs [call] once one of the permits is free, or tells the caller to come again when none is within [limit]. */
internal fun Semaphore.inTurn(limit: Duration, call: () -> ToolResult): ToolResult {
    if (!tryAcquire(limit.toMillis(), TimeUnit.MILLISECONDS)) return refusal(FAILED, "Too many calls at once; try again in a moment.")
    try {
        return call()
    } finally {
        release()
    }
}

internal const val HOWTO_URI = "pfauprotect://howto/investigate"

private val HOWTO_ENTRY = tree(
    mapOf(
        "uri" to HOWTO_URI,
        "name" to "investigate",
        "title" to "How to investigate with PfauProtect",
        "description" to "What the rows mean, the limits, and step by step: a theft, a griefing chain, a fight, a rollback.",
        "mimeType" to "text/markdown",
    ),
)

private const val INSTRUCTIONS =
    "PfauProtect's history of one Minecraft server: blocks, items, entities, chat, commands and fights. Read $HOWTO_URI " +
        "before an investigation. Rollbacks are only previewed; the moderator applies them in the game."

// The newest first: what an unknown version is answered with.
private val PROTOCOL_VERSIONS = listOf("2025-06-18", "2025-03-26")

private const val MAX_BODY = 1 shl 20
private const val CALLS = 4
private const val TOO_MANY = 429

// Requests of known callers read or answered at once, with a body of up to MAX_BODY each.
internal const val MAX_OPEN = 64

// And of one of them, or whoever sends slowly enough would keep everybody else out.
internal const val MAX_OPEN_EACH = 16
private const val MAX_AUDIT_FIELD = 128
private const val MAX_AUDIT_ARGUMENTS = 4096
private const val REJECTED_EVERY_MILLIS = 1000L
private const val PARSE_ERROR = -32700
private const val INVALID_REQUEST = -32600
private const val METHOD_NOT_FOUND = -32601
private const val INVALID_PARAMS = -32602
private const val INTERNAL_ERROR = -32603

// Who has how many requests open.
private class Openings {
    private val each = HashMap<UUID, Int>()

    @Synchronized
    fun enter(player: UUID): Boolean {
        val mine = each[player] ?: 0
        if (mine >= MAX_OPEN_EACH || each.values.sum() >= MAX_OPEN) return false
        each[player] = mine + 1
        return true
    }

    @Synchronized
    fun leave(player: UUID) {
        each.computeIfPresent(player) { _, n -> (n - 1).takeIf { it > 0 } }
    }
}

// Requests turned away unread, which cost whoever sends them next to nothing: at most one line a second for each [K].
// ponytail: the tail of a burst waits for the next one to be counted.
private class Refusals<K : Any> {
    private class Count(var since: Int = 0, var at: Long = 0)

    private val counts = HashMap<K, Count>()

    /** How many there were since the last line, this one included; null when no line is due yet. */
    @Synchronized
    fun due(of: K): Int? {
        val count = counts.getOrPut(of) { Count() }
        count.since++
        val now = System.currentTimeMillis()
        if (now - count.at < REJECTED_EVERY_MILLIS) return null
        count.at = now
        return count.since.also { count.since = 0 }
    }
}

private val HttpExchange.requestId: String? get() = requestHeaders.getFirst("X-Request-Id")

private fun JsonObject.addCall(method: String, tool: String?, arguments: JsonObject?) {
    addProperty("method", method.take(MAX_AUDIT_FIELD))
    tool?.let { addProperty("tool", it.take(MAX_AUDIT_FIELD)) }
    // A caller's arguments are as long as it likes; past the cap they are kept as cut text.
    arguments?.let {
        val text = GSON.toJson(it)
        if (text.length <= MAX_AUDIT_ARGUMENTS) add("arguments", it) else addProperty("arguments", text.take(MAX_AUDIT_ARGUMENTS) + "...")
    }
}
