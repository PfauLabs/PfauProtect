package io.pfaumc.pfauprotect.api

import com.mojang.brigadier.exceptions.CommandSyntaxException
import io.pfaumc.pfauprotect.COORDINATES_PERMISSION
import io.pfaumc.pfauprotect.LOOKUP_PERMISSION
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ROLLBACK_PERMISSION
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.ChatRead
import io.pfaumc.pfauprotect.command.ChatRun
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.Lookups
import io.pfaumc.pfauprotect.command.Part
import io.pfaumc.pfauprotect.command.chatActionsOf
import io.pfaumc.pfauprotect.command.chatPlayers
import io.pfaumc.pfauprotect.command.chestTwinOf
import io.pfaumc.pfauprotect.command.lookupTargetAt
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.command.readChat
import io.pfaumc.pfauprotect.command.refuse
import io.pfaumc.pfauprotect.command.targetOr
import io.pfaumc.pfauprotect.rollback.PENDING_MILLIS
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.EntityRow
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.IllegalPluginAccessException
import org.bukkit.plugin.Plugin
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** The API's calls; the MCP add-on makes the same ones with what a gateway vouched for in [Access]. */
internal class Api(
    private val plugin: Plugin,
    private val lookups: Lookups,
    private val chatLog: ChatLog,
    private val changes: PluginChanges,
    // Rollbacks.preview and pendingSince.
    private val startPreview: (CommandSender, LookupTarget, LookupQuery, (PreviewResult) -> Unit) -> Unit,
    private val pendingSince: (UUID) -> Long?,
    private val playerOf: (UUID) -> Player? = Bukkit::getPlayer,
    private val ask: (Access, String) -> Boolean? = { access, permission -> allowed(access, permission) },
) : PfauProtectApi {
    // The newest preview asked through the API, per player. Two asked within one millisecond share a time, so each
    // gets its own id to tell whose entry it is.
    private class Asked(val id: Long, val at: Long, @Volatile var result: PreviewResult = PreviewResult("running")) {
        // The one before it, once this one is refused: whoever still falls back to it is told of that one as it stands.
        @Volatile
        var instead: Asked? = null
    }
    private val previews = ConcurrentHashMap<UUID, Asked>()
    private val asks = AtomicLong()

    // Its own threads: a wide read or an offline player's LuckPerms answer blocks, and the common pool is everyone's.
    // ponytail: a fixed pool, the calls past it wait in its queue; a cap on that queue if callers pile up.
    private val threads = Executors.newFixedThreadPool(THREADS) { Thread(it, "pfauprotect-api").apply { isDaemon = true } }

    fun close() {
        threads.shutdownNow()
    }

    // A chat line names its world; a place token needs the id. Not a constructor parameter: `ask` stays the trailing lambda.
    internal var worldIdOf: (String) -> UUID? = { name -> Bukkit.getWorlds().firstOrNull { it.name == name }?.uid }

    // The tests' stub plugin has no server: no world to ask there.
    private val serverOf: () -> org.bukkit.Server? = { plugin.server }

    // Trusted code (no access) reads real coordinates. A caller whose permission cannot be told is treated as lacking it.
    private fun hidden(access: Access?) = Settings.hideCoordinates && access != null && ask(access, COORDINATES_PERMISSION) != true

    /** Throws unless the caller holds [permission]. */
    fun check(access: Access, permission: String) = require(access, permission, ask)

    override val serverName: String get() = Settings.serverName

    override fun lookup(at: Location, words: String): CompletableFuture<List<String>> {
        val lines = Collections.synchronizedList(ArrayList<String>())
        val sender = Bukkit.createCommandSender { lines += PlainTextComponentSerializer.plainText().serialize(it) }
        return off {
            val query = parseLookupQuery(words)
            lookups.report(sender, query.targetOr(lookupTargetAt(at)), query)
            lines.toList()
        }
    }

    override fun previewRollback(sender: CommandSender, at: Location, words: String) =
        startPreview(sender, lookupTargetAt(at), parseLookupQuery(words)) {}

    override fun logChange(actor: UUID?, block: Block, before: BlockData, after: BlockData) = changes.file(actor, block, before, after)

    override fun lookup(request: LookupRequest, asPlayer: UUID?) = lookupAs(request, asPlayer?.let(::Access))

    override fun actorActions(request: LookupRequest, asPlayer: UUID?) = actorActionsAs(request, asPlayer?.let(::Access))

    override fun chat(request: ChatRequest, asPlayer: UUID?) = chatAs(request, asPlayer?.let(::Access))

    override fun preview(player: UUID, request: LookupRequest) = previewAs(Access(player), request)

    /**
     * [here] keeps a lookup at its place when it names players: `/pp lookup u:X` without a radius reads all X did,
     * which a tool about one place must not turn into. `r:global` said outright still is that.
     */
    fun lookupAs(request: LookupRequest, access: Access?, here: Boolean = false): CompletableFuture<LookupPage> = off {
        require(access, LOOKUP_PERMISSION, ask)
        val parsed = queryOf(request.words, request.since, request.until).pinned().copy(hide = hidden(access))
        val query = if (here && parsed.impliedGlobal) parsed.copy(radius = null, impliedGlobal = false) else parsed
        val world = request.world ?: query.atWorld ?: query.event?.world?.takeIf { query.at == null } ?: refuse("A lookup needs a world.")
        val asked = query.targetOr(LookupTarget(world, request.x, request.y, request.z, "${request.x} ${request.y} ${request.z}"))
        val target = if (query.part != Part.BLOCK && query.radius == null) withTwin(asked) else asked
        lookups.rows.pageOf(lookups.find(target, query), query)
    }

    /**
     * The other half of a double chest standing at [target], asked where it stands. A chunk not in memory is not
     * loaded for it: there the journal says what stands.
     */
    private fun withTwin(target: LookupTarget): LookupTarget =
        serverOf()?.let { standing(it, target) } ?: target.copy(twin = lookups.twinOf(target))

    private fun standing(server: org.bukkit.Server, target: LookupTarget): LookupTarget? {
        val world = server.getWorld(target.world) ?: return null
        val found = CompletableFuture<LookupTarget?>()
        // A plugin going down refuses the task, and a lagging region may not get to it.
        return try {
            server.regionScheduler.execute(plugin, world, target.x shr 4, target.z shr 4) {
                val loaded = world.isChunkLoaded(target.x shr 4, target.z shr 4)
                found.complete(if (loaded) target.copy(twin = chestTwinOf(world.getBlockAt(target.x, target.y, target.z))) else null)
            }
            found.get(TWIN_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: IllegalPluginAccessException) {
            null
        }
    }

    /** Whether a word of `action:` takes withdrawals by whatever name: beside `steal` the owner's would read as thefts. */
    fun takesContainers(word: String) = word.split(',', '&').any { Action.of(it) in setOf(Action.CONTAINER, Action.REMOVE) }

    fun actorActionsAs(request: LookupRequest, access: Access?): CompletableFuture<LookupPage> = off {
        require(access, LOOKUP_PERMISSION, ask)
        val query = queryOf(request.words, request.since, request.until).pinned().copy(hide = hidden(access))
        val local = query.radius?.takeIf { !query.global } ?: query.at ?: query.event ?: query.part.word ?: query.players.firstOrNull()
        if (local != null) refuse("A player's actions are read in every world: radius:, at:, event:, part: and player: say nothing here.")
        lookups.rows.pageOf(lookups.findAllWorlds(query), query)
    }

    fun chatAs(request: ChatRequest, access: Access?): CompletableFuture<ChatPage> = off {
        require(access, LOOKUP_PERMISSION, ask)
        val query = queryOf(request.words, request.since, request.until, chat = true).pinned().copy(hide = hidden(access))
        lookups.requireKnown(chatPlayers(query))
        val kinds = request.kinds.map { it.lowercase() }.toSet()
        requireReadable(request, kinds)
        val near = areaOf(request)
        val read = linesOf(request, query, kinds, near)
        val (found, deathsComplete) = deathsOf(query, kinds)
        val deaths = found.filter { (world, row) -> request.world == null || near(Ui.worldName(world), row.x, row.y, row.z) }
        // Entries (a token each, when hidden) are made after the page is cut, not for every row before it.
        // Stable: equal times keep their order.
        val merged = (
            read.runs.map { it.first.timestamp to { entryOf(it, query.hide) } } +
                deaths.map { (world, row) -> row.timestamp to { deathOf(world, row, query.hide) } }
            ).sortedByDescending { it.first }
        val lines = merged.drop(query.limit * (query.page - 1)).take(query.limit).map { it.second() }
        // A death read cut short may have older deaths behind it.
        ChatPage(lines, query.page, merged.size > query.limit * query.page || read.cut || !deathsComplete, query.asOf)
    }

    private fun requireReadable(request: ChatRequest, kinds: Set<String>) {
        val unknown = kinds - CHAT_KINDS
        if (unknown.isNotEmpty()) refuse("Unknown kind: ${unknown.joinToString(", ")}; expected ${CHAT_KINDS.joinToString(", ")}.")
        if (request.radius != null && request.world == null) refuse("A radius needs a world and x/y/z.")
        if (request.radius != null && request.radius !in 0..Settings.maxRadius) refuse("A radius is from 0 to ${Settings.maxRadius}.")
    }

    // Whether a place of a world by its name lies within the request's radius, else in its world, else anywhere.
    private fun areaOf(request: ChatRequest): (String, Int, Int, Int) -> Boolean {
        val worldName = request.world?.let { Ui.worldName(it) }
        return { world, x, y, z ->
            val radius = request.radius
            if (radius == null) {
                worldName == null || world == worldName
            } else {
                world == worldName && maxOf(abs(x - request.x), abs(y - request.y), abs(z - request.z)) <= radius
            }
        }
    }

    private fun linesOf(request: ChatRequest, query: LookupQuery, kinds: Set<String>, near: (String, Int, Int, Int) -> Boolean): ChatRead {
        val said = lookups.chatFilter(query)
        if (kinds == setOf("death")) return ChatRead(emptyList(), false)
        return readChat(chatLog, query) { line ->
            // `chat` is chat whichever half, or none known.
            (kinds.isEmpty() || line.kind.name.lowercase() in kinds || "chat" in kinds && line.kind.said) && said(line) &&
                (request.world == null || near(line.world, line.x, line.y, line.z))
        }
    }

    // A death has no text to filter on, is no chat line to exclude a player's from, and is none of the chat's actions.
    private fun deathsOf(query: LookupQuery, kinds: Set<String>): Pair<List<Pair<UUID, EntityRow>>, Boolean> {
        val wanted = (kinds.isEmpty() || "death" in kinds) && query.users.isNotEmpty() && query.filter == null &&
            query.excluded.isEmpty() && chatActionsOf(query).isEmpty()
        return if (wanted) lookups.deaths(query) else emptyList<Pair<UUID, EntityRow>>() to true
    }

    fun previewAs(access: Access, request: LookupRequest): CompletableFuture<PreviewResult> {
        val result = CompletableFuture<PreviewResult>()
        val id = asks.incrementAndGet()
        // Before its turn comes: with every thread busy, the status would still tell of the one before.
        val mine = Asked(id, System.currentTimeMillis())
        val before = previews.put(access.player, mine)
        off {
            require(access, ROLLBACK_PERMISSION, ask)
            // No `hide` here: the sender is the online player themselves, whom Rollbacks.preview asks for coordinates.
            val query = queryOf(request.words, request.since, request.until)
            val player = playerOf(access.player)
                ?: throw PfauProtectException(PfauProtectException.OFFLINE, "A preview is shown in the game, and the player is not online.")

            // Its own entry alone, also while a newer one hides it: refused, that one leaves this to be told of again.
            fun settle(to: PreviewResult?) {
                mine.result = to ?: NONE
            }
            val left = {
                settle(null)
                result.completeExceptionally(PfauProtectException(PfauProtectException.OFFLINE, LEFT))
            }
            // Where the player stands is theirs to read, on their own thread; the preview reads off it from there.
            val scheduled = player.scheduler.run(plugin, {
                val target = if (request.world == null) {
                    query.targetOr(lookupTargetAt(player.location))
                } else {
                    query.targetOr(LookupTarget(request.world, request.x, request.y, request.z, "${request.x} ${request.y} ${request.z}"))
                }
                startPreview(player, target, query) { done ->
                    settle(done)
                    result.complete(done)
                }
            }, { left() })
            if (scheduled == null) left()
        }.whenComplete { _, failure ->
            if (failure != null) {
                // Never begun, it took nothing from the one before.
                mine.result = NONE
                mine.instead = before
                previews.computeIfPresent(access.player) { _, current -> if (current.id == id) before else current }
                result.completeExceptionally(failure.cause ?: failure)
            }
        }
        return result
    }

    fun previewStatusAs(access: Access): PreviewResult {
        require(access, ROLLBACK_PERMISSION, ask)
        return previewStatus(access.player)
    }

    // A ready preview stops being one once it is applied, dropped, replaced or lapses; one still running past what
    // a read takes has failed somewhere that could not say so. A long window reads for minutes.
    override fun previewStatus(player: UUID): PreviewResult {
        val asked = generateSequence(previews[player]) { it.instead }.lastOrNull() ?: return NONE
        val last = asked.result
        val stands = when {
            last.status == "running" -> System.currentTimeMillis() - asked.at <= READ_MILLIS
            last.expiresAt == null -> true
            else -> pendingSince(player)?.let { it + PENDING_MILLIS } == last.expiresAt
        }
        return if (stands) last else NONE
    }

    private fun entryOf(run: ChatRun, hide: Boolean): ChatEntry {
        val line = run.first
        val placed = line.world.isNotEmpty()
        val hit = line.hit?.let {
            HitInfo(player(line.player), player(it.victim), run.damage, line.text.ifEmpty { null }, it.confidence.name.lowercase())
        }
        // A teleport typed in a command names a place like any other.
        val typed = line.kind == ChatKind.COMMAND || line.kind == ChatKind.CP_COMMAND
        val text = if (hide && typed) Places.redactTeleport(line.text) else line.text
        val entry = ChatEntry(
            line.timestamp, line.kind.name.lowercase(), player(line.player), text,
            line.world.takeIf { placed }, line.x.takeIf { placed }, line.y.takeIf { placed }, line.z.takeIf { placed }, hit, run.rows,
        )
        // A world that is no longer loaded has no token: its line then carries no place at all.
        return if (hide && placed) withToken(entry, worldIdOf(line.world), line.x, line.y, line.z) else entry
    }

    private fun withToken(entry: ChatEntry, world: UUID?, x: Int, y: Int, z: Int) =
        entry.copy(world = null, x = null, y = null, z = null, place = world?.let { Places.text(it, x, y, z) })

    // A death with nobody behind it (a fall, lava, a mob) has no attacker; `via` is what killed, `death` how.
    private fun deathOf(world: UUID, row: EntityRow, hide: Boolean): ChatEntry {
        val victim = player(row.uuid)
        val hit = HitInfo(row.actor?.let(::player), victim, 0f, row.via, row.confidence.name.lowercase())
        val entry = ChatEntry(row.timestamp, "death", victim, row.death.orEmpty(), Ui.worldName(world), row.x, row.y, row.z, hit, 1)
        return if (hide) withToken(entry, world, row.x, row.y, row.z) else entry
    }

    private fun player(uuid: UUID) = PlayerRef(uuid, lookups.knownName(uuid))

    private fun <T> off(task: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(task, threads)
}

private val NONE = PreviewResult("none")

private const val THREADS = 4

// A region task waits behind at most a tick or two of a lagging region; past that the other half is looked for in the journal.
private const val TWIN_SECONDS = 2L

// Longer than any read the walk budgets let through: a three-day window over a warehouse reads for minutes.
private const val READ_MILLIS = 30 * 60_000L

private const val LEFT = "The player left before the preview could start."

private val CHAT_KINDS = ChatKind.entries.map { it.name.lowercase() }.toSet() + "death"

// Read as of now, for the next page to be read as of then.
private fun LookupQuery.pinned() = copy(asOf = asOf ?: System.currentTimeMillis())

/**
 * The words as `/pp lookup` reads them, with an absolute window in place of `time:` when one is given: what an
 * investigation is handed is a moment, not how long ago it was.
 */
internal fun queryOf(words: String, since: Long?, until: Long?, chat: Boolean = false): LookupQuery {
    val parsed = try {
        parseLookupQuery(words, chat = chat)
    } catch (bad: CommandSyntaxException) {
        refuse(bad.rawMessage.string)
    }
    if (since == null && until == null) return parsed
    if (parsed.hasFrom || parsed.hasUntil) refuse("Give either time: or since and until, not both.")
    if (since != null && until != null && since > until) refuse("since comes after until.")
    return parsed.copy(fromMillis = since, untilMillis = until)
}
