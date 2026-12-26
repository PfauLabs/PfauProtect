package io.pfaumc.pfauprotect.rollback

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager
import io.papermc.paper.threadedregions.RegionizedServer
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.Phrase
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.PreviewBlocks
import io.pfaumc.pfauprotect.api.PreviewEntities
import io.pfaumc.pfauprotect.api.PreviewResult
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.offThread
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.HandNote
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Share
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.sayNamed
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.storage.RunNote
import io.pfaumc.pfauprotect.tr
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.math.abs

// How long the chunks a rollback holds get to load before it gives up on them.
private const val LOAD_MILLIS = 60_000L

// How often it looks whether they have.
private const val LOAD_POLL_MILLIS = 50L

// How long a rollback waits for the mobs of the chunks it loaded to enter the world, and how often it looks.
private const val ENTITY_LOAD_MILLIS = 10_000L
private const val ENTITY_POLL_MILLIS = 50L

// How long a rollback keeps its chunks after it is done, for the taking back queued behind it.
internal const val HOLD_LINGER_TICKS = 200L

private const val CONCURRENT_CHUNKS = 8

private const val NANOS_PER_SECOND = 1e9

// Canvas loads an unloaded chunk for `canvas$loadOrRunAtChunksAsync` and then never calls back when no
// player keeps it loaded: the rollback waited for good and answered nothing. So a rollback holds its
// chunks itself, with a ticket of its own, each run under its own identifier so that two runs over the
// same chunk never take each other's hold away. Neither saved with the world nor timed out.
private val ROLLBACK_HOLD = TicketType<Long>(0L, TicketType.FLAG_LOADING or TicketType.FLAG_SIMULATION).apply {
    `moonrise$setIdentifierComparator`(Comparator.naturalOrder())
}
private val HOLDS = AtomicLong()

internal typealias Work = List<Pair<ServerLevel, ChunkPlan>>

/** What the chunk system is asked for; a test with no server under it answers for it here. */
internal object ChunkSystem {
    /** Runs a task on the region of a chunk. */
    @Volatile
    var onRegion: (ServerLevel, ChunkPlan, () -> Unit) -> Unit = { level, chunk, task ->
        RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(level, chunk.chunkX, chunk.chunkZ) { task() }
    }

    /** Whether the chunks of a hold load, where not by the server itself. */
    @Volatile
    var loads: ((Work) -> Boolean)? = null
}

/**
 * The chunks one rollback works in, held loaded until it is done: each worked chunk and its neighbours,
 * which a block on its edge tells it changed. [loose] ones are held too but never waited for: where a mob was
 * unloaded is only a hint, waited for through the mob itself, and one that does not load stops no repair.
 */
internal class ChunkHold(
    val work: Work,
    loose: Work = emptyList(),
) {
    val held = work + loose
    private val id = HOLDS.incrementAndGet()

    // One step under full at the worked chunk is full one chunk around it.
    private val level = ChunkHolderManager.FULL_LOADED_TICKET_LEVEL - 1

    /** False when the chunks did not load in time; the hold is released then. */
    fun take(): Boolean {
        ChunkSystem.loads?.let { return it(work) }
        var ready = false
        try {
            for ((world, chunk) in held) {
                val holders = world.`moonrise$getChunkTaskScheduler`().chunkHolderManager
                holders.addTicketAtLevel(ROLLBACK_HOLD, chunk.chunkX, chunk.chunkZ, level, id)
                holders.processTicketUpdates(chunk.chunkX, chunk.chunkZ)
            }
            val until = System.currentTimeMillis() + LOAD_MILLIS
            ready = loaded()
            while (!ready && System.currentTimeMillis() <= until) {
                Thread.sleep(LOAD_POLL_MILLIS)
                ready = loaded()
            }
        } finally {
            // Never timed out: a ticket left behind keeps its chunks loaded until the server stops.
            if (!ready) release()
        }
        return ready
    }

    private fun loaded() = work.all { (world, c) ->
        world.`moonrise$areChunksLoaded`(c.chunkX - 1, c.chunkZ - 1, c.chunkX + 1, c.chunkZ + 1)
    }

    fun release() {
        if (ChunkSystem.loads != null) return
        for ((world, chunk) in held) {
            world.`moonrise$getChunkTaskScheduler`().chunkHolderManager
                .removeTicketAtLevel(ROLLBACK_HOLD, chunk.chunkX, chunk.chunkZ, level, id)
        }
    }
}

private fun levelOf(world: UUID): ServerLevel? = (Bukkit.getWorld(world) as? CraftWorld)?.handle

private fun sectionOf(at: WorldBlock) = Triple(at.world, SectionPos.blockToSectionCoord(at.x), SectionPos.blockToSectionCoord(at.z))

/** Gets to what is in chunks nobody is near: by where a pile fell, and by where a mob was last unloaded. */
internal class Reach(private val plugin: Plugin, private val blocks: BlockLogs) {
    /**
     * Where each of these was last unloaded: one led off through a portal and left where nobody is near is in no
     * lookup by UUID, and would read as gone.
     */
    fun parked(uuids: List<UUID>): Map<UUID, WorldBlock> = uuids.distinct().mapNotNull { uuid ->
        blocks.parkedAt(uuid)?.let { (world, at) ->
            uuid to WorldBlock(world, SectionPos.sectionToBlockCoord(at.chunkX), 0, SectionPos.sectionToBlockCoord(at.chunkZ))
        }
    }.toMap()

    /** The chunks of these places the work does not hold already, once each. */
    fun beyond(work: Work, places: Collection<WorldBlock>): Work {
        val held = work.mapTo(HashSet()) { (level, chunk) -> Triple(level.world.uid, chunk.chunkX, chunk.chunkZ) }
        return places.map(::sectionOf).distinct().filter { it !in held }
            .mapNotNull { (world, x, z) -> levelOf(world)?.let { it to ChunkPlan(x, z, emptyList()) } }
    }

    /**
     * Holds loaded the chunks past `work` that what is owed lies or stands in, and waits for it to be there: in a chunk
     * nobody is near it reads as gone, and would be given out of nothing while it still exists. Null when the chunks
     * of the piles did not load in time; a mob's is only a hint. Off the region threads.
     */
    fun hold(owed: List<Owed>, work: Work = emptyList()): ChunkHold? {
        val trails = owed.flatMap { it.trail.all }
        val all = owed + trails.flatMap { it.passed }
        val piles = (all.mapNotNull { it.taker as? Lying } + trails.flatMap { it.boxes }.map { it.pile })
            .mapNotNull { pile -> pile.spot?.let { pile.entity to it } }.toMap()
        val stores = all.mapNotNull { (it.taker as? Stored)?.at } + trails.flatMap { it.stashes }.map { it.at }
        val mobs = parked(stores.filterIsInstance<EntitySlot>().map { it.uuid })
        val hold = ChunkHold(beyond(work, piles.values), beyond(work, mobs.values))
        if (!hold.take()) return null
        val loaded = hold.held.mapTo(HashSet()) { (level, chunk) -> Triple(level.world.uid, chunk.chunkX, chunk.chunkZ) }
        var ready = false
        try {
            await((piles + mobs).filterValues { sectionOf(it) in loaded }.keys)
            ready = true
        } finally {
            // Nobody else has it to let go of.
            if (!ready) hold.release()
        }
        return hold
    }

    /**
     * A chunk read from disk counts as loaded before its entities are in the world, so what the hold just loaded is
     * waited for, on the global region: looking an entity up by its UUID is a tick thread's business. One not there by
     * then is taken as gone.
     */
    fun await(uuids: Collection<UUID>) {
        val until = System.currentTimeMillis() + ENTITY_LOAD_MILLIS
        while (uuids.isNotEmpty() && System.currentTimeMillis() < until) {
            val seen = CompletableFuture<Boolean>()
            Bukkit.getGlobalRegionScheduler().execute(plugin) { seen.complete(uuids.all { Bukkit.getEntity(it) != null }) }
            val left = until - System.currentTimeMillis()
            // A global region that does not run in time, as while the server stops, ends the wait as well.
            if (seen.completeOnTimeout(false, left.coerceAtLeast(1), TimeUnit.MILLISECONDS).get()) return
            Thread.sleep(ENTITY_POLL_MILLIS)
        }
    }
}

/** What a preview dropped or replaced while it was read comes to. */
internal val DROPPED = PreviewResult("refused", "The preview was cancelled or replaced by a newer one while it was being read.")

/**
 * What waits for a preview or an apply: [release] lets the next rollback run, called once, however this one ends. [wanted]
 * says whether anybody still waits: a preview dropped or replaced while it is read is not shown. [turn] is an apply's.
 */
internal class Ends(
    val release: () -> Unit = {},
    val done: (PreviewResult) -> Unit = {},
    val wanted: () -> Boolean = { true },
    val turn: Running? = null,
)

/** The [turn] an apply took at [startedAt]. */
internal class Running(private val turn: Turn, private val startedAt: Long) {
    val lost: Boolean get() = turn.lost(startedAt)

    fun goesOn(reads: Boolean): Boolean = turn.goesOn(startedAt, reads)
}

/** One preview or apply on its way: who asked, for what, and who hears how it went. */
internal class Ask(
    val sender: CommandSender,
    val target: LookupTarget,
    val query: LookupQuery,
    val apply: Boolean,
    ends: Ends,
) {
    val release = ends.release
    val done = ends.done
    val wanted = ends.wanted
    private val turn = ends.turn

    /** Asked before each step of an apply: false once it is to begin nothing more. [reads]: the step waits for no region. */
    fun goesOn(reads: Boolean = false): Boolean = turn?.goesOn(reads) != false

    /** Why it began nothing more. */
    val stoppedBy: String
        get() = if (turn?.lost == true) {
            tr(
                "stopped: silent for ten minutes, it was taken as lost, and another rollback took its turn",
                "остановлено: десять минут без признаков жизни, откат сочтён потерянным, и начался другой",
            )
        } else {
            tr("stopped by /pp cancel", "остановлено через /pp cancel")
        }

    /** The end of it, with nothing touched: `hint` is one line more for the chat alone. */
    fun refuse(why: Phrase, hint: String? = null) {
        sender.say(why.text)
        done(PreviewResult("refused", why.en))
        hint?.let(sender::say)
        release()
    }
}

/**
 * What crossed the hands a rollback names, and what earlier rollbacks it undoes moved through players' hands; [partly], how many
 * of those are left as they are, for only some of what they moved is asked for.
 */
internal class Crossed(val moves: List<HandMove>, val undone: List<HandNote>, val partly: Int = 0) {
    val empty: Boolean get() = moves.isEmpty() && undone.isEmpty()
}

/**
 * What a rollback read: [where] it works as its heading says it, the plans of the worlds, and what crossed the hands
 * it names since [since]. [leftBefore] counts the positions that stood as the rolled-back players left them when the
 * window opened; [began], when the read did, for the time the whole of it took.
 */
internal class Found(
    val where: Phrase,
    val since: Long,
    val plans: List<Planned>,
    val hands: Crossed,
    val leftBefore: Int,
    val began: Long,
) {
    /** Whether nobody is to get or give anything for what no place tells of: a death, or what crossed hands. */
    val handless: Boolean get() = plans.all { it.deaths.isEmpty() && it.births.isEmpty() } && hands.empty

    /** The same with nothing of that: hands come after every place, and a /pp cancel leaves what is not begun. */
    fun withoutHands() = Found(
        where,
        since,
        plans.map(Planned::places),
        Crossed(emptyList(), emptyList()),
        leftBefore,
        began,
    )
}

/** Carries out what a rollback read, or shows it: chunk by chunk, then the live entities, then the taking back. */
class Runner(
    private val plugin: Plugin,
    private val ledger: RocksItemLog,
    private val chunks: ChunkRollback,
    private val confiscations: Confiscations,
) {
    val ghosts = Ghosts(plugin)

    internal fun close() = confiscations.close()

    /** What is not begun by the time the apply is told to stop stays as it is. */
    internal fun start(ask: Ask, found: Found) {
        // It has read what it needs, and waits for its chunks.
        ask.goesOn()
        val work = found.plans.mapNotNull { plan -> levelOf(plan.world)?.let { it to plan } }
            .flatMap { (level, plan) -> plan.chunks.map { level to it } }
        when {
            !ask.wanted() -> ask.done(DROPPED).also { ask.release() }
            work.isEmpty() && found.handless -> nothing(ask, found)
            else -> begin(ask, found, work)
        }
    }

    private fun nothing(ask: Ask, found: Found) {
        val nothing = Phrase("Nothing to roll back: ${found.where.en}.", "Откатывать нечего: ${found.where.ru}.")
        ask.sender.say(nothing.text)
        Handover(ask.sender, apply = false, confiscations).partly(found.hands.partly)
        ask.done(PreviewResult("ready", nothing.en, PreviewBlocks(0, 0, 0), 0, PreviewEntities(0, 0, 0, 0)))
        ask.release()
    }

    private fun begin(ask: Ask, found: Found, work: Work) {
        val parked = confiscations.reach.parked(changedMobs(work))
        val hold = ChunkHold(work, confiscations.reach.beyond(work, parked.values))
        if (!hold.take()) {
            val seconds = TimeUnit.MILLISECONDS.toSeconds(LOAD_MILLIS)
            ask.refuse(
                Phrase(
                    "Rollback refused: the chunks it works in did not load within $seconds s.",
                    "Откат отклонён: чанки отката не загрузились за $seconds с.",
                ),
            )
            return
        }
        var under = false
        try {
            confiscations.reach.await(parked.keys)
            Run(ask, found, hold).start(work)
            under = true
        } finally {
            if (!under) hold.release()
        }
    }

    // The mobs the rollback changes back or takes away.
    private fun changedMobs(work: Work): List<UUID> = work.flatMap { (_, chunk) -> chunk.positions.flatMap { it.entities } }
        .filter { it.oldest.kind != EntityKind.REMOVED && !it.removed }.map { it.uuid }

    // What one chunk or one entity fails with is logged, and costs the rest of the rollback nothing.
    @Suppress("TooGenericExceptionCaught")
    private inline fun guarded(level: Level, what: String, failed: () -> Unit = {}, work: () -> Unit) {
        try {
            work()
        } catch (failure: Throwable) {
            plugin.logger.log(level, what, failure)
            failed()
        }
    }

    /**
     * [act] on every chunk, held loaded, on its own region, and [then] once all have had their turn. A few at a time, each
     * starting the next as it ends: a /pp cancel then reaches the chunks not begun yet. The next one is queued even
     * where this is its region: run at once, each would nest in the one before, and all of them in one tick.
     */
    private fun eachChunk(work: Work, then: () -> Unit, act: (ServerLevel, ChunkPlan) -> Unit) {
        if (work.isEmpty()) return then()
        val left = AtomicInteger(work.size)
        val queue = ConcurrentLinkedQueue(work)
        fun next() {
            val (level, chunk) = queue.poll() ?: return
            ChunkSystem.onRegion(level, chunk) {
                act(level, chunk)
                if (left.decrementAndGet() == 0) then()
                next()
            }
        }
        repeat(minOf(CONCURRENT_CHUNKS, work.size)) { next() }
    }

    // Once every chunk is put back, the liquid left running goes, and the world is told of it all. Told to stop or lost, it
    // ends what it began all the same, here and in the taking back: left halfway, what it gave back would be there twice.
    private fun settle(ask: Ask, work: Work, then: () -> Unit) {
        fun tried(what: String, act: (ServerLevel, ChunkPlan) -> Unit) = { level: ServerLevel, chunk: ChunkPlan ->
            ask.goesOn()
            guarded(Level.WARNING, "a rollback could not $what the chunk at ${chunk.chunkX} ${chunk.chunkZ}") { act(level, chunk) }
        }
        val told = {
            val changed = work.groupBy({ it.first }) { it.second.changed.keys }.mapValues { (_, keys) -> keys.flatten().toHashSet() }
            eachChunk(work, then, tried("settle") { level, chunk -> chunks.tell(level, chunk, changed.getValue(level)) })
        }
        eachChunk(work, told, tried("drain", chunks::drainLeft))
    }

    // Live entities are worked on their own threads once every chunk is done; the rest waits for them.
    private fun entityJobs(total: Tally, then: () -> Unit) {
        val jobs = synchronized(total) { total.jobs.toList() }
        if (jobs.isEmpty()) return then()
        val left = AtomicInteger(jobs.size)
        val done = { if (left.decrementAndGet() == 0) then() }
        for (job in jobs) job.start(plugin, total, done)
    }

    /**
     * Lets go of the chunks once all of the taking back of a [run] is through. The piles it takes back lie in them, and taking
     * them is queued on the global region and then on the pile's own, after the rollback itself is done: let go of before,
     * they would read as gone while they still lie there.
     */
    private fun held(run: Long, holds: () -> List<ChunkHold>) = Errands {
        ledger.chases.end(run)
        // The chunks of a stopping server are let go of without this.
        if (!plugin.isEnabled) return@Errands
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { holds().forEach(ChunkHold::release) }, HOLD_LINGER_TICKS)
    }

    /** One rollback from its reading on, and the tally its chunks add to. */
    private inner class Run(val ask: Ask, val found: Found, val hold: ChunkHold) {
        val sender = ask.sender
        val apply = ask.apply
        val actor = (sender as? Player)?.uniqueId
        private val say = Handover(sender, apply, confiscations)

        // On record before anything of it is, under when it began.
        private val began = if (apply) begun() else 0
        private val order = Order(actor, sender, began, errands = held(began) { listOfNotNull(hold, beyond) })

        private fun begun(): Long = System.currentTimeMillis().also { ledger.fileRun(RunNote(it, 0, actor)) }

        // Where what is taken back lies past the rollback's own chunks, held from the taking on.
        private var beyond: ChunkHold? = null
        val total = Tally().apply {
            since = found.since
        }

        fun start(work: Work) {
            // Only deaths or hands to give back for, and no place to touch: straight on to them.
            if (work.isEmpty()) return finishing()
            val progress = Progress((sender as? Player)?.takeIf { apply }, work.size)
            val settled = { entityJobs(total, ::finishing) }
            // A chunk a /pp cancel kept the rollback from is left as it was, its water too.
            val begun = ConcurrentLinkedQueue<Pair<ServerLevel, ChunkPlan>>()
            // Of two chunks side by side, one region's and so one after the other, the later finds the first one's blocks back.
            val planned = work.flatMapTo(ConcurrentHashMap.newKeySet()) { (_, chunk) -> chunk.positions.map { it.at } }
            eachChunk(work, { if (apply) settle(ask, begun.toList(), settled) else settled() }) { level, chunk ->
                if (apply && !ask.goesOn()) {
                    total.add(Tally().apply { skipped = chunk.positions.size })
                } else {
                    begun += level to chunk
                    val failed = { total.add(Tally().apply { failed = chunk.positions.size }) }
                    guarded(Level.SEVERE, "a rollback chunk at ${chunk.chunkX} ${chunk.chunkZ} failed", failed) {
                        total.add(chunks.run(level, chunk, actor, apply, planned))
                    }
                    if (apply) chunk.positions.forEach { planned -= it.at }
                }
                progress.step()
            }
        }

        // Following what was given back to whoever holds it reads the ledger, which a region thread may not.
        private fun finishing() {
            plugin.offThread(
                sender,
                "taking back what the rollback at ${found.where} gave back failed",
                tr(
                    "Taking back what the rollback gave back failed; the server log has the details.",
                    "Изъятие возвращённого откатом не удалось; подробности в логе сервера.",
                ),
            ) {
                var finished = false
                try {
                    val left = if (apply && !ask.goesOn(reads = true)) found.withoutHands() else found
                    finish(left)
                    finished = true
                    if (apply && !ask.goesOn(reads = true)) {
                        say.stopped(ask.stoppedBy, hands = left !== found && !found.handless, places = total.skipped)
                    }
                } finally {
                    try {
                        confiscations.letGo(order)
                        if (!finished) ask.done(PreviewResult("refused", Texts.ROLLBACK_FAILED_EN))
                    } finally {
                        letGo()
                    }
                }
            }
        }

        private fun letGo() {
            val took = (System.nanoTime() - found.began) / NANOS_PER_SECOND
            Metrics.rollbacks.labelValues(if (apply) "apply" else "preview").observe(took)
            // What it takes is on its way from chest to chest still, and an undoing of it waits for that.
            if (apply) ledger.chases.begin(order.run)
            ask.release()
            order.errands.end()
        }

        // [found] is what is left to be done past the places, which are done.
        private fun finish(found: Found) {
            total.count(found.hands.moves)
            // What the chunks did is read below: which postings it gave back, and what it put where.
            if (apply) ledger.drain()
            val spent = askedBefore(ledger, found.since, total.undid.isNotEmpty() || found.hands.undone.isNotEmpty())
            val ended = maxOf(System.currentTimeMillis(), total.stamp)
            val undoing = Undoing(ledger, total.undid, found.hands.undone, order, spent)
            if (apply) ledger.fileRun(RunNote(order.run, ended, actor, undoing.undoes))
            // The dead first: what a killer passed on is somebody's loss before it is where a thief's debt may be looked for.
            val fallen = found.plans.flatMap { plan ->
                plan.deaths.distinctBy { it.eventId to it.uuid }.map { Fallen(ledger, it, plan.world, spent) }
            }.map { it to it.restitution() }
            val births = found.plans.flatMap { it.births }
            total.births += births
            val paid = { item: Owed, share: Share, from: Holder -> if (apply) confiscations.notePaid(item, share, from, order) }
            val owed = merged(owedFor(ledger, total, spent, paid) + undoing.owed)
            if (!ask.wanted()) return ask.done(DROPPED)
            carryOut(undoing)
            // What earlier rollbacks gave back to players or took from them, with what crossed hands in this one.
            val given = Undoing(ledger, total.undid, found.hands.undone, order, spent, hands = true)
            total.count(given.moves)
            // Dropped while that was read: its report and its ghosts would come after the word that it is gone.
            if (!apply && !ask.wanted()) return ask.done(DROPPED)
            Report(ask, found, total).tell()
            say.undoing(undoing)
            if (!apply && sender is Player) ghosts.show(sender, total.ghosts, total.contents, ask.wanted)
            say.partly(found.hands.partly)
            val buckets = total.buckets.map { it to confiscations.hands.whoHas(it) }
            val others = buckets.map { it.second } + fallen.flatMap { it.second }
            if (reached(owed + others + total.hands.filterNot { it.unread }.flatMap { it.owed })) {
                for ((death, back) in fallen) giveBack(death, back)
                say.undoing(given)
                carryOut(given)
                undoHands()
            } else {
                confiscations.letGo(order)
            }
            // Once it is known who has what commands made, and what of what they took goes back with a block. Whatever could be
            // got to: what they made is taken below all the same, and is not to be asked for again.
            val laid = Commanded(births).laid(spent, order.run)
            say.layingBack(laid)
            if (apply) confiscations.hands.unmake(births, laid, order)
            buckets.forEach(::swapBack)
            say.takingBack(owed)
            if (apply) confiscations.take(owed, order)
        }

        private fun carryOut(undoing: Undoing) {
            if (apply) confiscations.carryOut(undoing, order)
            // Settled by now: failing before that, it lets go of them.
            order.holding.clear()
        }

        // What cannot be got to is not given back: it would be given out of nothing while it still lies there. Nor is it taken,
        // and what it was stolen from is full again by now: only undoing this has the next rollback ask for it.
        private fun reached(owed: List<Owed>): Boolean {
            if (!apply) return true
            beyond = confiscations.reach.hold(owed, hold.work)
            if (beyond != null) return true
            order.unreached = true
            sender.say(
                tr(
                    "  some chunks did not load: what players lost is not given back, and what was stolen and lies there is not " +
                        "taken; undo this rollback (action:rollback) and run it again.",
                    "  часть чанков не загрузилась: потерянное игроками не возвращено, а украденное, что лежит там, не изъято; " +
                        "отмени этот откат (action:rollback) и повтори.",
                ),
            )
            return false
        }

        // A killed player gets back what fell out of them, wherever it went.
        private fun giveBack(fallen: Fallen, back: List<Owed>) {
            say.unread(fallen.player, fallen.cut)
            if (back.isEmpty()) return
            say.givingBack(fallen.player, back)
            if (apply) confiscations.hands.restore(fallen.move(back), handsOf(fallen.player), order)
        }

        // What crossed a player's hands: one line each way per player, then each crossing on its own.
        private fun undoHands() {
            for ((player, moves) in total.hands.groupBy { it.player }) {
                say.unread(player, moves.filter { it.unread }.flatMap { move -> move.owed.map { it.formId } })
                val (back, away) = moves.filterNot { it.unread }.partition { it.back }
                if (back.isNotEmpty()) say.givingBack(player, merged(back.flatMap { it.owed }))
                say.takingAway(away)
                if (!apply) continue
                for (move in back) confiscations.hands.restore(move, handsOf(player), order)
                for (move in away) confiscations.hands.takeAway(move, handsOf(player), order)
            }
        }

        // Each move has a number of its own in this rollback, by which undoing it finds what was settled for it.
        private var moved = 0

        private fun handsOf(player: UUID) = PlayerInv(player, moved++)

        // A mob let out of a bucket is no longer in it: the bucket with the mob for the one it was before.
        private fun swapBack(one: Pair<Bucketed, Owed>) {
            val (bucket, has) = one
            val who = nameOrId(bucket.player)
            val full = confiscations.words.name(bucket.withMob)
            val empty = confiscations.words.name(bucket.empty)
            if (!apply) {
                sender.sayNamed(
                    tr("  would swap back $full from $who for $empty.", "  будет обменено обратно у $who: $full на $empty."),
                )
                return
            }
            sender.sayNamed(tr("  swapping back $full from $who for $empty:", "  обмениваю обратно у $who: $full на $empty:"))
            confiscations.hands.exchange(bucket, has, order)
        }
    }
}

/** What a rollback says of who gives up and who gets what, to whoever asked for it. */
private class Handover(private val sender: CommandSender, private val apply: Boolean, private val confiscations: Confiscations) {
    fun undoing(undoing: Undoing) {
        val hide = Places.hidden(sender)
        val back = undoing.owing.map { (player, debt) -> Owed(Carrier(player), debt.formId, abs(debt.qty)) } +
            undoing.laid.map(::lying)
        returning(back)
        if (undoing.released.isNotEmpty()) {
            val what = confiscations.words.describe(undoing.released, hide)
            sender.sayNamed(tr("  debts to the undone rollback struck off: $what", "  снимаются долги по отменяемому откату: $what"))
        }
        if (undoing.late.isNotEmpty()) {
            val who = undoing.late.joinToString(", ", transform = ::nameOrId)
            sender.say(
                tr(
                    "  $who was paying a debt to the undone rollback at this moment, and it could not be struck off: what was taken " +
                        "from them just now is to be handed back.",
                    "  $who: долг по отменяемому откату отдавался в этот самый миг, снять его не удалось. Взятое у них сейчас " +
                        "верни вручную.",
                ),
            )
        }
        if (undoing.unrecorded) {
            sender.say(
                tr(
                    "  an undone rollback has no records (an older version ran it, or a purge took them): what it took does not go back.",
                    "  у отменяемого отката нет записей (его выполнила прежняя версия или их удалила очистка): изъятое им не возвращается.",
                ),
            )
        }
    }

    private fun returning(back: List<Owed>) {
        if (back.isEmpty()) return
        val what = confiscations.words.describe(back, Places.hidden(sender))
        sender.sayNamed(
            if (apply) {
                tr("  giving back what the undone rollback took: $what", "  возвращаю изъятое отменённым откатом: $what")
            } else {
                tr("  would give back what the undone rollback took: $what", "  будет возвращено изъятое отменяемым откатом: $what")
            },
        )
    }

    /** What came into players' hands is taken away; what an undone rollback took off the ground and nobody has goes there again. */
    fun takingAway(moves: List<HandMove>) {
        val (laid, owed) = moves.flatMap { move -> move.owed.map { move to it } }
            .partition { (move, item) -> move.origin.lay != null && item.taker is Vanished }
        takingBack(merged(owed.map { it.second }))
        returning(laid.map { (_, item) -> Owed(Lying(UUID.randomUUID()), item.formId, item.qty) })
    }

    /** What of an earlier rollback the words of this one part. */
    fun partly(left: Int) {
        if (left == 0) return
        sender.say(
            tr(
                "  $left hand-overs of the undone rollback are left as they are: they moved other items as well.",
                "  передач отменяемого отката оставлено как есть: $left – вместе с названным в них были и другие предметы.",
            ),
        )
    }

    private fun lying(laid: Laid) = Owed(Lying(UUID.randomUUID()), laid.gift.formId, laid.gift.qty)

    /** What commands had taken off piles. */
    fun layingBack(laid: List<Laid>) {
        if (laid.isEmpty()) return
        val what = confiscations.words.describe(laid.map(::lying), Places.hidden(sender))
        sender.sayNamed(
            if (apply) {
                tr("  putting back on the ground what a command took: $what", "  возвращаю на землю убранное командой: $what")
            } else {
                tr("  would put back on the ground what a command took: $what", "  на землю будет возвращено убранное командой: $what")
            },
        )
    }

    /** What a /pp cancel came to, past the [places] it left, which the report tells of: [hands] says it left those as well. */
    fun stopped(by: String, hands: Boolean, places: Int) {
        if (hands) {
            sender.say(
                tr(
                    "  $by: what players lost and what crossed their hands is left as it is.",
                    "  $by: потерянное игроками и прошедшее через их руки осталось как есть.",
                ),
            )
        } else if (places == 0) {
            sender.say(tr("  $by, but all of it was done.", "  $by, но всё уже было сделано."))
        }
    }

    fun unread(player: UUID, forms: Collection<Long>) {
        if (forms.isEmpty()) return
        val who = nameOrId(player)
        val what = forms.map(confiscations.words::name).distinct().joinToString(", ")
        sender.sayNamed(
            tr(
                "  left as it is for $who: $what; more happened to it than one rollback reads.",
                "  для $who оставлено как есть: $what; с этим случилось больше, чем читает один откат.",
            ),
        )
    }

    fun givingBack(player: UUID, back: List<Owed>) {
        val who = nameOrId(player)
        val what = confiscations.words.describe(back, Places.hidden(sender))
        sender.sayNamed(
            if (apply) {
                tr("  giving back to $who what they lost: $what", "  возвращаю игроку $who потерянное: $what")
            } else {
                tr("  would give back to $who what they lost: $what", "  будет возвращено игроку $who потерянное: $what")
            },
        )
    }

    fun takingBack(owed: List<Owed>) {
        if (owed.isEmpty()) return
        val whom = confiscations.words.describe(owed, Places.hidden(sender))
        sender.sayNamed(
            if (apply) {
                tr("  taking back from $whom:", "  изымаю: $whom:")
            } else {
                tr("  would take back from $whom.", "  будет изъято: $whom.")
            },
        )
    }
}

/** How far an apply has got, above the hotbar of whoever ran it, at most a few times a second. */
private class Progress(private val player: Player?, private val chunks: Int) {
    private val shown = AtomicLong()
    private val passed = AtomicInteger()

    fun step() {
        val done = passed.incrementAndGet()
        if (player == null) return
        val now = System.currentTimeMillis()
        val last = shown.get()
        if (done < chunks && (now - last < PROGRESS_MILLIS || !shown.compareAndSet(last, now))) return
        val percent = done * 100 / chunks
        val text = tr("Rollback: $percent% ($done/$chunks chunks)", "Откат: $percent% ($done/$chunks чанков)")
        player.sendActionBar(Ui.text(text, Ui.CHANGED))
    }
}

private const val PROGRESS_MILLIS = 250L

/** What a rollback did, or in a preview would do, said to who asked for it. */
internal class Report(private val ask: Ask, private val found: Found, private val total: Tally) {
    private val sender = ask.sender
    private val apply = ask.apply

    // The lookup that shows what a rollback undoes. None for a global rollback, which reads every loaded world
    // and the containers the players' own rows reach, where a global lookup reads only this world's actor index;
    // nor for an event, which is read around the event and not where the preview was asked; nor for a window asked through
    // the API as two moments, which no words of a lookup give.
    private val rows: String? =
        if (ask.query.global || ask.query.event != null || !ask.query.spanInWords) null else ask.query.pageCommand(ask.target, 1)

    fun tell() {
        val title = if (apply) tr("Rolled back", "Откачено") else tr("Rollback preview", "Предпросмотр отката")
        sender.sendMessage(
            Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(Ui.text("$title: "))
                .append(Ui.text(found.where.text, Ui.MUTED)).build(),
        )
        tellCounts()
        if (total.failed > 0) {
            sender.say(
                tr(
                    "  ${total.failed} positions failed; the server log has the details.",
                    "  позиций с ошибкой: ${total.failed}; подробности в логе сервера.",
                ),
            )
        }
        if (total.entitiesGoneSince > 0) {
            sender.say(
                tr(
                    "  ${total.entitiesGoneSince} entities to change back are gone since.",
                    "  сущностей, которые надо было изменить обратно, больше нет: ${total.entitiesGoneSince}.",
                ),
            )
        }
        if (apply) tellApplied() else tellPreview()
    }

    private fun tellCounts() {
        fun parts(vararg counts: Pair<Int, String>) = counts.filter { it.first > 0 }.joinToString(" · ") { "${it.second} ${it.first}" }
        val blocks = parts(
            total.changed to (if (apply) tr("put back", "возвращено") else tr("to change", "изменится")),
            total.unchanged to tr("already as they were", "уже как были"),
            total.conflicts to tr("stopped by a later change", "остановлено поздней переменой"),
        )
        val slots = parts(total.slots to (if (apply) tr("given back", "возвращено") else tr("to give back", "вернуть")))
        val entities = parts(
            total.entitiesBack to (if (apply) tr("brought back", "возвращено") else tr("to bring back", "вернуть")),
            total.entitiesTaken to (if (apply) tr("taken away", "убрано") else tr("to take away", "убрать")),
            total.entitiesReverted to (if (apply) tr("changed back", "изменено обратно") else tr("to change back", "изменить обратно")),
            total.entitiesAlready to tr("already as they were", "уже как были"),
            total.entitiesStopped to tr("stopped by a later change", "остановлено поздней переменой"),
        )
        val lines = listOf(tr("blocks", "блоки") to blocks, tr("slots", "слоты") to slots, tr("entities", "сущности") to entities)
        for ((label, counts) in lines) {
            if (counts.isEmpty()) continue
            sender.sendMessage(Component.text().append(Ui.text("  $label: ", Ui.MUTED)).append(Ui.text(counts)).build())
        }
    }

    private fun tellPreview() {
        ask.done(
            PreviewResult(
                "ready",
                null,
                PreviewBlocks(total.changed, total.unchanged, total.conflicts, total.failed),
                total.slots,
                PreviewEntities(
                    total.entitiesBack,
                    total.entitiesTaken,
                    total.entitiesReverted,
                    total.entitiesAlready,
                    total.entitiesStopped,
                ),
            ),
        )
        val blockRows = found.plans.sumOf { it.rows }
        val slotRows = found.plans.sumOf { it.postings }
        // The number after its word: "1 rows" and «1 строк» both read wrong.
        val read = tr("rows read: blocks $blockRows, slots $slotRows", "прочитано строк: блоков $blockRows, слотов $slotRows")
        sender.sendMessage(Ui.text("  $read", Ui.FAINT))
        if (found.leftBefore > 0) tellShortWindow(found.leftBefore)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(PENDING_MILLIS)
        if (sender is Player) {
            sender.sendMessage(buttons(minutes))
            return
        }
        val shows = if (rows == null) "" else tr(SHOWS_ROWS_EN, SHOWS_ROWS_RU)
        sender.say(
            tr(
                "  /pp apply within $minutes minutes runs it, /pp cancel drops it$shows.",
                "  /pp apply в течение $minutes мин применит, /pp cancel сбросит$shows.",
            ),
        )
    }

    private fun button(label: String, command: String, colour: TextColor, hint: String) = Ui.button(label, command, colour, hint, command)

    private fun buttons(minutes: Long): Component {
        val buttons = Component.text().append(Ui.text("  "))
            .append(button(tr("[apply]", "[применить]"), "/pp apply", Ui.GAINED, tr("Run this rollback", "Выполнить откат")))
            .append(Ui.text(" "))
            .append(button(tr("[cancel]", "[отменить]"), "/pp cancel", Ui.LOST, tr("Drop the preview", "Сбросить предпросмотр")))
        if (rows != null) {
            buttons.append(Ui.text(" "))
                .append(button(tr("[rows]", "[строки]"), rows, Ui.WHO, tr("The rows it undoes", "Строки, которые он отменяет")))
        }
        return buttons.append(Ui.text(tr("  expires in $minutes min", "  действует $minutes мин"), Ui.FAINT)).build()
    }

    private fun tellShortWindow(leftBefore: Int) {
        sender.say(
            tr(
                "  the window may be shorter than a full rollback needs: $leftBefore of these positions stood " +
                    "as the same player had left them when it opened, and go back to that; a longer time: reaches further.",
                "  окно может быть короче, чем нужно: позиций, которые на начало окна стояли так, как их оставил " +
                    "тот же игрок, и вернутся к этому: $leftBefore; больший time: возьмёт дальше.",
            ),
        )
    }

    // What an apply could not do, one line each.
    private fun tellApplied() {
        if (total.missed > 0) {
            sender.say(
                tr(
                    "  ${total.missed} slot postings found no room or nothing left to take out; what found no room goes back " +
                        "whole once there is some and the rollback is repeated.",
                    "  слотов без места или без того, что можно забрать: ${total.missed}; не поместившееся вернётся целиком, " +
                        "если освободить место и повторить откат.",
                ),
            )
        }
        if (total.skipped > 0) {
            sender.say(
                tr(
                    "  ${ask.stoppedBy}: ${total.skipped} positions in chunks it had not reached are left as they were.",
                    "  ${ask.stoppedBy}: позиций в нетронутых чанках осталось как было: ${total.skipped}.",
                ),
            )
        }
    }
}

private const val SHOWS_ROWS_EN = "; /pp lookup with the same words shows the rows"
private const val SHOWS_ROWS_RU = "; /pp lookup с теми же словами покажет строки"
