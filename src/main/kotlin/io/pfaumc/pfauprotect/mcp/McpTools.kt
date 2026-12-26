package io.pfaumc.pfauprotect.mcp

import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.pfaumc.pfauprotect.Place
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.api.Access
import io.pfaumc.pfauprotect.api.Api
import io.pfaumc.pfauprotect.api.ChatRequest
import io.pfaumc.pfauprotect.api.LookupRequest
import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.command.MAX_LIMIT
import io.pfaumc.pfauprotect.rollback.PENDING_MILLIS
import org.bukkit.Bukkit
import org.bukkit.World
import java.time.OffsetDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Arguments a tool cannot take: a JSON-RPC error rather than a tool's own refusal. */
internal class BadArguments(message: String) : RuntimeException(message)

/** A tool's answer: what it found as JSON, or its refusal, which names its [code]. */
internal class ToolResult(val structured: JsonElement, val code: String? = null) {
    val isError: Boolean get() = code != null
}

internal val GSON: Gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

/** A JSON object of [fields], in their order; a null value is left out, as in every answer made from a map. */
internal fun tree(fields: Map<String, Any?>): JsonObject = GSON.toJsonTree(fields).asJsonObject

/**
 * The tools the MCP add-on offers, each a call of the [Api] made for the caller's [Access]. The words of `/pp
 * lookup` are put together from the arguments and read by its own parser, which keeps its limits.
 */
internal class McpTools(private val api: Api, private val version: String, private val worlds: () -> List<World> = Bukkit::getWorlds) {
    val list: JsonArray = JsonParser.parseString(resource("/mcp-tools.json")).asJsonArray

    val howto: String = resource("/mcp-howto.md")

    // The arguments each tool's schema names: one it does not, a typo of `radius` say, must not pass as unasked.
    private val takes: Map<String, Set<String>> = list.associate { tool ->
        val schema = tool.asJsonObject
        schema.get("name").asString to schema.getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet().toSet()
    }

    /** [token]: made with a player's own token, which is theirs to use only while they still hold `pfauprotect.mcp`. */
    fun call(name: String, args: JsonObject, access: Access, token: Boolean = false): ToolResult = try {
        val known = takes[name] ?: throw BadArguments("unknown tool: $name")
        val unknown = args.keySet() - known
        if (unknown.isNotEmpty()) throw BadArguments("$name takes no ${unknown.sorted().joinToString(", ")}")
        if (token) api.check(access, MCP_PERMISSION)
        ToolResult(GSON.toJsonTree(run(name, args, access)))
    } catch (refused: PfauProtectException) {
        refusal(refused.code, refused.message.orEmpty())
    }

    private fun run(name: String, args: JsonObject, access: Access): Any = when (name) {
        "server_info" -> {
            mapOf(
                "server" to Settings.serverName,
                "version" to version,
                "worlds" to worlds().map { mapOf("name" to it.name, "uuid" to it.uid, "environment" to it.environment.name.lowercase()) },
                "limits" to mapOf(
                    "max_radius" to Settings.maxRadius,
                    "max_rows" to MAX_LIMIT,
                    "preview_minutes" to PENDING_MILLIS / 60_000,
                    "max_rollback_positions" to Settings.maxRollbackPositions,
                ),
            )
        }
        "lookup" -> wait(api.lookupAs(placed(args, words(args, LOOKUP_WORDS)), access, here = true))
        "container_history" -> containerHistory(args, access)
        "actor_actions" -> {
            if (args.list("users").isEmpty()) throw BadArguments("actor_actions needs users")
            val request = LookupRequest(words = words(args, ACTOR_WORDS), since = args.moment("since"), until = args.moment("until"))
            wait(api.actorActionsAs(request, access))
        }
        "chat_pvp_log" -> chatPvpLog(args, access)
        "start_preview" -> startPreview(args, access)
        "preview_status" -> api.previewStatusAs(access)
        else -> throw BadArguments("unknown tool: $name")
    }

    private fun containerHistory(args: JsonObject, access: Access): Any {
        val radius = args.radius()?.takeIf { it > 0 }
        // One position reads its contents alone, which only a read without a radius keeps apart from the block;
        // an area reads the container rows of every chest in it, or the thefts alone: beside `a:container`, one more
        // action only adds its rows.
        val action = if (args.bool("steal") == true) "a:steal" else "a:container".takeIf { radius != null }.orEmpty()
        val part = if (radius == null) "part:contents" else "r:$radius"
        return wait(api.lookupAs(placed(args, words(args, CONTAINER_WORDS) + " $part $action"), access, here = true))
    }

    private fun chatPvpLog(args: JsonObject, access: Access): Any {
        // A world alone, without a radius, still filters lines to that world.
        val worldOnly = args.string("place") == null && args.int("radius") == null &&
            listOf("x", "y", "z").all { args.get(it)?.isJsonNull != false }
        val onlyWorld = if (worldOnly) args.string("world")?.let { worldOf(it).uid } else null
        val spot = if (onlyWorld != null) null else spotOf(args)
        val request = ChatRequest(
            words = words(args, CHAT_WORDS), since = args.moment("since"), until = args.moment("until"),
            kinds = args.list("kinds").toSet(), world = onlyWorld ?: spot?.world,
            x = spot?.x ?: 0, y = spot?.y ?: 0, z = spot?.z ?: 0, radius = args.radius(),
        )
        if (request.radius != null && spot == null) throw BadArguments("radius needs world, x, y and z, or place")
        return wait(api.chatAs(request, access))
    }

    private fun startPreview(args: JsonObject, access: Access): Any {
        val spot = spotOf(args)
        val request = LookupRequest(
            spot?.world,
            spot?.x ?: 0,
            spot?.y ?: 0,
            spot?.z ?: 0,
            words(args, PREVIEW_WORDS),
            args.moment("since"),
            args.moment("until"),
        )
        // A big area reads longer than a gateway waits: it is then running, and preview_status tells the rest.
        return try {
            wait(api.previewAs(access, request), PREVIEW_SECONDS)
        } catch (_: TimeoutException) {
            api.previewStatusAs(access)
        }
    }

    private fun placed(args: JsonObject, words: String): LookupRequest {
        val spot = spotOf(args) ?: throw BadArguments("world, x, y and z are required, or place")
        return LookupRequest(spot.world, spot.x, spot.y, spot.z, words, args.moment("since"), args.moment("until"))
    }

    // The place a call names: a token, or world with x, y and z; none when it names neither.
    private fun spotOf(args: JsonObject): Place? {
        val token = args.string("place")
        val loose = listOf("world", "x", "y", "z").filter { args.get(it)?.isJsonNull == false }
        if (token != null) {
            if (loose.isNotEmpty()) throw BadArguments("give place, or world, x, y and z, not both")
            return Places.decode(token, worlds().map { it.uid }) ?: throw BadArguments("unknown place")
        }
        if (loose.isEmpty()) return null
        val world = worldOf(args.string("world") ?: throw BadArguments("world is required"))
        val (x, y, z) = listOf("x", "y", "z").map { args.int(it) ?: throw BadArguments("$it is required") }
        return Place(world.uid, x, y, z)
    }

    private fun worldOf(name: String): World =
        worlds().firstOrNull { it.name == name || it.uid.toString() == name } ?: throw BadArguments("unknown world: $name")

    private fun words(args: JsonObject, takes: Set<String>): String =
        takes.mapNotNull(ArgumentWords(args, api::takesContainers)::of).joinToString(" ")

    private fun <T> wait(future: CompletableFuture<T>, seconds: Long = CALL_SECONDS): T = try {
        future.get(seconds, TimeUnit.SECONDS)
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    } catch (late: TimeoutException) {
        // The preview's own wait is answered by its status; any other read past this is too wide.
        if (seconds == PREVIEW_SECONDS) throw late
        throw PfauProtectException(FAILED, "The read took longer than $seconds s; narrow the time, the radius or the players.")
    }
}

// The arguments that are one word of `/pp lookup` each, by the prefix it is written with.
private val LIST_PREFIXES = mapOf("users" to "u:", "actions" to "a:", "include" to "i:", "exclude" to "e:")
private val TEXT_PREFIXES = mapOf("time" to "t:", "amount" to "amount:", "text" to "f:")
private val NUMBER_PREFIXES = mapOf("radius" to "r:", "page" to "page:", "limit" to "limit:", "as_of" to "asof:")
private val FLAG_WORDS = mapOf("pvp" to "a:pvp", "global" to "a:global", "local" to "a:local", "all" to "#all")

// Each argument a tool takes and the word it stands for; a value with a space in it would be read as two words.
private class ArgumentWords(private val args: JsonObject, private val takesContainers: (String) -> Boolean) {
    fun of(key: String): String? = when (key) {
        in LIST_PREFIXES -> listed(key)
        in TEXT_PREFIXES -> args.string(key)?.let { TEXT_PREFIXES.getValue(key) + oneWord(it) }
        in NUMBER_PREFIXES -> number(key)
        in FLAG_WORDS -> FLAG_WORDS[key].takeIf { args.bool(key) == true }
        "rolledback" -> args.bool(key)?.let { "rolledback:" + if (it) "yes" else "no" }
        "steal" -> steal()
        "words" -> args.string(key)
        else -> null
    }

    private fun oneWord(text: String): String {
        if (text.isBlank() || text.any { it.isWhitespace() }) throw BadArguments("'$text' cannot hold spaces or be empty")
        return text
    }

    private fun listed(key: String): String? = args.list(key).takeIf { it.isNotEmpty() }
        ?.let { LIST_PREFIXES.getValue(key) + it.joinToString(",", transform = ::oneWord) }

    private fun number(key: String): String? {
        val value: Number? = when (key) {
            "radius" -> args.radius()
            "as_of" -> args.moment(key)
            else -> args.int(key)
        }
        return value?.let { NUMBER_PREFIXES.getValue(key) + it }
    }

    // Beside other actions it adds the thefts to their rows, and the owner's withdrawals would read as thefts.
    private fun steal(): String? {
        if (args.bool("steal") != true) return null
        val named = args.list("actions") + args.string("words").orEmpty().split(' ')
            .filter { it.substringBefore(':').lowercase() in ACTION_KEYS }.map { it.substringAfter(':') }
        if (named.any(takesContainers)) throw BadArguments("steal takes no action with withdrawals in it: container, inventory, drop")
        return "a:steal"
    }
}

internal fun refusal(code: String, message: String) = ToolResult(tree(mapOf("error" to mapOf("code" to code, "message" to message))), code)

// Below zero the command's word for it means the whole world.
private fun JsonObject.radius(): Int? = int("radius")?.also { if (it < 0) throw BadArguments("radius must be 0 or more") }

private fun JsonObject.string(key: String): String? = get(key)?.takeIf { !it.isJsonNull }?.let {
    if (!it.isJsonPrimitive) throw BadArguments("$key must be a string")
    it.asString
}

private fun JsonObject.int(key: String): Int? = get(key)?.takeIf { !it.isJsonNull }?.let {
    runCatching {
        it.asJsonPrimitive.asNumber.toInt().takeIf { n -> n.toDouble() == it.asDouble }
    }.getOrNull() ?: throw BadArguments("$key must be a whole number")
}

private fun JsonObject.bool(key: String): Boolean? = get(key)?.takeIf { !it.isJsonNull }?.let {
    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) throw BadArguments("$key must be true or false")
    it.asBoolean
}

private fun JsonObject.list(key: String): List<String> {
    val value = get(key)?.takeIf { !it.isJsonNull } ?: return emptyList()
    if (!value.isJsonArray) throw BadArguments("$key must be a list of strings")
    return value.asJsonArray.map { if (it.isJsonPrimitive) it.asString else throw BadArguments("$key must be a list of strings") }
}

// Epoch millis, or ISO-8601 with its offset: an incident's time is handed over as a moment of somebody's clock.
internal fun JsonObject.moment(key: String): Long? = get(key)?.takeIf { !it.isJsonNull }?.let {
    val primitive = it.takeIf { e -> e.isJsonPrimitive }?.asJsonPrimitive ?: throw BadArguments("$key must be epoch millis or ISO-8601")
    if (primitive.isNumber) return@let primitive.asLong
    primitive.asString.toLongOrNull() ?: runCatching { OffsetDateTime.parse(primitive.asString).toInstant().toEpochMilli() }.getOrNull()
        ?: throw BadArguments("$key must be epoch millis or ISO-8601 with an offset, like 2026-11-04T14:00:00+03:00")
}

private fun resource(path: String): String = McpTools::class.java.getResource(path)!!.readText()

internal const val FAILED = "failed"

private val ACTION_KEYS = setOf("a", "action")
private const val MCP_PERMISSION = "pfauprotect.mcp"

private const val CALL_SECONDS = 18L
private const val PREVIEW_SECONDS = 15L

private val LOOKUP_WORDS =
    setOf(
        "users", "time", "radius", "actions", "include", "exclude", "amount", "rolledback", "steal", "page", "as_of", "limit", "all",
        "words",
    )
private val CONTAINER_WORDS = setOf("users", "time", "page", "as_of", "limit", "all")
private val ACTOR_WORDS =
    setOf("users", "time", "actions", "include", "exclude", "amount", "rolledback", "page", "as_of", "limit", "all")
private val CHAT_WORDS =
    setOf("users", "time", "text", "pvp", "global", "local", "exclude", "page", "as_of", "limit", "all")
private val PREVIEW_WORDS = setOf("users", "time", "radius", "actions", "include", "exclude", "words")
