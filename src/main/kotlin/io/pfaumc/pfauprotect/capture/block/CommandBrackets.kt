package io.pfaumc.pfauprotect.capture.block

import ca.spottedleaf.concurrentutil.util.Priority
import ca.spottedleaf.moonrise.common.util.TickThread
import com.mojang.brigadier.Command
import com.mojang.brigadier.RedirectModifier
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.context.ParsedArgument
import com.mojang.brigadier.exceptions.CommandSyntaxException
import com.mojang.brigadier.tree.CommandNode
import io.papermc.paper.threadedregions.RegionizedServer
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.capture.item.CommandBirths
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.rollback.slotsOf
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import net.minecraft.commands.CommandResultCallback
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument
import net.minecraft.commands.arguments.coordinates.BlockPosArgument
import net.minecraft.commands.arguments.coordinates.Vec3Argument
import net.minecraft.commands.arguments.selector.EntitySelector
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.ComponentUtils
import net.minecraft.server.commands.LootCommand
import net.minecraft.server.commands.SummonCommand
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.gamerules.GameRules
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.phys.Vec3
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.abs
import net.minecraft.world.entity.Entity as NmsEntity
import net.minecraft.world.level.block.state.BlockState as NmsBlockState

// The commands that rewrite blocks and what they hold. `/item` is not registered on Canvas at all.
private val BLOCK_COMMANDS = listOf("setblock", "fill", "clone", "place", "data", "loot", "summon", "enchant", "kill")

// Of `/execute`, only where it stores what the command behind it answers.
private val STORES = listOf("result", "success").flatMap { kind -> listOf("block", "entity").map { listOf("store", kind, it) } }

private val DATA_WRITES = setOf("merge", "remove", "modify")

// A block coordinate shifted right by this is its chunk's.
private const val CHUNK_SHIFT = 4

// A physics update from a fill spills over: `/fill` and `/clone` wait until the region holds this much
// around the area. Kept equal to theirs, so the wait here is over exactly when their own would be.
private const val HOP_BUFFER_CHUNKS = 2

// Beyond this an area is not read: a structure placed with the bounds guessed at can reach it, and
// holding millions of states to compare would cost the tick more than the command did.
private const val MAX_BRACKET_BLOCKS = 4_000_000L

// Whoever typed the command: `execute as` makes another its entity, and the doing is not theirs.
private val CommandSourceStack.typedBy: UUID? get() = (bukkitSender as? Player)?.uniqueId

// How long a command may be away: `/loot` and `/data` hop to what they take from and then to what they write, loading both,
// and go without a word where the entity they take from is gone by then.
private const val PATIENCE_NANOS = 60_000_000_000L
private val GIVEN_UP = CompletableFuture.delayedExecutor(PATIENCE_NANOS, TimeUnit.NANOSECONDS)

// How long what it is to write is read as closely as can be, and how often after that.
private const val CLOSE_NANOS = 1_000_000_000L
private const val PAUSE_MILLIS = 50L
private val PAUSE = CompletableFuture.delayedExecutor(PAUSE_MILLIS, TimeUnit.MILLISECONDS)

// How far the bounds of a `/place` are guessed, by what it places: the command does not say before it
// runs. A template is at most a structure block's 48.
private const val PLACE_FEATURE_REACH = 16

// A giant tree grows to some thirty blocks, and a feature reaches so far only upwards.
private const val PLACE_FEATURE_RISE = 32
private const val PLACE_TEMPLATE_REACH = 48
private const val PLACE_STRUCTURE_REACH = 64

private val COMMAND_FIELD = CommandNode::class.java.getDeclaredField("command").apply { isAccessible = true }

private val MODIFIER_FIELD = CommandNode::class.java.getDeclaredField("modifier").apply { isAccessible = true }

private fun CommandNode<*>.under(label: String, path: List<String>): CommandNode<*>? =
    path.fold(getChild(label) as CommandNode<*>?) { node, word -> node?.getChild(word) }

// An optional argument the command did not give, or one the parser would have refused.
private inline fun <T> argumentOrNull(read: () -> T): T? = try {
    read()
} catch (_: CommandSyntaxException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private val ARGUMENTS_FIELD = CommandContext::class.java.getDeclaredField("arguments").apply { isAccessible = true }

/**
 * Whether the command throws before it hops anywhere: too much at once, a copy over its own source, a chunk not loaded. The
 * dispatcher has to hear that, and what waits for a region first would answer otherwise: `/fill` would load what it refuses.
 */
private fun refusedAtOnce(name: String, areas: List<Area>, context: CommandContext<CommandSourceStack>): Boolean {
    if (name != "fill" && name != "clone") return false
    if (areas.first().volume > context.source.level.gameRules.get(GameRules.MAX_BLOCK_MODIFICATIONS)) return true
    if (name == "fill") return false
    val (from, to) = areas
    val over = from.level === to.level && from.box.intersects(to.box) && context.nodes.none { it.node.name in OVERLAPPING }
    return over || !from.loaded() || !to.loaded()
}

private val OVERLAPPING = setOf("force", "move")

/** What a command is yet to write, an area of blocks or an entity, for a `Late` to go after. */
internal interface Watched {
    /** Whether this thread may read it and the write goes ahead within the call. */
    fun owned(): Boolean

    /** The first read where it may not: ahead of the write. */
    fun hop(task: () -> Unit)

    /** Behind whatever waits for its thread already, also where this is that thread. */
    fun queue(task: () -> Unit)

    /** Reads it as it is; what this returns files what has changed since. */
    fun read(): () -> Unit

    /** The command answers, on the thread it wrote on. */
    fun answered(failed: Boolean, file: () -> Unit)
}

/** [read][Watched.read], and with nothing to file where it fails: the command itself still has to run. */
internal fun Watched.tried(): () -> Unit {
    val file = unlessItFails(::read) ?: return {}
    return { unlessItFails(file) }
}

private inline fun <T> unlessItFails(capture: () -> T): T? = runCatching(capture).onFailure {
    Logger.getLogger("PfauProtect").log(Level.SEVERE, "what a command changed could not be read; it is not on record", it)
}.getOrNull()

/**
 * What writes with no answer of its own: read right ahead of it and filed right behind it, the way the write itself goes, which
 * is at once where the thread is the right one.
 */
internal fun around(watched: Watched, write: () -> Unit) {
    if (watched.owned()) return watched.tried().let { file -> write().also { file() } }
    var file: (() -> Unit)? = null
    watched.queue { file = watched.tried() }
    write()
    watched.queue { file?.invoke() }
}

/** A box of blocks in one level, both corners included. */
internal class Area(
    val level: ServerLevel,
    val minX: Int,
    val minY: Int,
    val minZ: Int,
    val maxX: Int,
    val maxY: Int,
    val maxZ: Int,
) {
    val box: BoundingBox get() = BoundingBox(minX, minY, minZ, maxX, maxY, maxZ)
    val volume: Long get() = (maxX - minX + 1).toLong() * (maxY - minY + 1) * (maxZ - minZ + 1)

    val minChunkX: Int get() = minX shr CHUNK_SHIFT
    val minChunkZ: Int get() = minZ shr CHUNK_SHIFT
    private val maxChunkX: Int get() = maxX shr CHUNK_SHIFT
    private val maxChunkZ: Int get() = maxZ shr CHUNK_SHIFT

    fun contains(level: ServerLevel, x: Int, y: Int, z: Int) = level === this.level && x in minX..maxX && y in minY..maxY && z in minZ..maxZ

    fun holds(entity: BlockEntity): Boolean {
        val at = entity.blockPos
        return (entity.level as? ServerLevel)?.let { contains(it, at.x, at.y, at.z) } == true
    }

    /** The place of a position in the order [forEachPosition] goes in. */
    fun indexOf(x: Int, y: Int, z: Int) = ((x - minX) * (maxY - minY + 1) + y - minY) * (maxZ - minZ + 1) + z - minZ

    fun loaded() = level.hasChunksAt(BlockPos(minX, minY, minZ), BlockPos(maxX, maxY, maxZ))

    fun owned() = TickThread.isTickThreadFor(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ)

    // x outermost and z innermost: a read and the settle after it pair positions by this order.
    inline fun forEachPosition(action: (x: Int, y: Int, z: Int) -> Unit) {
        for (x in minX..maxX) for (y in minY..maxY) for (z in minZ..maxZ) action(x, y, z)
    }

    /** Whether this region holds the area with the margin around it. */
    fun ownedAround() = TickThread.isTickThreadFor(
        level,
        minChunkX - HOP_BUFFER_CHUNKS,
        minChunkZ - HOP_BUFFER_CHUNKS,
        maxChunkX + HOP_BUFFER_CHUNKS,
        maxChunkZ + HOP_BUFFER_CHUNKS,
    )

    /** Whether `/fill` and `/clone` write here within the call: this region holds the area, loaded, with the margin around it. */
    fun writable(): Boolean = ownedAround() && level.`moonrise$areChunksLoaded`(
        minChunkX - HOP_BUFFER_CHUNKS,
        minChunkZ - HOP_BUFFER_CHUNKS,
        maxChunkX + HOP_BUFFER_CHUNKS,
        maxChunkZ + HOP_BUFFER_CHUNKS,
    )

    /** Runs the task where [writable] holds; [onRegion] would run it at once on a region whose margin is not loaded yet. */
    fun onLoaded(task: () -> Unit) = level.`moonrise$loadChunksAsync`(
        minChunkX - HOP_BUFFER_CHUNKS,
        maxChunkX + HOP_BUFFER_CHUNKS,
        minChunkZ - HOP_BUFFER_CHUNKS,
        maxChunkZ + HOP_BUFFER_CHUNKS,
        ChunkStatus.FULL,
        Priority.NORMAL,
    ) { task() }

    fun onRegion(task: () -> Unit) = level.`canvas$loadOrRunAtChunksAsync`(
        minChunkX - HOP_BUFFER_CHUNKS,
        maxChunkX + HOP_BUFFER_CHUNKS,
        minChunkZ - HOP_BUFFER_CHUNKS,
        maxChunkZ + HOP_BUFFER_CHUNKS,
        Priority.NORMAL,
    ) { task() }

    /** Behind whatever waits for the region already, also where this is that region. */
    fun queue(task: () -> Unit) {
        RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(level, minChunkX, minChunkZ, task)
    }

    companion object {
        /** Within the world's height; of no volume where all of it is above or below. */
        fun of(level: ServerLevel, a: BlockPos, b: BlockPos): Area = Area(
            level,
            minOf(a.x, b.x),
            maxOf(minOf(a.y, b.y), level.minY),
            minOf(a.z, b.z),
            maxOf(a.x, b.x),
            minOf(maxOf(a.y, b.y), level.maxY),
            maxOf(a.z, b.z),
        )

        fun around(level: ServerLevel, at: BlockPos, reach: Int, rise: Int = reach) =
            of(level, at.offset(-reach, -reach, -reach), at.offset(reach, rise, reach))
    }
}

// What stood at one position: the state, and for a block entity the whole tag and what it held.
internal class Standing(val state: NmsBlockState, val payload: ByteArray?, val contents: List<Pair<ItemKey, Int>?>?)

internal fun standingAt(level: ServerLevel, pos: BlockPos, codec: ItemFormCodec): Standing {
    val entity = level.getBlockEntity(pos)
    return Standing(level.getBlockState(pos), payloadOf(entity, level.registryAccess()), contentsOf(entity, codec))
}

/** What the slots of a block hold; null for one that has none, and while its loot is not rolled yet. */
internal fun contentsOf(entity: BlockEntity?, codec: ItemFormCodec): List<Pair<ItemKey, Int>?>? =
    slotsOf(entity)?.takeUnless { lootWaits(entity) }?.let { slots ->
        List(slots.size) { slot ->
            val stack = slots.get(slot)
            if (stack.isEmpty) null else codec.encode(stack).let { it.key to it.count }
        }
    }

/**
 * What something other than a hand did to a set of positions, from a reading of each before and after:
 * a block row where the state or the tag changed, and per slot the items that went or came. A slot that
 * kept its item and changed its count moves only the difference. A position whose block was replaced is
 * collected as well, because the item a player built it from is still booked to it and has to be
 * written off.
 */
internal class Difference(
    private val world: UUID,
    private val cause: Cause,
    private val emptied: Cause,
    private val filled: Cause,
    private val made: Kind,
    private val actor: UUID?,
    val timestamp: Long,
) {
    private class Move(val from: Holder, val to: Holder, val key: ItemKey, val qty: Int, val cause: Cause, val kind: Kind)

    val rows = ArrayList<BlockChange>()

    // Where air stood there may still be the note of a block that went unseen, taken by another plugin.
    val replaced = ArrayList<WorldBlock>()
    private val moves = ArrayList<Move>()

    val moved: Boolean get() = moves.isNotEmpty()

    /** Files how a position changed; what it holds now was brought [from] another where that is known. */
    fun add(at: BlockPos, was: Standing, now: Standing, blockRow: Boolean = true, from: WorldBlock? = null) {
        val x = at.x
        val y = at.y
        val z = at.z
        val stateChanged = was.state != now.state
        val payloadChanged = !(was.payload contentEquals now.payload)
        if (blockRow && (stateChanged || payloadChanged)) {
            rows += BlockChange(
                x, y, z,
                was.state.asBlockData().asString, now.state.asBlockData().asString,
                cause, timestamp, actor = actor,
                payloadBefore = was.payload, payloadAfter = now.payload,
            )
        }
        if (was.state.block != now.state.block) replaced += WorldBlock(world, x, y, z)
        val held = now.contents.orEmpty()
        moveSlots(was.contents.orEmpty(), if (from == null) held else emptyList()) { slot -> Container(world, x, y, z, slot) }
        if (from != null) {
            for ((slot, item) in held.withIndex()) {
                val source = Container(from.world, from.x, from.y, from.z, slot)
                item?.let { moves += Move(source, Container(world, x, y, z, slot), it.first, it.second, filled, Kind.TRANSFER) }
            }
        }
    }

    private fun moveSlots(old: List<Pair<ItemKey, Int>?>, new: List<Pair<ItemKey, Int>?>, holder: (Int) -> Container) {
        for (slot in 0 until maxOf(old.size, new.size)) {
            val gone = old.getOrNull(slot)
            val come = new.getOrNull(slot)
            val at = holder(slot)
            if (gone != null && come != null && gone.first == come.first) {
                val difference = come.second - gone.second
                if (difference > 0) moves += Move(Void, at, come.first, difference, filled, made)
                if (difference < 0) moves += Move(at, Void, gone.first, -difference, emptied, Kind.TRANSFER)
                continue
            }
            gone?.let { moves += Move(at, Void, it.first, it.second, emptied, Kind.TRANSFER) }
            come?.let { moves += Move(Void, at, it.first, it.second, filled, made) }
        }
    }

    /**
     * Takes [qty] of what came into the block of [at] out of the movements, below zero of what left it, the one of that very
     * slot first, as one that gives [reverts] back. Where so much did not move, as much had gone the other way at the same
     * time, and that is added.
     */
    fun takeApart(at: Container, item: ItemKey, qty: Int, reverts: PostingRef): Transfer {
        val n = abs(qty)
        fun there(move: Move) = (if (qty > 0) move.to else move.from) as? Container
        val own = moves.filter {
            (if (qty > 0) it.from else it.to) == Void && there(it)?.copy(slot = at.slot) == at && it.qty >= n &&
                it.key.form.contentEquals(item.form)
        }
        val move = own.firstOrNull { there(it) == at } ?: own.firstOrNull()
        if (move == null) {
            val (into, out) = Move(Void, at, item, n, filled, made) to Move(at, Void, item, n, emptied, Kind.TRANSFER)
            moves += if (qty > 0) out else into
            return transfer(if (qty > 0) into else out, listOf(reverts))
        }
        val rest = Move(move.from, move.to, move.key, move.qty - n, move.cause, move.kind)
        if (rest.qty > 0) moves[moves.indexOf(move)] = rest else moves -= move
        return transfer(Move(move.from, move.to, move.key, n, move.cause, move.kind), listOf(reverts))
    }

    /** The slot movements as one transaction; `reverts` rides on it into the table of compensations. */
    fun transfers(reverts: List<PostingRef> = emptyList()): List<Transfer> =
        moves.mapIndexed { i, move -> transfer(move, if (i == 0) reverts else emptyList()) }

    private fun transfer(move: Move, reverts: List<PostingRef>) = Transfer(
        move.cause, move.from, move.to, move.key.form, move.key.damage, move.qty, timestamp, move.kind,
        actor = actor, reverts = reverts,
    )

    // A block a player put down still holds the item it was made from; whatever replaced it took it away.
    fun writeOff(placed: PlacedForms) =
        placed.writeOff(replaced) { at, form -> Transfer(emptied, at, Void, form, null, 1, timestamp, actor = actor) }
}

/** The loot just rolled into a block that held nothing else. */
internal fun rolledRows(world: UUID, pos: BlockPos, now: Standing, timestamp: Long, actor: UUID? = null): List<Transfer> =
    Difference(world, Cause.LOOT_GENERATE, Cause.LOOT_GENERATE, Cause.LOOT_GENERATE, Kind.TRANSFER, actor, timestamp)
        .apply { add(pos, Standing(now.state, now.payload, null), now, blockRow = false) }
        .transfers()

/**
 * Stands in for whoever runs a command, to hear the moment it answers: the last thing it does, on the region it wrote on and
 * in the same task. The answer is then given by the real one, word for word and to the same ears.
 */
internal class Told(private val real: CommandSourceStack, private val answering: (failed: Boolean) -> Unit) : CommandSource {
    private var failed = false
    private var broadcast = false

    override fun acceptsSuccess(): Boolean {
        answering(false)
        failed = false
        broadcast = false
        return true
    }

    override fun acceptsFailure(): Boolean {
        answering(true)
        failed = true
        return true
    }

    // Asked only of an answer every operator is to hear, before it is given.
    override fun shouldInformAdmins(): Boolean {
        broadcast = true
        return false
    }

    override fun sendSystemMessage(message: Component) =
        if (failed) real.sendFailure(message, false) else real.sendSuccess(Supplier { message }, broadcast)

    override fun alwaysAccepts() = real.source.alwaysAccepts()

    override fun getBukkitSender(wrapper: CommandSourceStack): CommandSender = real.source.getBukkitSender(wrapper)

    /** The command as it was given, run by this. */
    fun runs(context: CommandContext<CommandSourceStack>): CommandContext<CommandSourceStack> = context.copyFor(
        real.withSource(this).also { it.bypassSelectorPermissions = real.bypassSelectorPermissions },
    )
}

/** What an argument of a command named. A selector that picks at random would pick others for the command than were read. */
private class Named(private val argument: String, val found: List<NmsEntity>) :
    EntitySelector(
        found.size, true, false, emptyList(), null, { it }, null, EntitySelector.ORDER_ARBITRARY, false, null, null, null, false,
    ) {
    override fun findSingleEntity(sender: CommandSourceStack): NmsEntity = found.single()

    override fun findEntities(sender: CommandSourceStack): List<NmsEntity> = found

    /** The command as it was given, but for the argument, which finds these again. */
    fun handedTo(context: CommandContext<CommandSourceStack>): CommandContext<CommandSourceStack> {
        @Suppress("UNCHECKED_CAST") // Declared so; only the type of the field is lost.
        val given = ARGUMENTS_FIELD.get(context) as Map<String, ParsedArgument<CommandSourceStack, *>>
        val range = given.getValue(argument).range
        return CommandContext(
            context.source, context.input, given + (argument to ParsedArgument(range.start, range.end, this)), context.command,
            context.rootNode, context.nodes, context.range, context.child, context.redirectModifier, context.isForked,
        )
    }
}

/** Whose thread this is. */
open class Threads {
    /** Whether this thread may read an entity. */
    open fun owns(entity: NmsEntity): Boolean = TickThread.isTickThreadFor(entity)

    /** At once where this thread owns the place, or behind whatever waits for the one that does. */
    open fun behind(level: ServerLevel, at: BlockPos, task: () -> Unit) {
        if (TickThread.isTickThreadFor(level, at)) return task()
        Area.of(level, at, at).queue(task)
    }
}

/**
 * Brackets each block command with a read of its area before and after, on the region that owns it, and
 * files whatever changed under whoever ran it. The node's own executor is swapped for the bracket, so the
 * console, a player and `execute … run` all go through it. Canvas has no datapack functions that could go past it.
 * An entity `/data` or `/loot replace` writes to is read the same way, on its own thread.
 */
class CommandBrackets(
    // Where the changes of blocks go.
    private val file: (UUID, List<BlockChange>) -> Unit,
    private val codec: ItemFormCodec,
    private val placed: PlacedForms,
    // Reads an entity on its own thread; what it returns files what has changed since. One `/kill` is about to take is only
    // read, under [Cause.ENTITY_BROKEN]: what its end was is written as it ends.
    private val edited: (NmsEntity, Cause, UUID?) -> () -> Unit,
    private val threads: Threads = Threads(),
    private val sink: (List<Transfer>) -> Unit,
) {
    // Named by the command where it has causes of its own.
    private enum class Writes(val filled: Cause, val emptied: Cause, val made: Kind = Kind.TRANSFER) {
        WRITE(Cause.CMD_SETBLOCK_FILL_FILL, Cause.CMD_SETBLOCK_FILL_VOID),
        CLONE(Cause.CMD_CLONE_CONTAINER, Cause.CMD_CLONE_MOVE_VOID, Kind.CLONE),
        DATA(Cause.CMD_DATA_MERGE, Cause.CMD_DATA_MERGE),
        LOOT(Cause.CMD_LOOT, Cause.CMD_LOOT),
        ENCHANT(Cause.CMD_ENCHANT, Cause.CMD_ENCHANT),
        KILL(Cause.ENTITY_BROKEN, Cause.ENTITY_BROKEN),
        ;

        companion object {
            fun of(command: String) = entries.firstOrNull { it.name.equals(command, ignoreCase = true) } ?: WRITE
        }
    }

    private class By(val kind: Writes, val actor: UUID?)

    private inner class Blocks(private val area: Area, private val by: By, private val moving: Moving? = null) : Watched {
        private val clone = by.kind == Writes.CLONE

        override fun owned() = if (clone) area.ownedAround() else area.owned()

        override fun hop(task: () -> Unit) = if (clone) area.onRegion(task) else area.queue(task)

        override fun queue(task: () -> Unit) = area.queue(task)

        override fun read(): () -> Unit {
            // `/loot` names one block.
            if (by.kind == Writes.LOOT) rollIn()
            val stood = read(area)
            return { if (!shut()) settle(Before(area, stood, moving), by) }
        }

        private val pos get() = BlockPos(area.minX, area.minY, area.minZ)

        @Volatile
        private var rolled: RolledAhead? = null

        // Filed ahead of what the command wrote: what that went over had come out of the table by then.
        private fun rollIn() {
            val chest = area.level.getBlockEntity(pos)?.takeIf(::lootWaits) ?: return
            // Another one stood here at the read before.
            shut()
            val ahead = RolledAhead(chest, codec, area.level.registryAccess(), area.level.world.uid, actor = null, sink)
            rolled = ahead
            // ponytail: a server stopped within that minute, after a command that went without a word, has the loot in the chest
            // and not on record.
            GIVEN_UP.execute { area.queue { ahead.shut(area.level.getBlockEntity(pos)) } }
        }

        private fun shut() = rolled?.shut(area.level.getBlockEntity(pos)) == true

        // An answer from elsewhere is a refusal by where the command takes from.
        override fun answered(failed: Boolean, file: () -> Unit) {
            if (area.owned()) file() else if (rolled != null) area.queue { shut() }
        }
    }

    private inner class Edited(private val entity: NmsEntity, private val by: By) : Watched {
        override fun owned() = threads.owns(entity)

        override fun hop(task: () -> Unit) = queue(task)

        // The scheduler the command itself hands its write to, so what is queued first runs first.
        override fun queue(task: () -> Unit) {
            entity.bukkitEntity.taskScheduler.schedule({ _: NmsEntity -> task() }, { _: NmsEntity -> }, 1L)
        }

        override fun read() = edited(entity, by.kind.filled, by.actor)

        // A refusal wrote nothing, and whatever ticked on since the reading is nobody's.
        override fun answered(failed: Boolean, file: () -> Unit) {
            if (failed) return
            if (owned()) file() else queue(file)
        }
    }

    /**
     * What the command may get to only later, on the thread that owns it. It is read over and over until then, each time behind
     * whatever that thread already waits to do and so right ahead of the write: what others change there meanwhile is theirs.
     * A region hears one packet between two of its tasks, so an edit a player sends in just there, after the last read and
     * before the write, is still filed as the command's. [births] is a clone's target, whose drops are the clone's.
     * One of several targets, not [alone], is read once: the command answers after the last of them, and this one may be
     * written long before that.
     */
    // ponytail: of several, what else happens to one between the read and the answer is filed as the command's as well; to
    // tell them apart takes hearing of each write.
    internal class Late(private val watched: Watched, private val births: CommandBirths.Area? = null, private val alone: Boolean = true) {
        private val since = System.nanoTime()
        private val over = AtomicBoolean()
        private val repeats = births == null && alone

        /** The command was run: a clone's write is on its way there by now. */
        @Volatile
        private var asked = false

        @Volatile
        private var stood: (() -> Unit)? = null

        // The first read goes the way the write will go: at once where that is written within the call.
        fun start() {
            births?.let(CommandBirths::await)
            if (watched.owned()) stood = watched.tried() else watched.hop(::again)
        }

        private fun again() {
            if (over.get()) return
            stood = watched.tried()
            val waited = System.nanoTime() - since
            when {
                if (births != null) asked else !repeats || waited > PATIENCE_NANOS -> Unit
                waited < CLOSE_NANOS -> watched.queue(::again)
                // It takes its time: read over in every spare moment of the region until then, this would keep a core busy.
                else -> PAUSE.execute { watched.queue(::again) }
            }
        }

        /** The command came back. Without its answer, it writes here in a later task: this goes on ahead of it. */
        fun returned() {
            asked = true
            if (repeats && !over.get() && watched.owned()) watched.queue(::again)
        }

        /** The command answers: what it wrote stands, and nobody else has been here since. */
        fun written(failed: Boolean) {
            val file = stood
            if (cancel() && file != null) watched.answered(failed, file)
        }

        /** The command broke off. A clone's own bracket files what had gone by then. */
        fun dropped() {
            if (births == null) written(failed = true) else cancel()
        }

        fun cancel(): Boolean {
            births?.let(CommandBirths::written)
            return over.compareAndSet(false, true)
        }
    }

    private inner class Bracketed(val original: Command<CommandSourceStack>, val name: String) : Command<CommandSourceStack> {
        override fun run(context: CommandContext<CommandSourceStack>): Int {
            val named = runCatching { entitiesWritten(name, context) }
                .onFailure { Debug.log { "/$name is not bracketed: ${it.message}" } }
                .getOrNull()
            // Players are not `/data`'s to change, and what `/loot` or `/enchant` does in their slots is read by their own capture.
            val entities = named?.found.orEmpty().filterNot { it is ServerPlayer }
            return when {
                name == "loot" && context.nodes.getOrNull(1)?.node?.name == "spawn" ->
                    spawned(context, Vec3Argument.getVec3(context, "targetPos"), Cause.CMD_LOOT, LootCommand::class.java)
                name == "summon" -> spawned(
                    context,
                    argumentOrNull { Vec3Argument.getVec3(context, "pos") } ?: context.source.position,
                    Cause.CMD_SUMMON_ITEMS,
                    SummonCommand::class.java,
                )
                name == "kill" -> killed(named, context)
                named != null && entities.isNotEmpty() ->
                    answered(entities.map { Late(Edited(it, by(context)), alone = named.found.size == 1) }, named.handedTo(context))
                // Only players: a selector that picks at random is not to pick a mob the second time.
                else -> overBlocks(named?.handedTo(context) ?: context)
            }
        }

        // Players as well: whose hand it was their death does not say. With nobody named, it takes whoever runs it.
        private fun killed(named: Named?, context: CommandContext<CommandSourceStack>): Int {
            val found = named?.found ?: listOfNotNull(context.source.entity).takeIf { context.nodes.size == 1 }.orEmpty()
            for (one in found.map { Edited(it, by(context)) }) {
                val file = { one.tried().invoke() }
                if (one.owned()) file() else one.queue(file)
            }
            return original.run(named?.handedTo(context) ?: context)
        }

        private fun by(context: CommandContext<CommandSourceStack>) = By(Writes.of(name), context.source.typedBy)

        private fun overBlocks(context: CommandContext<CommandSourceStack>): Int {
            // Whatever goes wrong while the area is worked out, the command itself still has to run.
            val areas = runCatching { areasOf(name, context) }
                .onFailure { Debug.log { "/$name is not bracketed: ${it.message}" } }
                .getOrNull()
            // An area of nothing is one outside the world, which the command itself refuses.
            val known = !areas.isNullOrEmpty() && areas.all { it.volume in 1..MAX_BRACKET_BLOCKS }
            if (areas == null || !known || refusedAtOnce(name, areas, context)) return original.run(context)
            val by = by(context)
            // `/data` and `/loot` hop by themselves, and answer the same whether they did.
            return if (name != "data" && name != "loot") {
                owning(areas, by, context)
            } else {
                answered(listOf(Late(Blocks(areas.single(), by))), context)
            }
        }

        // It writes no block, so nothing is read: what it drops is named as it spawns, on the region of the point and maybe in
        // a later task.
        private fun spawned(context: CommandContext<CommandSourceStack>, at: Vec3, cause: Cause, command: Class<*>): Int {
            val drops = CommandBirths.Area(
                context.source.level.world.uid,
                BoundingBox(BlockPos.containing(at)),
                cause,
                context.source.typedBy,
                command.name,
                PATIENCE_NANOS,
            )
            CommandBirths.await(drops)
            // `/summon` answers at once, with what it makes still queued for another's region: that is waited for.
            val answered = Told(context.source) {
                threads.behind(context.source.level, BlockPos.containing(at)) { CommandBirths.written(drops) }
            }
            var ran = false
            try {
                return original.run(answered.runs(context)).also { ran = true }
            } finally {
                if (!ran) CommandBirths.written(drops)
            }
        }

        // Run here when nothing has to hop: the count of a fill is what `execute store` and a
        // conditional read, and a syntax failure belongs to the dispatcher. Only a hop has to answer
        // before the command has run. A fill or a clone called without its margin would put the write
        // off to a later task, and whatever others did until then would be filed under its author. A fill
        // waits for the margin to load, a clone only to own it, and each hop below asks for the same.
        private fun owning(areas: List<Area>, by: By, context: CommandContext<CommandSourceStack>): Int {
            // A clone only reads its source, unless it moves the blocks: a change there meanwhile is not its doing.
            val written = if (name == "clone" && context.nodes.none { it.node.name == "move" }) areas.drop(1) else areas
            val margin = name == "fill" || name == "clone"
            if (areas.all { if (margin) it.writable() else it.owned() }) return bracket(written, by, context, rethrow = true)
            val hopped = { bracket(written, by, context) }
            if (name == "fill") areas.first().onLoaded { hopped() } else areas.first().onRegion { hopped() }
            return Command.SINGLE_SUCCESS
        }

        private fun bracket(areas: List<Area>, by: By, context: CommandContext<CommandSourceStack>, rethrow: Boolean = false): Int {
            // What a clone reads or clears is this region's and changes within the call; its target may be another's.
            val clone = by.kind == Writes.CLONE
            val here = if (clone) areas.dropLast(1) else areas
            val before = unlessItFails { here.map(::read) }
            val moving = here.firstOrNull()?.takeIf { clone && before != null }?.let { source ->
                val filter = argumentOrNull { BlockPredicateArgument.getBlockPredicate(context, "filter") }
                Moving(source, checkNotNull(before).first(), areas.last(), pickedOf(source, filter))
            }
            val late = if (clone) Late(Blocks(areas.last(), by, moving), birthsIn(areas.last(), by)) else null
            var ran = false
            return try {
                CommandBirths.during(areas.map { birthsIn(it, by) }) {
                    if (late == null) original.run(context) else answered(listOf(late), context)
                }.also { ran = true }
            } catch (failure: CommandSyntaxException) {
                if (rethrow) throw failure
                // Thrown on the region rather than to the dispatcher, so it is reported the way the
                // server reports a failure once it has hopped.
                context.source.sendFailure(ComponentUtils.fromMessage(failure.rawMessage))
                0
            } finally {
                // A feature may say it failed with some of its blocks put; a clone refused has moved nothing.
                // Moved onto part of its own source, a block is the target's: read in both, it would be filed twice.
                if (before != null && (ran || !clone)) {
                    unlessItFails {
                        here.forEachIndexed { index, area -> settle(Before(area, before[index], moving, areas.drop(index + 1)), by) }
                    }
                }
            }
        }

        private fun answered(lates: List<Late>, context: CommandContext<CommandSourceStack>): Int {
            lates.forEach(Late::start)
            var ran = false
            try {
                val told = Told(context.source) { failed -> lates.forEach { it.written(failed) } }
                return original.run(told.runs(context)).also { ran = true }
            } finally {
                lates.forEach { if (ran) it.returned() else it.dropped() }
            }
        }
    }

    /**
     * `/execute store` into a block or an entity, which writes once the command behind it has answered. Canvas looks for the
     * target then as well, not before the command runs (`ArgProvider.scheduleAndAccess`), so a wrong one is refused as late.
     */
    private inner class Stored(val original: RedirectModifier<CommandSourceStack>) : RedirectModifier<CommandSourceStack> {
        override fun apply(context: CommandContext<CommandSourceStack>): Collection<CommandSourceStack> =
            listOf(context.source.withCallback({ success, result -> store(context, success, result) }, CommandResultCallback::chain))

        private fun store(context: CommandContext<CommandSourceStack>, success: Boolean, result: Int) {
            val named = argumentOrNull { Named("target", listOf(EntityArgument.getEntity(context, "target"))) }
            val block = if (named == null) argumentOrNull { BlockPosArgument.getLoadedBlockPos(context, "target") } else null
            // Alone, without the stores ahead of it: each of those answers for itself.
            val alone = (named?.handedTo(context) ?: context).copyFor(context.source.withCallback(CommandResultCallback.EMPTY))
            val write = { original.apply(alone).forEach { it.callback().onResult(success, result) } }
            val by = By(Writes.DATA, context.source.typedBy)
            val watched = named?.found?.single()?.takeIf { it !is ServerPlayer }?.let { Edited(it, by) }
                ?: block?.let { Blocks(Area.of(context.source.level, it, it), by) }
            // One with nothing there to write to is for the command to refuse, and so is a player.
            if (watched == null) write() else around(watched, write)
        }
    }

    private fun birthsIn(area: Area, by: By) =
        CommandBirths.Area(area.level.world.uid, area.box, by.kind.filled, by.actor, patience = PATIENCE_NANOS)

    private fun areasOf(name: String, context: CommandContext<CommandSourceStack>): List<Area>? {
        val level = context.source.level
        return when (name) {
            "setblock" -> BlockPosArgument.getLoadedBlockPos(context, "pos").let { listOf(Area.of(level, it, it)) }
            "fill" -> {
                val (from, to) = listOf("from", "to").map { BlockPosArgument.getLoadedBlockPos(context, it) }
                listOf(Area.of(level, from, to))
            }
            "clone" -> cloneAreas(context)
            "place" -> placeAreas(context)
            "data", "loot" -> listOfNotNull(blockWritten(context)?.let { Area.of(level, it, it) })
            else -> null
        }
    }

    // The entities a `/data`, a `/loot replace` or an `/enchant` writes to, and those a `/kill` takes.
    private fun entitiesWritten(name: String, context: CommandContext<CommandSourceStack>): Named? {
        if (name == "enchant" || name == "kill") return Named("targets", EntityArgument.getEntities(context, "targets").toList())
        val words = context.nodes.drop(1).map { it.node.name }
        if (words.getOrNull(1) != "entity") return null
        return when (words.first()) {
            in DATA_WRITES -> Named("target", listOf(EntityArgument.getEntity(context, "target")))
            "replace" -> Named("entities", EntityArgument.getEntities(context, "entities").toList())
            else -> null
        }
    }

    // The one block a `/data` or a `/loot` writes to; null where it only reads, or gives to an entity.
    private fun blockWritten(context: CommandContext<CommandSourceStack>): BlockPos? {
        val words = context.nodes.drop(1).map { it.node.name }
        val block = words.getOrNull(1) == "block"
        return when (words.firstOrNull()) {
            in DATA_WRITES -> if (block) BlockPosArgument.getLoadedBlockPos(context, "target") else null
            "insert" -> BlockPosArgument.getLoadedBlockPos(context, "targetPos")
            "replace" -> if (block) BlockPosArgument.getLoadedBlockPos(context, "targetPos") else null
            else -> null
        }
    }

    // The area read and the area written; a dimension not named is where the command runs.
    private fun cloneAreas(context: CommandContext<CommandSourceStack>): List<Area> {
        val level = context.source.level
        val from = argumentOrNull { DimensionArgument.getDimension(context, "sourceDimension") } ?: level
        val to = argumentOrNull { DimensionArgument.getDimension(context, "targetDimension") } ?: level
        val begin = BlockPosArgument.getLoadedBlockPos(context, from, "begin")
        val end = BlockPosArgument.getLoadedBlockPos(context, from, "end")
        val copied = Area.of(from, begin, end)
        val destination = BlockPosArgument.getLoadedBlockPos(context, to, "destination")
        val target = Area.of(
            to,
            destination,
            destination.offset(copied.maxX - copied.minX, copied.maxY - copied.minY, copied.maxZ - copied.minZ),
        )
        return listOf(copied, target)
    }

    // Guessed around where it places, by what it places; null when the command names nothing placeable.
    private fun placeAreas(context: CommandContext<CommandSourceStack>): List<Area>? {
        val what = context.nodes.getOrNull(1)?.node?.name ?: return null
        val named = if (what == "jigsaw") "position" else "pos"
        val given = context.nodes.any { it.node.name == named }
        val at = if (given) BlockPosArgument.getLoadedBlockPos(context, named) else BlockPos.containing(context.source.position)
        val reach = when (what) {
            "feature" -> PLACE_FEATURE_REACH
            "template" -> PLACE_TEMPLATE_REACH
            else -> PLACE_STRUCTURE_REACH
        }
        return listOf(Area.around(context.source.level, at, reach, if (what == "feature") PLACE_FEATURE_RISE else reach))
    }

    private fun read(area: Area): Array<Standing> {
        CrafterCaptureListener.told(area::holds)
        val cursor = BlockPos.MutableBlockPos()
        val out = ArrayList<Standing>(area.volume.toInt())
        area.forEachPosition { x, y, z -> out += standingAt(area.level, cursor.set(x, y, z), codec) }
        return out.toTypedArray()
    }

    // An area as it stood before the command, and what a clone was [moving] then; what lies in [elsewhere] too is settled there.
    internal class Before(val area: Area, val stood: Array<Standing>, val moving: Moving?, val elsewhere: List<Area> = emptyList()) {
        /**
         * Files what became of a position. What was carried off is filed where it arrived, as one movement: a rollback of
         * either end finds the other by it.
         */
        fun file(difference: Difference, at: Triple<Int, Int, Int>, was: Standing, after: Array<Standing>) {
            val (x, y, z) = at
            val now = after[area.indexOf(x, y, z)]
            val source = elsewhere.isNotEmpty()
            val left = moving?.takeIf { if (source) now.state != was.state && it.carries(x, y, z) else it.leaves(x, y, z) }
            val before = if (left != null) Standing(was.state, was.payload, null) else was
            val stands = left?.leftAs(x, y, z, now) ?: now
            difference.add(BlockPos(x, y, z), before, stands, from = if (source) null else moving?.cameFrom(x, y, z))
        }
    }

    private fun settle(before: Before, by: By) {
        val area = before.area
        CrafterCaptureListener.seen(area::holds)
        val kind = by.kind
        val after = read(area)
        val world = area.level.world.uid
        val difference = Difference(world, Cause.BLK_COMMAND, kind.emptied, kind.filled, kind.made, by.actor, System.currentTimeMillis())
        var index = 0
        area.forEachPosition { x, y, z ->
            val was = before.stood[index++]
            if (before.elsewhere.none { it.contains(area.level, x, y, z) }) before.file(difference, Triple(x, y, z), was, after)
        }
        if (difference.rows.isEmpty() && !difference.moved) return
        file(world, difference.rows)
        if (difference.moved) sink(difference.transfers())
        difference.writeOff(placed)
    }

    /**
     * Swaps every executor under the block commands for its bracket; a reload builds them anew. Returns the
     * commands not found where the server runs them from.
     */
    fun wrap(commands: Commands): List<String> {
        // The server runs a copy of the tree it shows to plugins, made before any of them saw it. The copy is
        // changed in place: adding a node again would lose the server its counterpart, and with it the aliases
        // other plugins redirect to it.
        val shown = commands.upstreamDispatcher.root
        val executed = commands.parseBox().dispatcher.root
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CommandNode<*>, Boolean>())
        val missed = ArrayList<String>()
        for ((name, path) in BLOCK_COMMANDS.map { it to emptyList<String>() } + STORES.map { "execute" to it }) {
            for (label in listOf(name, "minecraft:$name")) {
                val literal = shown.under(label, path) ?: continue
                walk(literal, seen, name)
                executed.under(label, path)?.let { walk(it, seen, name) } ?: missed.add(label)
            }
        }
        return missed
    }

    private fun walk(node: CommandNode<*>, seen: MutableSet<CommandNode<*>>, name: String) {
        if (!seen.add(node)) return
        // Whatever the copy is parsed with, the server hands its executors a CommandSourceStack.
        @Suppress("UNCHECKED_CAST")
        val command = node.command as Command<CommandSourceStack>?
        if (command != null && command !is Bracketed) COMMAND_FIELD.set(node, Bracketed(command, name))
        @Suppress("UNCHECKED_CAST") // As above.
        val modifier = node.redirectModifier as RedirectModifier<CommandSourceStack>?
        if (modifier != null && name == "execute" && modifier !is Stored) MODIFIER_FIELD.set(node, Stored(modifier))
        for (child in node.children) walk(child, seen, name)
    }
}
