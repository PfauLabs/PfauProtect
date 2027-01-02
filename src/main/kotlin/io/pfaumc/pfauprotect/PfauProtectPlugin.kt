package io.pfaumc.pfauprotect
import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.BlockPositionResolver
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import io.pfaumc.pfauprotect.api.Api
import io.pfaumc.pfauprotect.api.PfauProtectApi
import io.pfaumc.pfauprotect.api.PfauProtectPreLogEvent
import io.pfaumc.pfauprotect.api.PluginChanges
import io.pfaumc.pfauprotect.attribution.Attributed
import io.pfaumc.pfauprotect.attribution.Attribution
import io.pfaumc.pfauprotect.attribution.Energy
import io.pfaumc.pfauprotect.attribution.EntityOriginListener
import io.pfaumc.pfauprotect.attribution.EntityOrigins
import io.pfaumc.pfauprotect.attribution.Nudges
import io.pfaumc.pfauprotect.attribution.RedstoneListener
import io.pfaumc.pfauprotect.capture.ChatCapture
import io.pfaumc.pfauprotect.capture.block.BlockCaptureListener
import io.pfaumc.pfauprotect.capture.block.BlockDestructionListener
import io.pfaumc.pfauprotect.capture.block.BlockMechanismListener
import io.pfaumc.pfauprotect.capture.block.CommandBrackets
import io.pfaumc.pfauprotect.capture.block.HandTouches
import io.pfaumc.pfauprotect.capture.block.LecternCaptureListener
import io.pfaumc.pfauprotect.capture.block.MechanismCaptureListener
import io.pfaumc.pfauprotect.capture.block.PistonCycles
import io.pfaumc.pfauprotect.capture.block.ReadBacks
import io.pfaumc.pfauprotect.capture.block.SpawnOrigins
import io.pfaumc.pfauprotect.capture.block.TickCoalescer
import io.pfaumc.pfauprotect.capture.entity.CommandEdits
import io.pfaumc.pfauprotect.capture.entity.EntityCapture
import io.pfaumc.pfauprotect.capture.item.CommandListener
import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import io.pfaumc.pfauprotect.capture.item.CopperGolemListener
import io.pfaumc.pfauprotect.capture.item.HolderListener
import io.pfaumc.pfauprotect.capture.item.ItemUseListener
import io.pfaumc.pfauprotect.capture.item.LootListener
import io.pfaumc.pfauprotect.capture.item.MobInventories
import io.pfaumc.pfauprotect.capture.item.MobItemListener
import io.pfaumc.pfauprotect.capture.item.NestedCaptureListener
import io.pfaumc.pfauprotect.capture.item.ProjectileListener
import io.pfaumc.pfauprotect.capture.item.SpillListener
import io.pfaumc.pfauprotect.capture.item.WorldItemListener
import io.pfaumc.pfauprotect.capture.item.unspentDrop
import io.pfaumc.pfauprotect.check.Mismatch
import io.pfaumc.pfauprotect.check.Passes
import io.pfaumc.pfauprotect.check.PlaneSync
import io.pfaumc.pfauprotect.check.Reconciliation
import io.pfaumc.pfauprotect.command.DIALOG_KEY
import io.pfaumc.pfauprotect.command.Inspector
import io.pfaumc.pfauprotect.command.LookupArgument
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.Lookups
import io.pfaumc.pfauprotect.command.MAX_LIMIT
import io.pfaumc.pfauprotect.command.MAX_PAGE
import io.pfaumc.pfauprotect.command.ROWS_KEY
import io.pfaumc.pfauprotect.command.askedBy
import io.pfaumc.pfauprotect.command.chatLookup
import io.pfaumc.pfauprotect.command.importRefusal
import io.pfaumc.pfauprotect.command.lookupTargetAt
import io.pfaumc.pfauprotect.command.mayTeleport
import io.pfaumc.pfauprotect.command.offThread
import io.pfaumc.pfauprotect.command.openContents
import io.pfaumc.pfauprotect.command.pageRows
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.command.purgeHistory
import io.pfaumc.pfauprotect.command.readsInDialog
import io.pfaumc.pfauprotect.command.runSelfChecks
import io.pfaumc.pfauprotect.command.showStatus
import io.pfaumc.pfauprotect.command.showXray
import io.pfaumc.pfauprotect.command.targetOr
import io.pfaumc.pfauprotect.importer.AskedImport
import io.pfaumc.pfauprotect.importer.CoreProtectImport
import io.pfaumc.pfauprotect.importer.ImportGame
import io.pfaumc.pfauprotect.importer.ImportJournals
import io.pfaumc.pfauprotect.importer.ImportPace
import io.pfaumc.pfauprotect.importer.ImportTurn
import io.pfaumc.pfauprotect.importer.coreProtectMeta
import io.pfaumc.pfauprotect.mcp.McpServer
import io.pfaumc.pfauprotect.mcp.McpTools
import io.pfaumc.pfauprotect.mcp.Tokens
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.rollback.Captures
import io.pfaumc.pfauprotect.rollback.ChunkRollback
import io.pfaumc.pfauprotect.rollback.Confiscations
import io.pfaumc.pfauprotect.rollback.EntityHold
import io.pfaumc.pfauprotect.rollback.EntityRollback
import io.pfaumc.pfauprotect.rollback.Journal
import io.pfaumc.pfauprotect.rollback.Rollbacks
import io.pfaumc.pfauprotect.rollback.Runner
import io.pfaumc.pfauprotect.rollback.nameOrId
import io.pfaumc.pfauprotect.storage.BLOCK_BACKLOG_LIMIT
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.LEDGER_BACKLOG_LIMIT
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.WorldChange
import io.pfaumc.pfauprotect.storage.fillTypeRegistries
import io.pfaumc.pfauprotect.storage.rocks.cleaningUpOnFailure
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.minecraft.SharedConstants
import net.minecraft.server.MinecraftServer
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.block.Block
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Vehicle
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.java.JavaPlugin
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder
import java.util.logging.Level
import net.minecraft.world.entity.Entity as NmsEntity

internal const val TARGET_RANGE = 6

// What `near` covers when nobody says: enough to take in the room you are standing in, and small
// enough that a busy area still answers with the change you came to look at.
private const val NEAR_RADIUS = 5
private const val SWEEP_MINUTES = 5L
private const val NOTE_MINUTES = 5L

// How long a rollback waits for the clocks to file what they held back: a tick or two, unless a region lags.
private const val HELD_WAIT_SECONDS = 2L
private const val PLANE_MINUTES = 10L
private const val RECONCILE_MINUTES = 30L

// Long enough for anything caught halfway to have settled, short enough that the player is still about.
private const val RECHECK_TICKS = 100L

internal const val LOOKUP_PERMISSION = "pfauprotect.lookup"
private const val INSPECT_PERMISSION = "pfauprotect.inspect"
private const val RECONCILE_PERMISSION = "pfauprotect.reconcile"
private const val VERIFY_PERMISSION = "pfauprotect.verify"
internal const val ROLLBACK_PERMISSION = "pfauprotect.rollback"
private const val STATUS_PERMISSION = "pfauprotect.status"
private const val PURGE_PERMISSION = "pfauprotect.purge"
private const val DEBUG_PERMISSION = "pfauprotect.debug"
internal const val TELEPORT_PERMISSION = "pfauprotect.teleport"
private const val TELEPORT_BYPASS_PERMISSION = "pfauprotect.teleport.bypass"
private const val MCP_PERMISSION = "pfauprotect.mcp"
internal const val COORDINATES_PERMISSION = "pfauprotect.coordinates"

// /pp tp works only in spectator unless the bypass node is held: on PfauMC another plugin brings a moderator
// back to where they entered spectator when they leave it, so a jump made there moves them nowhere for real.
// The node is the sender's, not the executor's.
internal fun teleportRefused(sender: CommandSender, player: Player) =
    !sender.hasPermission(TELEPORT_BYPASS_PERMISSION) && player.gameMode != GameMode.SPECTATOR

private class Help(val permission: String, val usage: String, val typed: String, val en: String, val ru: String)

private val HELP = listOf(
    Help(
        LOOKUP_PERMISSION,
        "/pp l [user: time: radius: action: …]",
        "/pp l ",
        "what happened here, or around; with user: everywhere",
        "что было здесь или вокруг; с user: – везде",
    ),
    Help(LOOKUP_PERMISSION, "/pp near [radius]", "/pp near ", "what happened around you", "что было вокруг тебя"),
    Help(
        LOOKUP_PERMISSION,
        "/pp xray [time:] [include:<ore>]",
        "/pp xray ",
        "who found an ore suspiciously often, by veins per 1000 rock",
        "кто находит руду подозрительно часто: жилы на 1000 породы",
    ),
    Help(INSPECT_PERMISSION, "/pp i", "/pp i", "inspector: click a block or an entity", "инспектор: клик по блоку или сущности"),
    Help(ROLLBACK_PERMISSION, "/pp rb time: [radius:] [user:]", "/pp rb ", "preview a rollback", "предпросмотр отката"),
    Help(ROLLBACK_PERMISSION, "/pp apply · /pp cancel", "/pp apply", "run or drop the preview", "выполнить или сбросить предпросмотр"),
    Help(
        LOOKUP_PERMISSION,
        "/pp chat [user: time: f: a:pvp|book|global|local]",
        "/pp chat ",
        "chat (global G, local L), commands, joins, quits, hits between players and books written",
        "чат (глобальный G, локальный L), команды, входы, выходы, удары между игроками и правки книг",
    ),
    Help(
        LOOKUP_PERMISSION,
        "/pp view [chat|dialog]",
        "/pp view ",
        "where the pages open: chat or a window",
        "где открываются страницы: чат или окно",
    ),
    Help(
        LOOKUP_PERMISSION,
        "/pp view rows [N]",
        "/pp view rows ",
        "lines on a page, to fit your screen",
        "строк на странице, под свой экран",
    ),
    Help(STATUS_PERMISSION, "/pp status", "/pp status", "bases, queues, what went unexplained", "базы, очереди, необъяснённое"),
    Help(VERIFY_PERMISSION, "/pp verify [recent]", "/pp verify", "run the self-checks now", "самопроверки сейчас"),
    Help(
        RECONCILE_PERMISSION,
        "/pp reconcile <player>",
        "/pp reconcile ",
        "a player's inventory against the ledger",
        "сверка инвентаря игрока с журналом",
    ),
    Help(
        PURGE_PERMISSION,
        "/pp purge <age> [confirm]",
        "/pp purge ",
        "delete history older than an age",
        "удалить историю старше возраста",
    ),
    Help(
        MCP_PERMISSION,
        "/pp mcp token · /pp mcp revoke",
        "/pp mcp token",
        "your own token for the MCP add-on, or revoke it",
        "свой токен для MCP-аддона или его отзыв",
    ),
    Help(
        DEBUG_PERMISSION,
        "/pp debug [on|off]",
        "/pp debug ",
        "write what lookups and rollbacks read into the server log",
        "писать в лог сервера, что читают lookup и откат",
    ),
)

// How long a shutdown waits for an import to put down the page it is writing.
private const val IMPORT_STOP_MILLIS = 60_000L

// A pass of each self-check is bounded so it cannot walk a years-old journal in one go, and a run
// that stops on that bound says so: a check that quietly covered a fraction of the store reads as a
// clean bill of health for the whole of it.
private const val VERIFY_ROUNDS = 50

// A row written with INFERRED is a movement nobody explained: a loss the pass found no gain for, or a
// birth no mechanism claimed. Counted by cause, that is the cheapest measure there is of how much of
// the game the capture still cannot see, and the only one that keeps working on a live server.
internal class Uncovered(private val ledger: RocksItemLog) {
    private val counts = ConcurrentHashMap<Cause, LongAdder>()

    fun submit(transfer: Transfer) = submit(listOf(transfer))

    fun submit(transaction: List<Transfer>, unbounded: Boolean = false) {
        for (transfer in transaction) tally(transfer)
        ledger.submit(transaction, unbounded)
    }

    fun peek(): String? = format(LongAdder::sum)

    /** Takes the tally rather than reading it: what has been reported once must not be reported again. */
    fun takeTally(): String? = format(LongAdder::sumThenReset)

    private fun format(read: (LongAdder) -> Long): String? = counts.entries
        .map { (cause, count) -> cause to read(count) }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }
        .joinToString(" ") { "${it.first.name.lowercase()}=${it.second}" }
        .takeIf { it.isNotEmpty() }

    private fun tally(transfer: Transfer) {
        if (transfer.confidence != Confidence.INFERRED) return
        counts.computeIfAbsent(transfer.cause) { LongAdder() }.increment()
        Metrics.inferred.labelValues(transfer.cause.name.lowercase()).inc()
    }
}

private fun signed(difference: Int) = if (difference > 0) "+$difference" else difference.toString()

// A world keeps its history in a database of its own, opened when the world loads and closed when it
// unloads. A base reached after it was closed is a freed native handle, so nothing may hold one of
// these past the unload.
private class WorldBaseListener(private val blocks: BlockLogs) : Listener {
    // Opened right here, on the global tick thread Canvas loads a world on (no region's): a base opened
    // later would leave the world's first changes nowhere to go.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onLoad(event: WorldLoadEvent) {
        if (event.world.name in Settings.disabledWorlds) return
        blocks.open(event.world.uid)
    }

    // A cancelled unload leaves the world running, and closing its base then would leave it running
    // with nowhere to write.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnload(event: WorldUnloadEvent) {
        blocks.close(event.world.uid)
    }
}

// Everything the plugin owns while it is enabled. One field rather than one per part, so there is no
// state where half of them are up: either the ledger is open and all of this stands, or none of it does.
internal class Running(
    val ledger: RocksItemLog,
    val blocks: BlockLogs,
    val uncovered: Uncovered,
    val codec: ItemFormCodec,
    val capture: ContainerCaptureListener,
    val mechanisms: TickCoalescer,
    val origins: SpawnOrigins,
    val lookups: Lookups,
    val inspector: Inspector,
    val reconciliation: Reconciliation,
    val checks: Passes,
    val rollbacks: Rollbacks,
    val chat: ChatLog,
    // Set once the rest stands, closed before the bases.
    var metrics: MetricsEndpoint? = null,
    var mcp: McpServer? = null,
    var tokens: Tokens? = null,
    var api: Api? = null,
    val imports: ImportTurn = ImportTurn(),
) {
    fun drainAll() {
        ledger.drain()
        blocks.drain()
    }
}

class PfauProtectPlugin : JavaPlugin() {
    private var running: Running? = null

    override fun onEnable() {
        Debug.sink = logger::info
        saveDefaultConfig()
        Settings.load(config, logger)
        Places.init(dataFolder.toPath(), logger)
        val ledger = RocksItemLog(dataFolder.toPath().resolve("ledger"))
        // onDisable closes what `running` holds, and until it is set that is nothing: the ledger would keep
        // its lock file and its writer, and the next enable could not open it.
        cleaningUpOnFailure({ if (running == null) ledger.close() }) { enable(ledger) }
    }

    // What an enabled plugin is made of, built in the order the parts depend on each other.
    private inner class Wiring(val ledger: RocksItemLog) {
        val plugin = this@PfauProtectPlugin
        val energy = Energy()
        val nudges = Nudges()
        val touches = HandTouches()
        val readBacks = ReadBacks()
        val pistons = PistonCycles()

        // A row that names somebody is what an observer or a comparator next to it answers to, and any
        // row at all is what a touch waiting to be read back leaves to the capture that filed it.
        val blocks = BlockLogs(dataFolder.toPath().resolve("blocks"), ledger, { world, changes ->
            touches.filed(world, changes)
            readBacks.journalled(world, changes)
            for (change in changes) {
                val actor = change.actor ?: continue
                energy.note(WorldBlock(world, change.x, change.y, change.z), Attributed(actor, change.confidence))
            }
        }) { world, change ->
            // A clock's move held back over this position goes in first, or it would be filed behind this row.
            // The moves are handed out already, so one that cannot be filed must not take this row and the
            // moves after it down with it.
            for (write in pistons.heldBefore(world, change)) {
                runCatching(write).onFailure { logger.log(Level.WARNING, "a piston move held back could not be filed", it) }
            }
            preLog(world, change)
        }
        val attribution = Attribution(ledger.registries, blocks)
        val uncovered = Uncovered(ledger)
        val codec = ItemFormCodec(ledger.registries, MinecraftServer.getServer().registryAccess())
            .also { ledger.playedOn(SharedConstants.getCurrentVersion().dataVersion().version(), it) }
        val mechanisms = TickCoalescer(uncovered::submit)
        val origins = SpawnOrigins(mechanisms)
        val capture = ContainerCaptureListener(
            plugin,
            uncovered::submit,
            codec,
            ledger.registries,
            origins,
            ledger,
            // After the writer caught up: a row handed to it before the slots were read (a stash swap of the session
            // a rejoin follows, a pass at the quit) would be missing from the balances and booked a second time.
            // A writer that does not catch up skips the reconciliation: balances without its queue would repair what the
            // queue still holds, and both would be written once it recovers. The next join or close reconciles again.
            booked = { holders, at ->
                try {
                    ledger.drain()
                    ledger.slotBalances(holders, at)
                } catch (behind: IllegalStateException) {
                    logger.log(Level.WARNING, "reconciliation skipped: the ledger writer is behind", behind)
                    null
                }
            },
            filed = ledger::everFiled,
            stashOf = { if (hasStash(it)) stashContents(it) else emptyList() },
            settle = mechanisms::flush,
            swapSink = { rows -> uncovered.submit(rows, unbounded = true) },
        ) { intent, qty ->
            unspentDrop(mechanisms, intent, qty) { server.getPlayer(it)?.gameMode == GameMode.CREATIVE }
        }
        val stash = Stash(capture, codec)
        val refusals = Refusals()
        val entities = EntityOrigins()
        val destruction = BlockDestructionListener(
            plugin, blocks, attribution, codec, origins, entities, ledger, ledger, uncovered::submit,
            energy, touches, pistons, readBacks, ::onRegion,
        )
        val lookups = Lookups(plugin, ledger, blocks, codec)
        val inspector = Inspector(lookups)
        val worldItems = WorldItemListener(codec, mechanisms, origins, capture, attribution, entities)
        val chat = ChatLog(dataFolder.toPath().resolve("chat"))
        val entityCapture = EntityCapture(
            blocks,
            origins,
            attribution,
            entities,
            later = ::onRegion,
            // A null task means the entity was gone before it could be scheduled, and neither ever runs.
            laterOn = { entity, task, retired -> entity.scheduler.run(plugin, { task() }, retired) ?: retired() },
            offThread = { task -> server.asyncScheduler.runNow(plugin) { task() } },
            hits = chat::submit,
        )
        val inventories = MobInventories(codec, mechanisms, ledger, uncovered::submit, ::onEntity)
        val journal = Journal(ledger, blocks, holdStill = { fileHeld(pistons) }, letGo = pistons::resume)
        val captures = Captures(capture, worldItems, inventories)
        val confiscations = Confiscations(plugin, journal, codec, captures, uncovered::submit)
        val chunkRollback = ChunkRollback(
            plugin,
            codec,
            blocks,
            ledger,
            uncovered::submit,
            EntityRollback(
                plugin,
                blocks,
                uncovered::submit,
                formOf = ledger::form,
                EntityHold(codec, captures, ledger::form, uncovered::submit),
                entityCapture::forget,
            ),
        )
        val rollbacks = Rollbacks(plugin, journal, lookups, Runner(plugin, ledger, chunkRollback, confiscations), codec)
        val checks = Passes(
            ledger,
            PlaneSync(ledger, blocks),
            logger,
            worldName = { server.getWorld(it)?.name ?: it.toString() },
            placeOf = { at, hide -> placeText(at.world, at.x, at.y, at.z, hide) },
        )
        val loot = LootListener(plugin, codec, uncovered::submit)
        val creativeModes = CreativeModes(plugin, stash, capture)
        val spills = SpillListener(codec, origins, loot, entityCapture::vanishing)
    }

    private fun enable(ledger: RocksItemLog) {
        val wiring = Wiring(ledger)
        val running = with(wiring) {
            Running(
                ledger, blocks, uncovered, codec, capture, mechanisms, origins,
                lookups, inspector, Reconciliation(ledger), checks, rollbacks, chat,
            )
        }
        this.running = running
        ledger.registries.batched { fillTypeRegistries(ledger.registries) }
        openWorlds(wiring.blocks)
        wiring.listenToWorld()
        wiring.listenToHandling()
        // A reload sees players no join event will come for. Through the join read all the same: a join that raced the
        // enable may still be reading the ledger.
        server.onlinePlayers.forEach { player ->
            player.scheduler.run(this, { wiring.capture.afterJoinRead(player) { wiring.creativeModes.sync(player) } }, null)
        }
        val api = wiring.offerApi(running)
        wiring.startClocks(running)
        warnAboutSilencedHoppers()
        registerCommand(wiring.commandBrackets())
        if (Settings.metricsPort > 0) {
            // A port already taken costs the scrape, not the history: everything else is up by now.
            running.metrics = runCatching { metricsEndpoint(running) }
                .onFailure {
                    logger.log(Level.SEVERE, "metrics could not listen on ${Settings.metricsAddress}:${Settings.metricsPort}", it)
                }
                .getOrNull()
        }
        if (Settings.mcpEnabled) startMcp(running, api)
        logger.info(
            "ledger open, ${running.blocks.worlds.size} world bases, registry sizes: " +
                RegistryNamespace.entries.joinToString { "${it.name.lowercase()}=${ledger.registries.size(it)}" },
        )
        for (warning in ledger.registries.fillWarnings()) logger.warning(warning)
    }

    private fun openWorlds(blocks: BlockLogs) {
        listen(WorldBaseListener(blocks))
        // Enabling after startup, every world is already loaded and none of them will ever raise the
        // load event again.
        for (world in server.worlds) if (world.name !in Settings.disabledWorlds) blocks.open(world.uid)
    }

    private fun Wiring.listenToWorld() {
        listen(
            // A change to a world with no base open is dropped rather than journalled, so this goes after
            // the load handler and after the bases opened by hand. Against the other handlers of equal
            // priority the order is free: nothing it reads is written by any of them.
            BlockCaptureListener(blocks, attribution, touches, ::onBlock, ::restricted),
            LecternCaptureListener(blocks),
            destruction,
            EntityOriginListener(attribution, entities),
            RedstoneListener(energy, blocks, entities, nudges, attribution),
            // Before the capture of entities and the spills: a cart broken unopened is read with its loot rolled.
            loot,
            // After the attribution of entities, whose notes it reads for who brought a mob in, and before the
            // item capture, which takes the marks off a dying mob's slots that its snapshot has to keep.
            entityCapture,
            capture,
            ItemUseListener(capture, codec),
            ProjectileListener(capture, codec, mechanisms, origins),
        )
    }

    private fun Wiring.listenToHandling() {
        val warnUnknownCreative = { entry: String ->
            logger.warning("config.yml: creative: '$entry' names no block, block tag or glob match; ignored")
        }
        listen(
            inventories,
            CopperGolemListener(codec, uncovered::submit) { golem, look ->
                golem.scheduler.runAtFixedRate(plugin, { task -> if (!look()) task.cancel() }, null, 1, 1)
            },
            MobItemListener(codec, mechanisms, origins, inventories, ::onRegion),
            CommandListener(capture, codec, origins, ::onEntity),
            HolderListener(capture, codec, origins, ::onBlock),
            spills,
            MechanismCaptureListener(codec, mechanisms),
            // Breaking a shulker box, the nested capture writes the owner mark onto the stack that was
            // just dropped and the block capture then reads the form of that same stack. Handlers of equal
            // priority run in the order they were registered, so turning these two around would file the
            // drop under a form that has no owner on it and the chain of custody would end at the break.
            NestedCaptureListener(ledger, codec, mechanisms),
            BlockMechanismListener(
                codec, mechanisms, origins, ledger, uncovered::submit, energy, entities, ledger, capture::intend,
                ::onBlock, entityCapture::putDown,
            ),
            worldItems,
            // After the capture's own join handler, whose starting point for the player's first pass the
            // items taken back on the join have to come after.
            confiscations,
            inspector,
            rollbacks.ghosts,
            ChatCapture(chat),
            // After the capture's own join handler: the stash is swapped against the baseline it takes there.
            creativeModes,
            CreativeItems(allowedMaterials(Settings.creativeBlocks, warnUnknownCreative), refusals),
            CreativeWorld(resolveMaterials(Settings.creativeUsable, warnUnknownCreative)),
            CreativeEntities(),
            CreativeMarking(refusals),
            // After the destruction capture: it has read the states of a blast by the time this empties them.
            CreativeBlast(),
            CreativeMechanisms(),
        )
    }

    private fun Wiring.offerApi(running: Running): Api {
        val api = Api(plugin, lookups, chat, PluginChanges(blocks, ledger), rollbacks::preview, rollbacks::pendingSince)
        running.api = api
        server.servicesManager.register(PfauProtectApi::class.java, api, plugin, ServicePriority.Normal)
        return api
    }

    private fun Wiring.startClocks(running: Running) {
        server.globalRegionScheduler.runAtFixedRate(plugin, {
            origins.sweep()
            attribution.sweepRemovals()
            mechanisms.flush()
            destruction.settle()
        }, 1, 1)
        fun every(period: Long, unit: TimeUnit = TimeUnit.MINUTES, task: () -> Unit) =
            server.asyncScheduler.runAtFixedRate(plugin, { task() }, period, period, unit)
        every(NOTE_MINUTES) {
            attribution.sweep()
            entities.sweep()
            energy.sweep()
            nudges.sweep()
        }
        every(SWEEP_MINUTES) { Metrics.checks.labelValues("sweep").startTimer().use { checks.logLedgerPass() } }
        every(PLANE_MINUTES) {
            if (isEnabled) Metrics.checks.labelValues("planes").startTimer().use { running.checks.logPlanePass() }
        }
        every(RECONCILE_MINUTES) { reconcileEveryone() }
        every(1, TimeUnit.DAYS) { reportUncovered(uncovered) }
        // A minute in rather than a day, so a server restarted daily still forgets what it was told to.
        server.asyncScheduler.runAtFixedRate(plugin, { forgetChat(chat) }, 1, 24 * 60, TimeUnit.MINUTES)
    }

    private fun Wiring.commandBrackets(): CommandBrackets {
        val edits = CommandEdits(blocks, codec, inventories, uncovered::submit, touch = entityCapture::touch)
        val filed = { world: UUID, rows: List<BlockChange> ->
            blocks.get(world)?.submit(rows)
            attribution.commanded(world, rows)
        }

        // `/kill` breaks a cart with no event: its loot, its end and what spills are written ahead, in the order a blow's are.
        fun taken(entity: Entity, actor: UUID?): () -> Unit {
            val spilling = entity is Vehicle && entity !is LivingEntity
            if (spilling) loot.rolls(entity, actor)
            entityCapture.ending(entity, actor)
            if (spilling) spills.spills(entity, actor)
            return {}
        }

        val read = { entity: NmsEntity, cause: Cause, actor: UUID? ->
            if (cause == Cause.ENTITY_BROKEN) taken(entity.bukkitEntity, actor) else edits.reading(entity, cause, actor)
        }
        return CommandBrackets(filed, codec, ledger, read, sink = uncovered::submit)
    }

    // Players are still online here and their pending region tasks are already cancelled, so the last
    // interaction of every open view is diffed before the queue is drained.
    override fun onDisable() {
        val running = this.running ?: return
        try {
            running.capture.recomputeAll()
            running.origins.sweep()
            running.mechanisms.flush()
            running.ledger.drain()
            reportUncovered(running.uncovered)
            // Throwable and not Exception: a jar swapped under a running server turns an unloaded
            // class into a NoClassDefFoundError here, and the diagnostic is worth more on exactly the
            // shutdowns that go wrong.
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, "the ledger lost entries while shutting down", failure)
        } finally {
            // The bases go first: their writers intern state numbers and payloads through the ledger. A
            // base that fails to close must not take the ledger down with it, or a held lock file keeps
            // the plugin from being enabled again without a server restart.
            closeReporting("the metrics endpoint") { running.metrics?.close() }
            closeReporting("the MCP add-on") { running.mcp?.close() }
            closeReporting("the API's threads") { running.api?.close() }
            // It writes into the bases straight, so it has to be off them before they close; its marks let it go on later.
            closeReporting("the CoreProtect import") {
                // One about to start is stopped as well; one that comes later finds the plugin off.
                synchronized(running) { running.imports.stop() }
                running.imports.last?.second?.join(IMPORT_STOP_MILLIS)
            }
            closeReporting("what rollbacks settled") { running.rollbacks.close() }
            closeReporting("the world block bases") { running.blocks.close() }
            closeReporting("the ledger") { running.ledger.close() }
            closeReporting("the chat log") { running.chat.close() }
            this.running = null
        }
    }

    // Off unless config.yml turns it on; a port already taken costs the add-on, not the history.
    private fun startMcp(running: Running, api: Api) {
        val tokens = Tokens(dataFolder.toPath().resolve("mcp-tokens.yml"))
        running.tokens = tokens
        if (Settings.mcpGatewaySecret.isEmpty()) logger.info("MCP gateway mode is off: no PFAUPROTECT_MCP_SECRET or mcp.gateway-secret")
        val version = pluginMeta.version
        running.mcp = runCatching {
            McpServer(
                Settings.mcpAddress, Settings.mcpPort, McpTools(api, version), tokens, Settings.mcpGatewaySecret, version,
                dataFolder.toPath().resolve("mcp-audit.log"), logger, ::nameOrId,
            )
        }.onSuccess { logger.info("MCP add-on listening on ${Settings.mcpAddress}:${it.port}/mcp") }
            .onFailure { logger.log(Level.SEVERE, "the MCP add-on could not listen on ${Settings.mcpAddress}:${Settings.mcpPort}", it) }
            .getOrNull()
    }

    // A player's own token, shown once with a click that copies it; making one revokes the one before.
    private fun mcpToken(source: CommandSourceStack, revoke: Boolean): Int = withRunning(source) { running, sender ->
        // The sender's own: `execute as` another player must not hand out a token that acts for them.
        val player = sender as? Player ?: return@withRunning sender.say(
            tr("Only a player can have an MCP token.", "MCP-токен может быть только у игрока."),
        )
        val tokens = running.tokens ?: return@withRunning sender.say(
            tr("The MCP add-on is off; config.yml turns it on.", "MCP-аддон выключен; его включают в config.yml."),
        )
        if (revoke) {
            sender.say(
                if (tokens.revoke(player.uniqueId)) {
                    tr("Your MCP token is revoked.", "Твой MCP-токен отозван.")
                } else {
                    tr("You have no MCP token to revoke.", "У тебя нет MCP-токена для отзыва.")
                },
            )
            return@withRunning
        }
        val token = tokens.create(player.uniqueId)
        sender.sendMessage(
            Component.text().append(
                Ui.text(
                    tr("Your MCP token, shown once; any older one is revoked: ", "Твой MCP-токен, показывается один раз; старый отозван: "),
                    Ui.MUTED,
                ),
            )
                .append(
                    Ui.hover(
                        Ui.text(tr("[copy]", "[копировать]"), Ui.GAINED),
                        tr("Copy it to the clipboard", "Скопировать в буфер обмена"),
                    ).clickEvent(ClickEvent.copyToClipboard(token)),
                )
                .build(),
        )
    }

    // Each base by name: the ledger, the chat log and every world whose history is open.
    private fun metricsEndpoint(running: Running): MetricsEndpoint {
        val folder = dataFolder.toPath()
        return MetricsEndpoint(Settings.metricsAddress, Settings.metricsPort, {
            val worlds = running.blocks.worlds.mapNotNull { uid ->
                val log = running.blocks.get(uid) ?: return@mapNotNull null
                "world:${server.getWorld(uid)?.name ?: uid}" to
                    MetricsEndpoint.Base(
                        folder.resolve("blocks").resolve(uid.toString()),
                        log.backlog,
                        log.estimatedRows(),
                        log.compactionDebt(),
                        log.failing,
                    )
            }
            mapOf(
                "ledger" to MetricsEndpoint.Base(
                    folder.resolve("ledger"),
                    running.ledger.backlog,
                    running.ledger.estimatedRows(),
                    running.ledger.compactionDebt(),
                    running.ledger.failing,
                ),
                "chat" to MetricsEndpoint.Base(folder.resolve("chat"), 0, emptyMap()),
            ) + worlds
        }) { running.rollbacks.runningSince() != null }
    }

    private fun closeReporting(what: String, close: () -> Unit) {
        try {
            close()
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, "$what could not be closed", failure)
        }
    }

    private fun reportUncovered(uncovered: Uncovered) {
        val tally = uncovered.takeTally() ?: return
        logger.info("movements the capture could not explain: $tally")
    }

    // With the move event switched off the server stops telling anyone that a hopper moved anything,
    // and the ledger goes quiet about automated transfers without a single error to show for it.
    private fun warnAboutSilencedHoppers() {
        val silenced = server.worlds.filter { (it as CraftWorld).handle.paperConfig().hopper.disableMoveEvent }
        if (silenced.isEmpty()) return
        logger.warning(
            "hopper transfers are not logged in ${silenced.joinToString { it.name }}: " +
                "hopper.disable-move-event is on in the paper world config",
        )
    }

    private fun registerCommand(brackets: CommandBrackets) {
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            val root = Commands.literal("pfauprotect").executes { help(it.source) }
            root.then(Commands.literal("help").executes { help(it.source) })
            val aliased = listOf(
                listOf("lookup", "l") to ::lookupNode,
                listOf("near", "n") to ::nearNode,
                listOf("inspect", "i") to ::inspectNode,
                listOf("reconcile", "r") to ::reconcileNode,
                listOf("verify", "v") to ::verifyNode,
                listOf("rollback", "rb") to ::rollbackNode,
            )
            for ((names, node) in aliased) for (name in names) root.then(node(name))
            root.then(purgeNode())
            root.then(queryNode("chat", LOOKUP_PERMISSION, LookupArgument(chat = true), ::chat))
            root.then(queryNode("xray", LOOKUP_PERMISSION, LookupArgument(), ::xray))
            root.then(gated("status", STATUS_PERMISSION).executes { status(it.source) })
            root.then(importNode())
            root.then(mcpNode())
            root.then(debugNode())
            root.then(viewNode())
            root.then(teleportNode())
            root.then(contentsNode())
            root.then(entityNode())
            root.then(
                gated("apply", ROLLBACK_PERMISSION)
                    .executes { withRunning(it.source) { running, sender -> running.rollbacks.applyPreview(sender) } },
            )
            root.then(
                gated("cancel", ROLLBACK_PERMISSION)
                    .executes { withRunning(it.source) { running, sender -> running.rollbacks.cancelPreview(sender) } },
            )
            event.registrar().register(root.build(), "Item ledger lookup and inspector", listOf("pp"))
            val unwatched = brackets.wrap(MinecraftServer.getServer().commands)
            if (unwatched.isNotEmpty()) {
                val names = unwatched.joinToString { "/$it" }
                logger.warning("blocks changed by $names are not logged: the server runs them past the plugin")
            }
        }
    }

    private fun purgeNode() = gated("purge", PURGE_PERMISSION)
        .then(
            Commands.argument("age", StringArgumentType.word())
                .executes { purge(it.source, StringArgumentType.getString(it, "age"), confirm = false) }
                .then(
                    Commands.literal("confirm")
                        .executes { purge(it.source, StringArgumentType.getString(it, "age"), confirm = true) },
                ),
        )

    // The console's alone: it names a file on the server's disk and runs for hours.
    private fun importNode() = Commands.literal("import").requires { it.sender is ConsoleCommandSender }
        .then(Commands.literal("status").executes { importStatus(it.source) })
        .then(Commands.literal("stop").executes { importStop(it.source) })
        .then(
            Commands.literal("coreprotect").then(
                Commands.argument("until", StringArgumentType.string()).then(
                    Commands.argument("source", StringArgumentType.word()).then(
                        Commands.argument("file", StringArgumentType.greedyString()).executes {
                            importStart(
                                it.source,
                                StringArgumentType.getString(it, "until"),
                                StringArgumentType.getString(it, "source"),
                                StringArgumentType.getString(it, "file"),
                            )
                        },
                    ),
                ),
            ),
        )

    private fun mcpNode() = gated("mcp", MCP_PERMISSION)
        .then(Commands.literal("token").executes { mcpToken(it.source, revoke = false) })
        .then(Commands.literal("revoke").executes { mcpToken(it.source, revoke = true) })

    private fun debugNode() = gated("debug", DEBUG_PERMISSION)
        .executes { debug(it.source, null) }
        .then(Commands.literal("on").executes { debug(it.source, true) })
        .then(Commands.literal("off").executes { debug(it.source, false) })

    private fun viewNode() = Commands.literal("view")
        .requires { it.sender.hasPermission(LOOKUP_PERMISSION) && it.executor is Player }
        .executes { view(it.source, null) }
        .then(Commands.literal("chat").executes { view(it.source, false) })
        .then(Commands.literal("dialog").executes { view(it.source, true) })
        .then(
            Commands.literal("rows").executes { rows(it.source, null) }
                .then(
                    Commands.argument("rows", IntegerArgumentType.integer(1, MAX_LIMIT)).executes {
                        rows(it.source, IntegerArgumentType.getInteger(it, "rows"))
                    },
                ),
        )

    // The inspector shows the same lines as a lookup, so its readers may follow what is linked there too.
    private fun readsLines(sender: CommandSender) = sender !is ConsoleCommandSender &&
        (sender.hasPermission(LOOKUP_PERMISSION) || sender.hasPermission(INSPECT_PERMISSION))

    // What a click on a container in a lookup line runs; a link's target, so it is not in help. The player
    // is checked in the executor, as for `tp`: a node a probe without an executor fails is asked about on
    // every click.
    private fun contentsNode() = Commands.literal("contents")
        .requires { readsLines(it.sender) }
        .then(
            Commands.argument("payload", StringArgumentType.word())
                .executes { contents(it.source, StringArgumentType.getString(it, "payload"), null) }
                .then(
                    Commands.argument("slot", IntegerArgumentType.integer(0))
                        .executes {
                            contents(it.source, StringArgumentType.getString(it, "payload"), IntegerArgumentType.getInteger(it, "slot"))
                        },
                ),
        )

    // What the history button of an entity's line runs: its rows around the place of that line, which for a
    // mob killed or rolled back is where its story was told. A link's target, like `contents`. The inspector
    // shows the same lines, and the same story of a live entity on a click, so its readers may follow it too.
    private fun entityNode() = Commands.literal("entity")
        .requires { readsLines(it.sender) }
        .then(
            Commands.argument("uuid", StringArgumentType.word()).then(
                Commands.argument("place", StringArgumentType.word()).then(
                    Commands.argument("type", StringArgumentType.greedyString()).executes(::entityStory),
                ),
            ),
        )

    /** What each subcommand is for, only the ones the sender may run; a click types the command in. */
    private fun help(source: CommandSourceStack): Int {
        val sender = source.sender
        sender.sendMessage(Ui.text("PfauProtect", Ui.WHO))
        for (entry in HELP) {
            if (!sender.hasPermission(entry.permission)) continue
            val line = Component.text().append(Ui.text("  "))
                .append(
                    Ui.hover(
                        Ui.text(entry.usage),
                        tr("Click to type it", "Клик – подставить"),
                    ).clickEvent(ClickEvent.suggestCommand(entry.typed)),
                )
                .append(Ui.text("  " + tr(entry.en, entry.ru), Ui.MUTED))
            sender.sendMessage(line.build())
        }
        return Command.SINGLE_SUCCESS
    }

    private fun gated(literal: String, permission: String) = Commands.literal(literal).requires { it.sender.hasPermission(permission) }

    /** `literal` alone runs [run] with an empty query; `literal <query>` runs it with the parsed one. */
    private fun queryNode(literal: String, permission: String, argument: LookupArgument, run: (CommandSourceStack, LookupQuery) -> Int) =
        gated(literal, permission)
            .executes { run(it.source, LookupQuery()) }
            .then(
                Commands.argument("query", argument)
                    .executes { run(it.source, it.getArgument("query", LookupQuery::class.java)) },
            )

    private fun lookupNode(literal: String) = queryNode(literal, LOOKUP_PERMISSION, LookupArgument(), ::lookup)

    // Centred on the player rather than on the block they are looking at, which is what makes it the
    // command to reach for when something has just happened around you and there is nothing left
    // standing to point at.
    private fun nearNode(literal: String) = gated(literal, LOOKUP_PERMISSION)
        .executes { near(it.source, NEAR_RADIUS) }
        .then(
            Commands.argument("radius", IntegerArgumentType.integer(0, Settings.maxRadius))
                .executes { near(it.source, it.getArgument("radius", Integer::class.java).toInt()) },
        )

    private fun inspectNode(literal: String) = gated(literal, INSPECT_PERMISSION)
        .executes { inspect(it.source, null) }
        .then(Commands.literal("on").executes { inspect(it.source, true) })
        .then(Commands.literal("off").executes { inspect(it.source, false) })
        // What the inspector's page arrows run; a link's target, so it is not in help.
        .then(
            Commands.literal("page").then(
                Commands.argument("page", IntegerArgumentType.integer(1, MAX_PAGE)).then(
                    Commands.argument("click", LongArgumentType.longArg(0))
                        .executes {
                            inspectPage(
                                it.source,
                                IntegerArgumentType.getInteger(it, "page"),
                                LongArgumentType.getLong(it, "click"),
                            )
                        },
                ),
            ),
        )

    // The scheduled passes run minutes apart, too slow to wait on by hand; this runs them now, to the end.
    private fun verifyNode(literal: String) = gated(literal, VERIFY_PERMISSION)
        .executes { verify(it.source, judgeRecent = false) }
        .then(Commands.literal("recent").executes { verify(it.source, judgeRecent = true) })

    // Centred like `near`.
    private fun rollbackNode(literal: String) = queryNode(literal, ROLLBACK_PERMISSION, LookupArgument(rollback = true)) { source, query ->
        withRunning(source) { running, sender ->
            // Rollbacks.preview decides what the sender may read, and labels the target for it.
            running.rollbacks.preview(sender, query.targetOr(lookupTargetAt(source.location)), query)
        }
    }

    // What the mark on a lookup line runs: to where the row happened, in the world it happened in. Who is to be taken
    // is checked in the executor, not here: the server marks a node restricted when a probe with every permission but
    // no executor fails its check, and the client then asks to confirm each click on ⌖ as a command for operators.
    // The console, which has nobody to take, is still kept out; the probe is not the console.
    private fun teleportNode() = Commands.literal("tp")
        .requires { mayTeleport(it.sender) && it.sender !is ConsoleCommandSender }
        .then(
            Commands.argument("position", ArgumentTypes.blockPosition())
                .executes { teleport(it, null) }
                .then(
                    Commands.argument("world", StringArgumentType.word())
                        .suggests { _, builder ->
                            server.worlds.forEach { builder.suggest(it.name) }
                            builder.buildFuture()
                        }
                        .executes { teleport(it, StringArgumentType.getString(it, "world")) },
                ),
        )
        // A plain word, not ArgumentTypes.player(): that one rejects the 19-char dashed token before we run.
        // A name is no position, so the two never compete for one word.
        .then(
            Commands.argument("player", StringArgumentType.word())
                .suggests { context, builder ->
                    val viewer = context.source.sender as? Player
                    server.onlinePlayers.filter { viewer?.canSee(it) ?: true }.forEach { builder.suggest(it.name) }
                    builder.buildFuture()
                }
                .executes(::teleportToPlayer),
        )

    // The mode is checked here, not in `requires`: the client keeps the command tree across a game mode
    // change, and the refusal deserves its own words rather than "unknown command".
    private fun teleporting(context: CommandContext<CommandSourceStack>): Player? {
        val player = context.source.executor as? Player ?: return null
        val sender = context.source.sender
        if (teleportRefused(sender, player)) {
            sender.say(Texts.teleportSpectatorOnly)
            return null
        }
        return player
    }

    private fun teleportToPlayer(context: CommandContext<CommandSourceStack>): Int {
        // A place token is one word like a player name: an online player wins, then a token, else the name is reported.
        val word = StringArgumentType.getString(context, "player")
        val sender = context.source.sender
        val viewer = sender as? Player
        val target = server.getPlayerExact(word)?.takeIf { viewer?.canSee(it) ?: true }
        if (target == null) {
            if (Places.looksLikeToken(word)) return teleportToPlace(context, word)
            sender.say(tr("$word is not online.", "$word не в сети."))
            return 0
        }
        val player = teleporting(context) ?: return 0
        // Folia: the target's place is read on its own region's thread, and the teleport starts on the
        // teleported player's, as the coordinate teleport does from the command. The mode is asked again
        // there: two hops later the player may have left spectator.
        val scheduled = target.scheduler.run(this, {
            val at = target.location
            player.scheduler.run(this, {
                if (teleportRefused(sender, player)) sender.say(Texts.teleportSpectatorOnly) else player.teleportAsync(at)
            }, null)
        }, null)
        if (scheduled == null) {
            sender.say(tr("${target.name} is not online.", "${target.name} не в сети."))
            return 0
        }
        return Command.SINGLE_SUCCESS
    }

    private fun teleportToPlace(context: CommandContext<CommandSourceStack>, token: String): Int {
        val player = teleporting(context) ?: return 0
        val place = Places.decode(token)
        val world = place?.let { server.getWorld(it.world) }
        if (place == null || world == null) {
            context.source.sender.say(tr("Unknown place.", "Неизвестное место."))
            return 0
        }
        player.teleportAsync(Location(world, place.x + 0.5, place.y.toDouble(), place.z + 0.5, player.location.yaw, player.location.pitch))
        return Command.SINGLE_SUCCESS
    }

    private fun teleport(context: CommandContext<CommandSourceStack>, worldName: String?): Int {
        val player = teleporting(context) ?: return 0
        val world = if (worldName == null) player.world else server.getWorld(worldName)
        if (world == null) {
            context.source.sender.say(tr("Unknown world: $worldName", "Неизвестный мир: $worldName"))
            return 0
        }
        val at = context.getArgument("position", BlockPositionResolver::class.java).resolve(context.source)
        player.teleportAsync(
            Location(world, at.blockX() + 0.5, at.blockY().toDouble(), at.blockZ() + 0.5, player.location.yaw, player.location.pitch),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun contents(source: CommandSourceStack, link: String, slot: Int?): Int {
        val player = source.executor as? Player ?: return 0
        val payload = linkedPayload(link, mayRead = source.sender.hasPermission(LOOKUP_PERMISSION))
        if (payload == null) {
            source.sender.say(tr("Open contents by a click on a line.", "Содержимое открывается кликом по строке."))
            return 0
        }
        return withRunning(source) { running, _ -> openContents(player, running.ledger, payload, slot) }
    }

    private fun entityStory(context: CommandContext<CommandSourceStack>): Int {
        val entity = runCatching { UUID.fromString(StringArgumentType.getString(context, "uuid")) }.getOrNull()
        val place = Places.decode(StringArgumentType.getString(context, "place"))
        if (entity == null || place == null) {
            context.source.sender.say(tr("That entity or place cannot be read.", "Не удалось прочитать сущность или место."))
            return 0
        }
        val at = LookupTarget(place.world, place.x, place.y, place.z, Places.text(place.world, place.x, place.y, place.z))
        return withRunning(context.source) { running, sender ->
            running.lookups.entity(sender, entity, StringArgumentType.getString(context, "type"), at)
        }
    }

    // Inline so that a refusal inside `action` can return its own 0 from the handler.
    private inline fun withRunning(source: CommandSourceStack, action: (Running, CommandSender) -> Unit): Int =
        answering(source) { running, sender ->
            action(running, sender)
            Command.SINGLE_SUCCESS
        }

    // For an action that tells its own result: the executor's return value.
    private inline fun answering(source: CommandSourceStack, action: (Running, CommandSender) -> Int): Int {
        val running = this.running ?: run {
            source.sender.say(tr("The ledger is not open.", "Журнал не открыт."))
            return 0
        }
        return action(running, source.sender)
    }

    private fun purge(source: CommandSourceStack, age: String, confirm: Boolean): Int =
        answering(source) { running, sender -> purgeHistory(running, sender, age, confirm) }

    private fun status(source: CommandSourceStack): Int = withRunning(source) { running, sender -> showStatus(running, sender) }

    private fun chat(source: CommandSourceStack, query: LookupQuery): Int =
        withRunning(source) { running, sender -> chatLookup(running.lookups, running.chat, sender, query) }

    private fun verify(source: CommandSourceStack, judgeRecent: Boolean): Int = withRunning(source) { running, sender ->
        runSelfChecks(running, sender) { report, hide ->
            running.checks.checkLedger(VERIFY_ROUNDS, report, hide)
            running.checks.checkPlanes(VERIFY_ROUNDS, judgeRecent, report, hide)
        }
    }

    private fun reconcileNode(literal: String) = gated(literal, RECONCILE_PERMISSION)
        .executes { reconcile(it.source, it.source.executor as? Player) }
        .then(
            Commands.argument("player", ArgumentTypes.player())
                .executes { context ->
                    val resolver = context.getArgument("player", PlayerSelectorArgumentResolver::class.java)
                    reconcile(context.source, resolver.resolve(context.source).first())
                },
        )

    private fun lookup(source: CommandSourceStack, query: LookupQuery): Int = withRunning(source) { running, sender ->
        // The aimed-at block wins only when run from the player's own position: `/execute positioned` and the
        // console name a place of their own, and looking past the last block falls back to where one stands.
        val player = (source.executor as? Player)?.takeIf {
            it.world == source.location.world && it.location.distanceSquared(source.location) < 1e-6
        }
        val aimed = player?.getTargetBlockExact(TARGET_RANGE)
        val asked = query.copy(hide = Places.hidden(sender))
        running.lookups.run(sender, asked.targetOr(aimed?.let(::lookupTargetAt) ?: lookupTargetAt(source.location)), asked)
    }

    private fun near(source: CommandSourceStack, radius: Int): Int = withRunning(source) { running, sender ->
        running.lookups.run(sender, lookupTargetAt(source.location), LookupQuery(radius = radius, words = "r:$radius"))
    }

    private fun inspect(source: CommandSourceStack, desired: Boolean?): Int = withRunning(source) { running, sender ->
        val player = source.executor as? Player
        if (player == null) {
            sender.say(Texts.onlyPlayerInspects)
            return 0
        }
        val now = running.inspector.toggle(player, desired)
        // Above the hotbar rather than in chat: it is a state, not a message, and chat is where the answers go.
        player.sendActionBar(
            if (now) {
                Ui.text(
                    tr(
                        // One line of the action bar; README tells the rest (a spectator's right click takes both).
                        "Inspector on: left – the block, right – contents, a clickable block or the place in front",
                        "Инспектор включён: ЛКМ – блок, ПКМ – содержимое, блок с действием или место перед гранью",
                    ),
                    Ui.GAINED,
                )
            } else {
                Ui.text(tr("Inspector off", "Инспектор выключен"), Ui.MUTED)
            },
        )
    }

    private fun inspectPage(source: CommandSourceStack, page: Int, click: Long): Int = withRunning(source) { running, sender ->
        val player = source.executor as? Player
        if (player == null) {
            sender.say(Texts.onlyPlayerInspects)
            return 0
        }
        if (!running.inspector.page(player, page, click)) {
            sender.say(
                tr(
                    "That answer is not your last inspection: click the block again.",
                    "Это не последний ответ инспектора: кликни по блоку ещё раз.",
                ),
            )
        }
    }

    private fun importStart(source: CommandSourceStack, until: String, from: String, path: String): Int = withRunning(
        source,
    ) { running, sender ->
        val asked = AskedImport(until, from, path).also(running.imports::ask)
        // Where the journal begins is read from the base.
        offThread(
            sender,
            "the import did not start",
            tr("The import did not start; the server log has the details.", "Импорт не начался; подробности в логе сервера."),
        ) {
            try {
                synchronized(running) { if (isEnabled) startImport(running, sender, asked) }
            } finally {
                running.imports.forget(asked)
            }
        }
    }

    private fun startImport(running: Running, sender: CommandSender, asked: AskedImport) {
        if (running.imports.alive) {
            sender.say(
                tr(
                    "An import is already running; /pp import status tells how far it got.",
                    "Импорт уже идёт; '/pp import status' покажет, докуда он дошёл.",
                ),
            )
            return
        }
        val moment = runCatching { Instant.parse(asked.until).toEpochMilli() }.getOrNull()
        if (moment == null) {
            sender.say(
                tr(
                    "Import refused: until is a moment such as 2026-10-14T06:00:00Z.",
                    "Импорт отклонён: 'until' – это момент, например 2026-10-14T06:00:00Z.",
                ),
            )
            return
        }
        val file = Path.of(asked.path)
        val refusal = importRefusal(moment, running.ledger.journalStart(), asked.from, asked.path)
        if (refusal != null) {
            sender.say(refusal)
            return
        }
        val job = CoreProtectImport(
            file,
            copy = asked.from == "copy",
            until = moment,
            journals = ImportJournals(
                ledger = running.ledger,
                chat = running.chat,
                worldOf = { name -> server.getWorld(name)?.uid },
                logOf = { running.blocks.get(it) },
            ),
            game = ImportGame(MinecraftServer.getServer().registryAccess(), running.codec, ::coreProtectMeta),
            pace = ImportPace(
                // A tenth of what the writers may hold before they drop: the live journal comes first, without stalling
                // the import on every moment a writer has a batch in hand.
                busy = {
                    running.ledger.backlog > LEDGER_BACKLOG_LIMIT / 10 ||
                        running.blocks.worlds.any { (running.blocks.get(it)?.backlog ?: 0) > BLOCK_BACKLOG_LIMIT / 10 }
                },
                freeBytes = { Files.getFileStore(dataFolder.toPath()).usableSpace },
            ),
        )
        val said = if (running.imports.begin(asked, job)) {
            tr(
                "Importing CoreProtect history older than ${asked.until} from $file; /pp import status tells how far it got.",
                "Импортирую историю CoreProtect старше ${asked.until} из $file; '/pp import status' покажет, докуда дошло.",
            )
        } else {
            tr("The import was stopped before it began.", "Импорт остановлен до начала.")
        }
        sender.say(said)
    }

    private fun importStatus(source: CommandSourceStack): Int = withRunning(source) { running, sender ->
        val (job, thread) = running.imports.last ?: run {
            sender.say(tr("No import was started since the server started.", "С запуска сервера импорт не начинался."))
            return 0
        }
        val state = when (val outcome = job.outcome) {
            null -> if (thread.isAlive) Phrase("running", "идёт") else Phrase("ended", "прерван")
            "done" -> Phrase(outcome, "завершён")
            "stopped" -> Phrase(outcome, "остановлен")
            else -> Phrase(outcome, "не удался ($outcome), подробности в логе сервера")
        }
        sender.say(
            tr(
                "Import $state, table ${job.table} at row ${job.at}.",
                "Импорт: ${state.ru}, таблица ${job.table}, строка ${job.at}.",
            ),
        )
        sender.say(tr("Import counts: ${job.counts}", "Счётчики импорта: ${job.counts}"))
    }

    private fun importStop(source: CommandSourceStack): Int = withRunning(source) { running, sender ->
        if (!running.imports.stop()) {
            sender.say(tr("No import is running.", "Импорт не идёт."))
            return 0
        }
        sender.say(
            tr(
                "The import stops after the page it is on; running it again goes on from there.",
                "Импорт остановится после текущей страницы; повторный запуск продолжит с этого места.",
            ),
        )
    }

    private fun forgetChat(chat: ChatLog) {
        val days = Settings.chatKeepDays.takeIf { it > 0 } ?: return
        val lines = chat.purgeBefore(System.currentTimeMillis() - days * 86_400_000L, dryRun = false)
        if (lines > 0) logger.info("the chat log forgot $lines lines older than $days days")
    }

    // A clock's moves held back are filed on the region that owns the piston, and a reader waits for them a
    // moment: a chunk unloaded meanwhile never runs its task, and its piston's journal stays a move behind.
    // False when some did not come in time.
    private fun fileHeld(pistons: PistonCycles): Boolean {
        val bases = pistons.pause()
        val done = CountDownLatch(bases.size)
        for (base in bases) {
            val world = server.getWorld(base.world)
            if (world == null) {
                done.countDown()
                continue
            }
            server.regionScheduler.execute(this, world, base.x shr 4, base.z shr 4) {
                try {
                    for (write in pistons.takeHeld(base)) write()
                } finally {
                    done.countDown()
                }
            }
        }
        if (done.await(HELD_WAIT_SECONDS, TimeUnit.SECONDS)) return true
        logger.warning("${done.count} of ${bases.size} pistons did not file the moves they held back in time")
        return false
    }

    // Another plugin may veto a row before it is written; nobody listening, nothing is asked.
    private fun preLog(world: UUID, change: WorldChange): Boolean {
        if (PfauProtectPreLogEvent.getHandlerList().registeredListeners.isEmpty()) return true
        val event = PfauProtectPreLogEvent(world, change.x, change.y, change.z, change.cause.name, change.actor, !server.isPrimaryThread)
        server.pluginManager.callEvent(event)
        return !event.isCancelled
    }

    // Of the world the command runs in, as `r:global` is: diamonds and ancient debris are dug through other rock.
    private fun xray(source: CommandSourceStack, query: LookupQuery): Int = withRunning(source) { running, sender ->
        val asked = query.askedBy(sender)
        // A token in at: (the page buttons carry one) names the world.
        val target = asked.targetOr(lookupTargetAt(source.location))
        offThread(sender, "the xray summary failed", Texts.lookupFailed) {
            val log = running.blocks.get(target.world) ?: return@offThread sender.say(Texts.blockLogClosed)
            val users = running.lookups.resolveAll(sender, asked.users) ?: return@offThread
            showXray(sender, log, target, asked, users)
        }
    }

    // How many lines this player's pages hold when no limit: is said, kept with them; bare, the config's again.
    private fun rows(source: CommandSourceStack, rows: Int?): Int {
        val player = source.executor as? Player ?: return 0
        if (rows == null) {
            player.persistentDataContainer.remove(
                ROWS_KEY,
            )
        } else {
            player.persistentDataContainer.set(ROWS_KEY, PersistentDataType.INTEGER, rows)
        }
        val now = pageRows(player)
        player.sendActionBar(Ui.text(tr("Lines on a page: $now", "Строк на странице: $now"), Ui.MUTED))
        return Command.SINGLE_SUCCESS
    }

    // Where this player's pages open, kept with them across restarts; bare, it switches to the other.
    private fun view(source: CommandSourceStack, dialog: Boolean?): Int {
        val player = source.executor as? Player ?: return 0
        val now = dialog ?: !readsInDialog(player)
        player.persistentDataContainer.set(DIALOG_KEY, PersistentDataType.BOOLEAN, now)
        // Above the hotbar like the inspector's: a state, not an answer.
        player.sendActionBar(
            Ui.text(
                if (now) tr("Pages open in a window", "Страницы открываются в окне") else tr("Pages go to chat", "Страницы идут в чат"),
                Ui.MUTED,
            ),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun debug(source: CommandSourceStack, on: Boolean?): Int {
        on?.let { Debug.on = it }
        source.sender.say(
            if (Debug.on) {
                tr(
                    "Debug is on: lookups and rollbacks write what they read into the server log, under [debug], " +
                        "until /pp debug off or a restart.",
                    "Отладка включена: lookup и откат пишут в лог сервера, что читают, с меткой [debug], " +
                        "до /pp debug off или рестарта.",
                )
            } else {
                tr("Debug is off.", "Отладка выключена.")
            },
        )
        return Command.SINGLE_SUCCESS
    }

    private fun reconcile(source: CommandSourceStack, target: Player?): Int = withRunning(source) { running, sender ->
        if (target == null) {
            sender.say(tr("Name the player to reconcile.", "Назови игрока для сверки."))
            return 0
        }
        compare(target) { mismatches ->
            if (mismatches.isEmpty()) {
                return@compare sender.say(
                    tr("${target.name} matches the ledger; nothing differs.", "${target.name} совпадает с журналом; расхождений нет."),
                )
            }
            sender.say(
                tr(
                    "${target.name} differs from the ledger on ${mismatches.size} forms:",
                    "${target.name} расходится с журналом по предметам: ${mismatches.size}",
                ),
            )
            for (mismatch in mismatches) sender.say("  ${running.reconciliation.name(mismatch.form)} ${signed(mismatch.difference)}")
            sender.say(
                tr(
                    "Anything held before the ledger was opened differs by exactly that much for ever; " +
                        "a difference that stays put is that constant rather than a leak.",
                    "Всё, что было до открытия журнала, навсегда расходится ровно на эту величину; " +
                        "неизменная разница – это она, а не утечка.",
                ),
            )
        }
    }

    // The slots may only be read on the region that ticks the player, and RocksDB has no business
    // running out there, so the two halves of a reconciliation are two hops instead of one task.
    private fun compare(player: Player, delayTicks: Long = 1, andThen: (List<Mismatch>) -> Unit) {
        val running = this.running ?: return
        player.scheduler.runDelayed(this, {
            // The pass is the only writer for a player's own slots and it runs a tick behind the
            // events that ask for it, so the slots are read here against a ledger that has not been
            // told about the last thing the player did. Running the pass first is what makes the two
            // sides the same moment; without it every recent movement reads as a difference.
            running.capture.recompute(player)
            val live = running.capture.ownSlots(player)
            // ponytail: a pass of this player's later in this same millisecond still counts; a row sequence
            // number in place of the clock if that ever shows.
            val at = System.currentTimeMillis()
            server.asyncScheduler.runNow(this) {
                // The writer runs on a thread of its own, and what it has not written yet is missing
                // from the balance the comparison is about to read.
                running.ledger.drain()
                andThen(running.reconciliation.compare(player.uniqueId, live, at))
            }
        }, null, delayTicks)
    }

    // A hole in the capture gives itself away by being systematic: the same form, the same direction,
    // on many players at once. That shape only shows on the flow of live data, so the pass runs on
    // everyone and says nothing about the players who balance.
    //
    // A difference is looked at once more a little later, with the slots it sits in. One gone again is
    // only absent from the new snapshot: that is the shape of the two sides caught apart, but something
    // that took an item and put it back in between looks the same.
    private fun reconcileEveryone() {
        val reconciliation = running?.reconciliation ?: return
        if (!isEnabled) return
        fun describe(mismatches: List<Mismatch>) = mismatches.joinToString { mismatch ->
            val slots = mismatch.slots.entries.joinToString(" ") { (holder, by) ->
                "${holder::class.simpleName}:${holder.slot} ${signed(by)}"
            }
            "${reconciliation.name(mismatch.form)} ${signed(mismatch.difference)} [$slots]"
        }
        for (player in server.onlinePlayers) {
            compare(player) { mismatches ->
                if (mismatches.isEmpty()) return@compare
                logger.info("reconcile ${player.name}: ${describe(mismatches)}")
                compare(player, RECHECK_TICKS) { again ->
                    logger.info("reconcile ${player.name} again: " + if (again.isEmpty()) "matches" else describe(again))
                }
            }
        }
    }

    private fun onRegion(at: Location, task: () -> Unit) {
        server.regionScheduler.run(this, at) { task() }
    }

    private fun onBlock(block: Block, task: () -> Unit) = onRegion(block.location, task)

    private fun onEntity(entity: Entity, task: () -> Unit) {
        entity.scheduler.run(this, { task() }, null)
    }

    private fun listen(vararg listeners: Listener) = listeners.forEach { server.pluginManager.registerEvents(it, this) }
}
