package io.pfaumc.pfauprotect.capture.block

import ca.spottedleaf.concurrentutil.util.Priority
import ca.spottedleaf.moonrise.common.util.TickThread
import com.mojang.brigadier.Command
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.CommandSyntaxException
import com.mojang.brigadier.tree.CommandNode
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
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.storage.PlacedForms
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.coordinates.BlockPosArgument
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.ComponentUtils
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.world.level.block.state.BlockState as NmsBlockState

// The commands that rewrite blocks. `/data`, `/item` and `/loot` are not registered on Canvas at all.
private val BLOCK_COMMANDS = listOf("setblock", "fill", "clone", "place")

// A block coordinate shifted right by this is its chunk's.
private const val CHUNK_SHIFT = 4

// A physics update from a fill spills over: `/fill` and `/clone` wait until the region holds this much
// around the area. Kept equal to theirs, so the wait here is over exactly when their own would be.
private const val HOP_BUFFER_CHUNKS = 2

// Beyond this an area is not read: a structure placed with the bounds guessed at can reach it, and
// holding millions of states to compare would cost the tick more than the command did.
private const val MAX_BRACKET_BLOCKS = 4_000_000

// How far the bounds of a `/place` are guessed, by what it places: the command does not say before it
// runs. A template is at most a structure block's 48.
private const val PLACE_FEATURE_REACH = 16
private const val PLACE_TEMPLATE_REACH = 48
private const val PLACE_STRUCTURE_REACH = 64

private val COMMAND_FIELD = CommandNode::class.java.getDeclaredField("command").apply { isAccessible = true }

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
    val volume: Long get() = (maxX - minX + 1).toLong() * (maxY - minY + 1) * (maxZ - minZ + 1)

    val minChunkX: Int get() = minX shr CHUNK_SHIFT
    val minChunkZ: Int get() = minZ shr CHUNK_SHIFT
    private val maxChunkX: Int get() = maxX shr CHUNK_SHIFT
    private val maxChunkZ: Int get() = maxZ shr CHUNK_SHIFT

    fun contains(level: ServerLevel, x: Int, y: Int, z: Int) = level === this.level && x in minX..maxX && y in minY..maxY && z in minZ..maxZ

    fun owned() = TickThread.isTickThreadFor(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ)

    // x outermost and z innermost: a read and the settle after it pair positions by this order.
    inline fun forEachPosition(action: (x: Int, y: Int, z: Int) -> Unit) {
        for (x in minX..maxX) for (y in minY..maxY) for (z in minZ..maxZ) action(x, y, z)
    }

    /** Whether `/fill` and `/clone` write here within the call: this region holds the area, loaded, with the margin around it. */
    fun writable(): Boolean {
        val fromX = minChunkX - HOP_BUFFER_CHUNKS
        val fromZ = minChunkZ - HOP_BUFFER_CHUNKS
        val toX = maxChunkX + HOP_BUFFER_CHUNKS
        val toZ = maxChunkZ + HOP_BUFFER_CHUNKS
        return TickThread.isTickThreadFor(level, fromX, fromZ, toX, toZ) && level.`moonrise$areChunksLoaded`(fromX, fromZ, toX, toZ)
    }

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

    companion object {
        fun of(level: ServerLevel, a: BlockPos, b: BlockPos): Area = Area(
            level,
            minOf(a.x, b.x),
            maxOf(minOf(a.y, b.y), level.minY),
            minOf(a.z, b.z),
            maxOf(a.x, b.x),
            minOf(maxOf(a.y, b.y), level.maxY),
            maxOf(a.z, b.z),
        )

        fun around(level: ServerLevel, at: BlockPos, reach: Int) =
            of(level, at.offset(-reach, -reach, -reach), at.offset(reach, reach, reach))
    }
}

// What stood at one position: the state, and for a block entity the whole tag and what it held.
internal class Standing(val state: NmsBlockState, val payload: ByteArray?, val contents: List<Pair<ItemKey, Int>?>?)

internal fun standingAt(level: ServerLevel, pos: BlockPos, codec: ItemFormCodec): Standing {
    val entity = level.getBlockEntity(pos)
    val contents = slotsOf(entity)?.let { slots ->
        List(slots.size) { slot ->
            val stack = slots.get(slot)
            if (stack.isEmpty) null else codec.encode(stack).let { it.key to it.count }
        }
    }
    return Standing(level.getBlockState(pos), payloadOf(entity, level.registryAccess()), contents)
}

/**
 * What something other than a hand did to a set of positions, from a reading of each before and after:
 * a block row where the state or the tag changed, and per slot the items that went or came. A slot that
 * kept its item and changed its count moves only the difference. A position whose block was replaced is
 * collected in `replaced`, because the item a player built it from is still booked to it and has to be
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
    val replaced = ArrayList<WorldBlock>()

    // Where air stood there is no item, only at times the note of a block that went unseen, taken by another plugin.
    // What stands there now has to be broken before another block is put down, and the break takes the note.
    val overAir = ArrayList<WorldBlock>()
    private val moves = ArrayList<Move>()

    val moved: Boolean get() = moves.isNotEmpty()

    fun add(x: Int, y: Int, z: Int, was: Standing, now: Standing, blockRow: Boolean = true) {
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
        if (was.state.block != now.state.block) {
            (if (was.state.isAir && !now.state.canBeReplaced()) overAir else replaced) += WorldBlock(world, x, y, z)
        }
        moveSlots(was.contents.orEmpty(), now.contents.orEmpty()) { slot -> Container(world, x, y, z, slot) }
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

    /** The slot movements as one transaction; `reverts` rides on it into the table of compensations. */
    fun transfers(reverts: List<PostingRef> = emptyList()): List<Transfer> = moves.mapIndexed { i, move ->
        Transfer(
            move.cause, move.from, move.to, move.key.form, move.key.damage, move.qty, timestamp, move.kind,
            actor = actor, reverts = if (i == 0) reverts else emptyList(),
        )
    }

    // A block a player put down still holds the item it was made from; whatever replaced it took it away.
    fun writeOff(placed: PlacedForms, sink: (List<Transfer>) -> Unit, positions: List<WorldBlock> = replaced + overAir) {
        if (positions.isEmpty()) return
        val gone = placed.takeFormsAt(positions).map { (at, form) -> Transfer(emptied, at, Void, form, null, 1, timestamp, actor = actor) }
        if (gone.isNotEmpty()) sink(gone)
    }
}

/**
 * Brackets each block command with a read of its area before and after, on the region that owns it, and
 * files whatever changed under whoever ran it. The node's own executor is swapped for the bracket, so the
 * console, a player and `execute … run` all go through it. A datapack's function does not: the server
 * compiles it, executors and all, before any plugin sees the tree.
 */
class CommandBrackets(
    private val logs: BlockLogs,
    private val codec: ItemFormCodec,
    private val placed: PlacedForms,
    private val sink: (List<Transfer>) -> Unit,
) {
    private enum class Writes(val filled: Cause, val emptied: Cause, val made: Kind) {
        WRITE(Cause.CMD_SETBLOCK_FILL_FILL, Cause.CMD_SETBLOCK_FILL_VOID, Kind.TRANSFER),
        CLONE(Cause.CMD_CLONE_CONTAINER, Cause.CMD_CLONE_MOVE_VOID, Kind.CLONE),
    }

    private inner class Bracketed(val original: Command<CommandSourceStack>, val name: String) : Command<CommandSourceStack> {
        override fun run(context: CommandContext<CommandSourceStack>): Int {
            // Whatever goes wrong while the area is worked out, the command itself still has to run.
            val areas = runCatching { areasOf(name, context) }
                .onFailure { Debug.log { "/$name is not bracketed: ${it.message}" } }
                .getOrNull()
            if (areas.isNullOrEmpty() || areas.any { it.volume > MAX_BRACKET_BLOCKS }) return original.run(context)
            val source = context.source
            val actor = (source.entity as? ServerPlayer)?.uuid
            val kind = if (name == "clone") Writes.CLONE else Writes.WRITE
            // A clone only reads its source, unless it moves the blocks: a change there meanwhile is not its doing.
            val written = if (name == "clone" && context.nodes.none { it.node.name == "move" }) areas.drop(1) else areas
            // Run here when nothing has to hop: the count of a fill is what `execute store` and a
            // conditional read, and a syntax failure belongs to the dispatcher. Only a hop has to answer
            // before the command has run. A fill or a clone called without its margin would put the write
            // off to a later task, and whatever others did until then would be filed under its author. A fill
            // waits for the margin to load, a clone only to own it, and each hop below asks for the same.
            val margin = name == "fill" || name == "clone"
            return if (areas.all { if (margin) it.writable() else it.owned() }) {
                bracket(written, kind, actor, source, rethrow = true) { original.run(context) }
            } else {
                val hopped = { bracket(written, kind, actor, source) { original.run(context) } }
                if (name == "fill") areas.first().onLoaded { hopped() } else areas.first().onRegion { hopped() }
                Command.SINGLE_SUCCESS
            }
        }

        private fun bracket(
            areas: List<Area>,
            kind: Writes,
            actor: UUID?,
            source: CommandSourceStack,
            rethrow: Boolean = false,
            run: () -> Int,
        ): Int {
            val before = ConcurrentHashMap<Int, Array<Standing>>()
            // What a clone reads or clears is this region's and changes within the call; its target may be
            // another's, where the clone hops the same way. Both reads take that way too: the first is queued
            // ahead of the clone's own task there, the second right behind it.
            val target = if (kind == Writes.CLONE) areas.last() else null
            fun there(area: Area, task: () -> Unit) = if (area === target) area.onRegion(task) else task()
            areas.forEachIndexed { index, area -> there(area) { before[index] = read(area) } }
            val births = CommandBirths.Area(areas.first(), kind.filled, actor)
            val result = try {
                CommandBirths.during(births) { run() }
            } catch (failure: CommandSyntaxException) {
                if (rethrow) throw failure
                // Thrown on the region rather than to the dispatcher, so it is reported the way the
                // server reports a failure once it has hopped.
                source.sendFailure(ComponentUtils.fromMessage(failure.rawMessage))
                return 0
            }
            // Moved onto part of its own source, a block is the target's: read in both, it would be filed twice.
            areas.forEachIndexed { index, area ->
                val elsewhere = areas.drop(index + 1)
                there(area) { before[index]?.let { settle(Before(area, it, elsewhere), kind, actor) } }
            }
            return result
        }
    }

    // An optional argument the command did not give, or one the parser would have refused.
    private inline fun <T> argumentOrNull(read: () -> T): T? = try {
        read()
    } catch (_: CommandSyntaxException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun areasOf(name: String, context: CommandContext<CommandSourceStack>): List<Area>? {
        val level = context.source.level
        return when (name) {
            "setblock" -> BlockPosArgument.getBlockPos(context, "pos").let { listOf(Area.of(level, it, it)) }
            "fill" -> listOf(Area.of(level, BlockPosArgument.getBlockPos(context, "from"), BlockPosArgument.getBlockPos(context, "to")))
            "clone" -> cloneAreas(context)
            "place" -> placeAreas(context)
            else -> null
        }
    }

    // The area read and the area written; a dimension not named is where the command runs.
    private fun cloneAreas(context: CommandContext<CommandSourceStack>): List<Area> {
        val level = context.source.level
        val from = argumentOrNull { DimensionArgument.getDimension(context, "sourceDimension") } ?: level
        val to = argumentOrNull { DimensionArgument.getDimension(context, "targetDimension") } ?: level
        val begin = BlockPosArgument.getBlockPos(context, "begin")
        val end = BlockPosArgument.getBlockPos(context, "end")
        val copied = Area.of(from, begin, end)
        val destination = BlockPosArgument.getBlockPos(context, "destination")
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
        val at = argumentOrNull { BlockPosArgument.getBlockPos(context, if (what == "jigsaw") "position" else "pos") }
            ?: BlockPos.containing(context.source.position)
        val reach = when (what) {
            "feature" -> PLACE_FEATURE_REACH
            "template" -> PLACE_TEMPLATE_REACH
            else -> PLACE_STRUCTURE_REACH
        }
        return listOf(Area.around(context.source.level, at, reach))
    }

    private fun read(area: Area): Array<Standing> {
        val cursor = BlockPos.MutableBlockPos()
        val out = ArrayList<Standing>(area.volume.toInt())
        area.forEachPosition { x, y, z -> out += standingAt(area.level, cursor.set(x, y, z), codec) }
        return out.toTypedArray()
    }

    // An area as it stood before the command; what lies in [elsewhere] too is settled there.
    private class Before(val area: Area, val stood: Array<Standing>, val elsewhere: List<Area>)

    private fun settle(before: Before, kind: Writes, actor: UUID?) {
        val area = before.area
        val after = read(area)
        val world = area.level.world.uid
        val difference = Difference(world, Cause.BLK_COMMAND, kind.emptied, kind.filled, kind.made, actor, System.currentTimeMillis())
        var index = 0
        area.forEachPosition { x, y, z ->
            if (before.elsewhere.none { it.contains(area.level, x, y, z) }) difference.add(x, y, z, before.stood[index], after[index])
            index++
        }
        if (difference.rows.isEmpty()) return
        logs.get(world)?.submit(difference.rows)
        if (difference.moved) sink(difference.transfers())
        // Here and not off the region thread: a block put down next would have its own item written off instead.
        difference.writeOff(placed, sink)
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
        for (name in BLOCK_COMMANDS) {
            for (label in listOf(name, "minecraft:$name")) {
                val literal = shown.getChild(label) ?: continue
                walk(literal, seen, name)
                executed.getChild(label)?.let { walk(it, seen, name) } ?: missed.add(label)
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
        for (child in node.children) walk(child, seen, name)
    }
}
