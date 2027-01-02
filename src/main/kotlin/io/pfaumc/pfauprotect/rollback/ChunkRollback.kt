package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.CreativeMarks
import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.attribution.blockOf
import io.pfaumc.pfauprotect.capture.block.CrafterCaptureListener
import io.pfaumc.pfauprotect.capture.block.Difference
import io.pfaumc.pfauprotect.capture.block.Standing
import io.pfaumc.pfauprotect.capture.block.contentsOf
import io.pfaumc.pfauprotect.capture.block.disabledIn
import io.pfaumc.pfauprotect.capture.block.lootWaits
import io.pfaumc.pfauprotect.capture.block.ranFrom
import io.pfaumc.pfauprotect.capture.block.refit
import io.pfaumc.pfauprotect.capture.block.shapeKeysOf
import io.pfaumc.pfauprotect.capture.block.standingAt
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.check.emptied
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.PlacedForms
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos.blockToSectionCoord
import net.minecraft.core.Vec3i
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.BlockTags
import net.minecraft.util.ProblemReporter
import net.minecraft.world.Clearable
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.BaseRailBlock
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CarvedPumpkinBlock
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.CopperBulbBlock
import net.minecraft.world.level.block.DiodeBlock
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.FireBlock
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.ObserverBlock
import net.minecraft.world.level.block.ShelfBlock
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.level.material.Fluids
import net.minecraft.world.level.storage.TagValueInput
import net.minecraft.world.phys.AABB
import org.bukkit.Bukkit
import org.bukkit.craftbukkit.block.data.CraftBlockData
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Level
import kotlin.math.floor
import kotlin.math.sign

// How far before a restored row a creative mark still counts as the restored block's.
// ponytail: a fixed slack; a clock stepped back further than this between a mark and its row escapes it.
private const val MARK_SLACK_MILLIS = 2_000L

/**
 * The moments a creative mark of the block [back] changed is looked for in. Past the row by a millisecond unless a
 * rollback wrote it: a rollback opens its own marks a millisecond after its rows so undoing it does not see them,
 * and a row filed after it can be clamped to its time while the block it changed carried that mark.
 */
internal fun markSpan(back: Step) = back.timestamp - MARK_SLACK_MILLIS..back.timestamp + if (back.by == By.ROLLBACK) 0 else 1

// The flags vanilla `/fill` places with: the client is told, and a container taken away takes what it
// held with it instead of spilling it on the ground. The neighbours are told once everything is in.
private const val SHAPE_FLAGS = Block.UPDATE_CLIENTS or Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS

// And the shape each row names is the shape put back, not one worked out anew from the neighbours: a
// rollback restores the shape the builder left. Nor does it look around before all of it is back: lava beside water
// not taken yet is obsidian again, and a charge beside a lit torch goes off. [ChunkRollback.tell] has it look then.
private const val PLACE_FLAGS = SHAPE_FLAGS or Block.UPDATE_KNOWN_SHAPE or Block.UPDATE_SKIP_ON_PLACE

private const val DOUSE_REACH = 2

// How long the signals a rollback let in again take to reach a lamp. ponytail: a second; a longer row of repeaters is late.
private const val SIGNAL_TICKS = 20L

// How far above and below the plan's positions running liquid is looked for once the rollback is done: a
// cast's lava falls from the roofs to the street.
private const val DRAIN_SPAN = 40

// A running liquid bigger than this is a river someone feeds, not what is left of a griefer's bucket.
private const val FLOW_LIMIT = 8192

/**
 * One chunk of a rollback, on the thread of the region that owns it. Nothing here touches the ledger: the plan was
 * read before, and the rows go to the writers' queues.
 */
class ChunkRollback(
    private val plugin: Plugin,
    private val codec: ItemFormCodec,
    private val logs: BlockLogs,
    private val placed: PlacedForms,
    private val sink: (List<Transfer>) -> Unit,
    private val entities: EntityRollback,
) {
    // `planned` is every position of the run no chunk has put back yet.
    fun run(level: ServerLevel, chunk: ChunkPlan, actor: UUID?, apply: Boolean, planned: Set<WorldBlock> = emptySet()): Tally {
        val pass = if (apply) Repair(level, chunk, actor, planned) else Preview(level, chunk, actor, planned)
        pass.run()
        return pass.tally
    }

    /**
     * Once every chunk is done, the running liquid in the chunk that no source feeds any more: a chunk put back
     * first is flowed into again from a neighbour's sources not yet taken. A flow a source still feeds is left
     * to the game. What a late signal would turn over is noted here as well, ahead of the first [tell].
     */
    fun drainLeft(level: ServerLevel, chunk: ChunkPlan) {
        if (chunk.positions.isEmpty()) return
        val low = maxOf(level.minY, chunk.positions.minOf { it.at.y } - DRAIN_SPAN)
        val high = minOf(level.maxY, chunk.positions.maxOf { it.at.y } + DRAIN_SPAN)
        val seen = HashSet<BlockPos>()
        val orphaned = LinkedHashMap<BlockPos, BlockState>()
        val columns = ChunkPos(chunk.chunkX, chunk.chunkZ)
        for (x in columns.minBlockX..columns.maxBlockX) for (z in columns.minBlockZ..columns.maxBlockZ) {
            for (y in low..high) {
                val pos = BlockPos(x, y, z)
                if (pos in seen || !running(level.getBlockState(pos))) continue
                val flow = flowFrom(pos, seen) { if (owned(level, it)) level.getBlockState(it) else null }
                if (!flow.fed) orphaned.putAll(flow.blocks)
            }
        }
        for ((pos, was) in orphaned) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
            chunk.changed.putIfAbsent(pos, was)
        }
        chunk.noteHeld { if (owned(level, it)) level.getBlockState(it) else null }
    }

    /**
     * The world told of what the rollback changed in the chunk, once every chunk is done: told before, a piston's head
     * takes the base not yet put back, and a bed's half the other one. [changed] is every position the run changed in
     * this world. What the neighbours do now is theirs, and the capture files it.
     */
    fun tell(level: ServerLevel, chunk: ChunkPlan, changed: Set<BlockPos>) {
        val told = chunk.changed.filterKeys { owned(level, it) }
        val ours = told.keys
        for (pos in ours) settle(level, pos)
        reshapeAround(level, ours, changed)
        settleLeaves(level, ours)
        quietObservers(level, ours)
        for ((pos, was) in told) level.updateNeighboursOnBlockSet(pos, was)
        if (chunk.held.isEmpty()) return
        rearm(level, chunk.held)
        plugin.server.regionScheduler
            .runDelayed(plugin, level.world, chunk.chunkX, chunk.chunkZ, { standAsHeld(level, chunk.held) }, SIGNAL_TICKS)
    }

    // One held by a signal that is still on its way is told of none and lets go, to fire when it comes: held on until then.
    private fun rearm(level: ServerLevel, held: Map<BlockPos, BlockState>) {
        val trigger = BlockStateProperties.TRIGGERED
        for ((pos, put) in held) {
            if (!owned(level, pos) || put.getValueOrElse(trigger, false) != true) continue
            val now = level.getBlockState(pos)
            if (now.block === put.block && !now.getValue(trigger)) level.setBlock(pos, now.setValue(trigger, true), PLACE_FLAGS)
        }
    }

    // A copper bulb turns over each time a signal comes, and the one it had comes anew once the wires before it are back,
    // to one that stood through the griefing too. A repeater may have read its input before its lock was on again.
    private fun standAsHeld(level: ServerLevel, held: Map<BlockPos, BlockState>) {
        for ((pos, put) in held.filterKeys { owned(level, it) }) {
            val now = level.getBlockState(pos)
            val kept = when {
                now.block !== put.block -> null
                now.block is CopperBulbBlock -> CopperBulbBlock.LIT
                now.getValueOrElse(BlockStateProperties.LOCKED, false) == true -> BlockStateProperties.POWERED
                // Lets go now where no signal came.
                else -> null.also { level.neighborChanged(pos, now.block, null) }
            }
            if (kept != null && now.getValue(kept) != put.getValue(kept)) {
                level.setBlockAndUpdate(pos, now.setValue(kept, put.getValue(kept)))
                quietObservers(level, setOf(pos))
            }
        }
    }

    /** The chunk's plan against what stands there now. */
    private abstract inner class Pass(
        protected val level: ServerLevel,
        protected val chunk: ChunkPlan,
        protected val actor: UUID?,
        private val planned: Set<WorldBlock>,
    ) {
        val tally = Tally()
        protected val world = level.world.uid
        protected val positions = chunk.positions
        protected val spots = positions.map { BlockPos(it.at.x, it.at.y, it.at.z) }
        protected val before = spots.map { standingAt(level, it, codec) }
        protected val states = before.map { it.state.asBlockData().asString }
        private val wanted = positions.mapIndexed { i, plan ->
            decide(states[i], before[i].payload, { slotsOf(level.getBlockEntity(spots[i])) != null }, plan, before[i].contents)
        }

        // A crafter's slots that go off, or are off and stay so: nothing that lay elsewhere goes into them.
        protected val shut = wanted.mapIndexed { i, decision ->
            val standing = level.getBlockEntity(spots[i]) as? CrafterBlockEntity
            (decision.setting?.disabled ?: standing?.let(::disabledIn)).orEmpty().toSet()
        }
        protected val decisions = wanted.mapIndexed { i, decision -> decision.without(heldIn(i, decision), before[i].payload) }

        abstract fun run()

        protected fun changes(i: Int): Boolean = tally.count(positions[i], decisions[i])

        // Gone with an earlier rollback, or broken by whoever set it up, it is as gone as one taken away here. One that
        // would not go back is to: what it held is left for the next rollback, and with whoever has it.
        protected fun asFirst(i: Int): Boolean = positions[i].steps.isNotEmpty() && !decisions[i].settled.conflict

        protected fun countChanged(i: Int) {
            val (plan, decision) = positions[i] to decisions[i]
            tally.countChanged(plan, decision)
            val held = before[i].contents
            val same = decision.state?.let(::blockOf) == blockOf(states[i])
            if (same && held != null && !plan.unrolls(decision.settled.back?.payloadBefore, held)) tally.kept += plan.at
        }

        protected fun restored(plan: PositionPlan) {
            tally.restored += plan.at
            tally.breaks += plan.gone.breaks
        }

        // The halves of a chest go back as a pair, in the preview as in the world.
        // A partner another chunk of the plan is still to put back is that chunk's to pair.
        protected fun pairable(pos: BlockPos): Boolean {
            val ours = blockToSectionCoord(pos.x) == chunk.chunkX && blockToSectionCoord(pos.z) == chunk.chunkZ
            return owned(level, pos) && (ours || WorldBlock(world, pos.x, pos.y, pos.z) !in planned)
        }

        protected fun undoEntities(apply: Boolean) {
            entities.run(level, positions.flatMap { it.entities }, actor, apply, tally)
            for (plan in positions) if (plan.at in tally.restored) plan.gone.dropped.mapTo(tally.piles) { Fell(it, plan.at) }
        }

        protected fun move(refill: Refill, slots: Slots): Int {
            val template = refill.made?.stack ?: codec.decode(refill.form, 1, refill.damage)
            return putBack(slots, refill.at.slot, template, refill.qty) { codec.encode(it).form.contentEquals(refill.form) }
        }

        // The slots to go off in the crafter standing there which the items, once back, leave something in.
        private fun heldIn(i: Int, decision: Decision): Set<Int> {
            val off = decision.setting?.disabled.orEmpty()
            if (off.isEmpty() || level.getBlockEntity(spots[i]) !is CrafterBlockEntity) return emptySet()
            val items = contentsAfter(i, decision, shown = null, HashMap())?.items.orEmpty()
            return off.filterTo(HashSet()) { items.getOrNull(it)?.isEmpty == false }
        }

        /**
         * What a container will hold once the rollback is through, for the preview and to tell which slots cannot go off: what
         * it holds now, or nothing where the block goes back anew, and then the slot postings given back, on a copy that no
         * world knows. [shown] is the block the preview draws there, a chest's half paired. [moved] is told how much of each got
         * there, below zero out of there: what there is no room for is asked of nobody, and what is not there any more is no
         * payment.
         */
        protected fun contentsAfter(i: Int, decision: Decision, shown: BlockState?, moved: MutableMap<Refill, Int>): Contents? {
            val (pos, plan) = spots[i] to positions[i]
            val target = decision.state
            val standing = level.getBlockState(pos)
            val state = target?.let { (Bukkit.createBlockData(it) as CraftBlockData).state } ?: standing
            val copy = slotsOf((state.block as? EntityBlock)?.newBlockEntity(pos, state), shut[i]) ?: return null
            // Loot nobody has rolled yet stays so: a preview changes nothing.
            val now = slotsOf(level.getBlockEntity(pos)?.takeUnless(::lootWaits))
            val tag = decision.settled.back?.payloadBefore
            val kept = standing.block == state.block
            // A chest that goes back with its loot not rolled yet has nothing in it, and what came and went since is not
            // given back.
            val changed = decision.reshaped || decision.retagged
            val unrolled = changed && plan.unrolls(tag, if (kept) contentsOf(level.getBlockEntity(pos), codec) else null)
            if (now != null && kept && !unrolled) for (slot in 0 until minOf(now.size, copy.size)) copy.set(slot, now.get(slot).copy())
            if (!unrolled) for (refill in plan.refills) moved[refill] = move(refill, copy) * refill.qty.sign
            return Contents((shown ?: state).asBlockData(), (0 until copy.size).map { CraftItemStack.asBukkitCopy(copy.get(it)) })
        }
    }

    private inner class Preview(level: ServerLevel, chunk: ChunkPlan, actor: UUID?, planned: Set<WorldBlock>) :
        Pass(level, chunk, actor, planned) {
        override fun run() {
            positions.forEachIndexed { i, plan ->
                val state = decisions[i].state
                if (!changes(i)) return@forEachIndexed
                countChanged(i)
                if (state == null) return@forEachIndexed
                if (!emptied(state)) restored(plan)
                tally.ghosts += Ghost(plan.at.copy(world = world), Bukkit.createBlockData(state))
            }
            val shown = pairGhosts()
            positions.forEachIndexed { i, plan ->
                tally.slots += plan.refills.size
                val held = Held(before[i].contents)
                if (plan.refills.isEmpty()) return@forEachIndexed
                val moved = HashMap<Refill, Int>()
                val contents = contentsAfter(i, decisions[i], shown[spots[i]], moved)
                if (contents != null) tally.contents[plan.at.copy(world = world)] = contents
                // Nothing goes back where somebody else's block stands now, and nobody is asked for it.
                val changes = decisions[i].reshaped || decisions[i].retagged
                if (contents == null && !changes && !asFirst(i)) return@forEachIndexed
                for (refill in plan.refills) {
                    val n = moved[refill] ?: held.movedOf(refill)
                    if (n != 0) tally.follow(refill, n)
                }
            }
            undoEntities(apply = false)
        }

        // The blocks the preview draws, by position.
        private fun pairGhosts(): Map<BlockPos, BlockState> {
            val shown = HashMap<BlockPos, BlockState>()
            for (ghost in tally.ghosts) shown[BlockPos(ghost.at.x, ghost.at.y, ghost.at.z)] = (ghost.data as CraftBlockData).state
            val fixes = pairChests(shown.keys.toList(), { shown[it] ?: level.getBlockState(it) }, ::pairable)
            if (fixes.isNotEmpty()) {
                tally.ghosts.removeAll { BlockPos(it.at.x, it.at.y, it.at.z) in fixes }
                for ((pos, state) in fixes) tally.ghosts += Ghost(WorldBlock(world, pos.x, pos.y, pos.z), state.asBlockData())
            }
            return shown + fixes
        }
    }

    private inner class Repair(level: ServerLevel, chunk: ChunkPlan, actor: UUID?, planned: Set<WorldBlock>) :
        Pass(level, chunk, actor, planned) {
        private val touched = BooleanArray(positions.size)
        private val failed = BooleanArray(positions.size)
        private val givenBack = GivenBack()

        private val restocks = Restocks()

        /** Each step stands on the one before it: what is put back or filed too early sets off the rest. */
        override fun run() {
            CrafterCaptureListener.told { it.level === level && it.blockPos in spots }
            drain()
            // One moment for the marks moved and the rows written, so undoing this rollback reads the marks as they stood.
            // Not before the newest row the base holds, or the base would file the rows later than the marks moved, and
            // undoing this rollback would see its own marks. ponytail: a row filed between this and the rollback's
            // own still pushes them apart.
            val stamp = maxOf(System.currentTimeMillis(), (logs.get(world)?.newestTimestamp ?: 0L) + 1)
            tally.stamp = stamp
            var paired = emptyList<Pair<BlockPos, Standing>>()
            var doused = emptyList<Pair<BlockPos, Standing>>()
            try {
                for (i in positions.indices) if (changes(i)) change(i, positions[i], stamp)
                // A half that stays may be the partner of one another chunk has just put back.
                paired = pairHalves(spots)
                lift(level, spots.filterIndexed { i, _ -> touched[i] })
                doused = douse(level, spots, codec)
                for ((pos, was) in doused) chunk.changed.putIfAbsent(pos, was.state)
                // Ahead of the items as well: a slot that goes on again takes them as any other.
                putSettings()
                refill()
                putSettings()
                // After the blocks, so a frame comes back to a wall that is there again.
                undoEntities(apply = true)
            } finally {
                // Whatever went wrong on the way, the blocks have changed.
                val difference = differenceOf(stamp, paired, doused)
                val apart = givenBack.apart(difference)
                // The dispensers' last, so that undoing this takes their items out before anything goes in.
                val moves = listOf(givenBackRows(difference, givenBack, actor), restocks.rows(stamp, actor)) + apart
                file(difference, moves, logs.get(world), placed, sink)
            }
        }

        // After the items: a book put back on its lectern opens at the first page, and what goes into a crafter's slot or is
        // still to be taken out of it keeps it on.
        private fun putSettings() = decisions.forEachIndexed { i, decision ->
            val entity = level.getBlockEntity(spots[i])
            if (touched[i]) decision.setting?.putOn(entity, level.registryAccess())
            if (entity is CrafterBlockEntity) CrafterCaptureListener.seen(entity)
        }

        // What a source being taken away had run into goes with it, before anything is put back, and so does a
        // flow the players' rows stand in: lava left running sets fire to the house the rollback puts back.
        private fun drain() {
            val drained = positions.indices.flatMap { i ->
                val was = before[i].state
                val target = decisions[i].target
                val source = was.block is LiquidBlock && was.fluidState.isSource
                when {
                    running(was) && positions[i].steps.isNotEmpty() -> listOf(spots[i] to was)
                    source && target != null && target != states[i] -> ranFrom(spots[i], level::getBlockState) { owned(level, it) }
                    else -> emptyList()
                }
            }
            for ((pos, was) in drained) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
                chunk.changed.putIfAbsent(pos, was)
            }
        }

        // One block that will not go back is counted and logged, and costs the rest of the chunk nothing.
        @Suppress("TooGenericExceptionCaught")
        private fun change(i: Int, plan: PositionPlan, stamp: Long) {
            val back = decisions[i].settled.back
            val state = decisions[i].state
            // A block back where one stands again is what lets the drops of its break be taken back.
            val returnsBlock = state != null && !emptied(state)
            try {
                put(i, state, back?.payloadBefore?.takeUnless { decisions[i].settingOnly }, plan)
                if (state != null) moveMark(plan.at, back?.takeIf { returnsBlock }, stamp)
            } catch (failure: Exception) {
                failed[i] = true
                tally.failed++
                plugin.logger.log(Level.WARNING, "a rollback could not put back the block at ${spots[i]}", failure)
                // The block may be there by then, with only its tag or its mark not.
                if (level.getBlockState(spots[i]) == before[i].state) return
            }
            touched[i] = true
            countChanged(i)
            chunk.changed.putIfAbsent(spots[i], before[i].state)
            if (returnsBlock) restored(plan)
        }

        private fun put(i: Int, state: String?, payload: ByteArray?, plan: PositionPlan) {
            val pos = spots[i]
            val next = state?.let { (Bukkit.createBlockData(it) as CraftBlockData).state }
            val held = level.getBlockEntity(pos)
                ?.takeIf { next == null || level.getBlockState(pos).block == next.block }
                ?.let { leftIn(it, payload, plan, before[i].contents) }
            if (next != null) level.setBlock(pos, next, PLACE_FLAGS)
            val entity = level.getBlockEntity(pos) ?: return
            val tag = payload?.let(::nbtOf)
            if (tag != null && loads(entity, tag, replaced = next != null)) {
                entity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag))
                // The tag still holds what the block held when the row was written, and the slot postings give
                // that back; loading it as well would hand everything out twice. With its loot not rolled yet it held nothing,
                // and clearing a pot would roll it and throw it away.
                if (!lootWaits(entity)) (entity as? Clearable)?.clearContent()
                if (held != null) {
                    refit(entity, held, rolls = plan.wiped && !plan.stayed) { level.paperConfig().lootables.autoReplenish }
                }
                entity.setChanged()
                level.chunkSource.blockChanged(pos)
            }
            // A shelf's logged state shows the books it held, but only the slot postings put books back, each
            // marking its own slot. A slot no posting refills would show a book that is not there, can't be taken
            // and drops nothing, and taking from an empty slot never clears the mark.
            if (entity is ChiseledBookShelfBlockEntity) {
                val shown = level.getBlockState(pos)
                val filled = shelfState(shown, entity)
                if (filled != shown) level.setBlock(pos, filled, PLACE_FLAGS)
            }
        }

        // A block the rollback changes loses its mark; one it puts back comes back marked when the position
        // was marked at any moment of the span that ends with the row whose state it restores (`back`;
        // null when no block is). A span, not the millisecond before: a mark and its row can
        // share a millisecond or sit a little apart, and a stored row's time may be clamped later than its
        // clock. Erring this way can only leave a survival block put back marked, never a creative one bare.
        private fun moveMark(at: WorldBlock, back: Step?, stamp: Long) {
            val block = level.world.getBlockAt(at.x, at.y, at.z)
            val wasMarked = back != null && markSpan(back).let { CreativeMarks.markedDuring(block, it.first, it.last) }
            CreativeMarks.unmark(block, stamp)
            // A millisecond after its rows: undoing this rollback asks up to their time and must not see it.
            if (wasMarked) CreativeMarks.mark(block, stamp + 1)
        }

        private fun pairHalves(put: List<BlockPos>): List<Pair<BlockPos, Standing>> =
            pairChests(put, level::getBlockState, ::pairable).map { (pos, state) ->
                val was = standingAt(level, pos, codec)
                level.setBlock(pos, state, PLACE_FLAGS)
                chunk.changed.putIfAbsent(pos, was.state)
                pos to was
            }

        // After the blocks, so a chest that came back is there to take its contents.
        private fun refill() = positions.forEachIndexed { i, plan ->
            val removed = if (touched[i] || asFirst(i) && !failed[i]) Held(before[i].contents) else null
            for (refill in plan.refills) {
                tally.slots++
                // Put back with its loot not rolled yet, a chest had nothing else in it: what came and went since is only
                // taken back from whoever has it.
                val container = slotsOf(level.getBlockEntity(spots[i])?.takeUnless { touched[i] && lootWaits(it) }, shut[i])
                tally.giveBack(refill, container, removed, givenBack) { slots ->
                    move(refill, slots).also { if (it > 0) restocks.moved(refill) }
                }
            }
        }

        private fun differenceOf(stamp: Long, paired: List<Pair<BlockPos, Standing>>, doused: List<Pair<BlockPos, Standing>>): Difference {
            val difference = rollbackDifference(world, actor, stamp)
            // A position of the plan that was only doused or paired is one row, written here with the rest of the plan.
            val beside = (paired + doused).mapTo(HashSet()) { it.first }
            positions.forEachIndexed { i, plan ->
                val turned = decisions[i].settingOnly
                val now = standingAt(level, spots[i], codec)
                difference.add(
                    spots[i],
                    if (turned) before[i].bySetting() else before[i],
                    if (turned) now.bySetting() else now,
                    blockRow = touched[i] || spots[i] in beside,
                )
            }
            // A partner outside the plan made the other half again: a row of its own, like a fire put out beside it.
            val besides = LinkedHashMap<BlockPos, Standing>()
            val ours = spots.toHashSet()
            for ((pos, was) in paired + doused) if (pos !in ours) besides.putIfAbsent(pos, was)
            for ((pos, was) in besides) difference.add(pos, was, standingAt(level, pos, codec), blockRow = true)
            return difference
        }
    }
}

// And loaded: a region owns more than that, a wire or a river leads far, and a read there would load the chunk on this thread.
private fun owned(level: ServerLevel, pos: BlockPos): Boolean {
    val (x, z) = blockToSectionCoord(pos.x) to blockToSectionCoord(pos.z)
    return Bukkit.isOwnedByCurrentRegion(level.world, x, z) && level.world.isChunkLoaded(x, z)
}

private fun running(state: BlockState) = state.block is LiquidBlock && !state.fluidState.isSource

// Running liquid that is joined together, and whether a source of it touches any of it.
internal class Flow(val blocks: Map<BlockPos, BlockState>, val fed: Boolean)

/**
 * The running liquid joined to [start], with [stateAt] null where another region holds the block: a source may stand
 * there. That is taken as fed, and so is a flow too big to walk, and one reaching what an earlier walk left in [seen]:
 * a walk that went to its end left nothing of its flow to meet again.
 */
internal fun flowFrom(start: BlockPos, seen: MutableSet<BlockPos>, stateAt: (BlockPos) -> BlockState?): Flow {
    val first = checkNotNull(stateAt(start))
    val flow = linkedMapOf(start to first)
    val queue = ArrayDeque(listOf(start))
    seen += start
    var fed = false
    while (queue.isNotEmpty() && flow.size <= FLOW_LIMIT) {
        val at = queue.removeFirst()
        for (near in Direction.entries.map(at::relative)) {
            val state = stateAt(near) ?: return Flow(flow, fed = true)
            if (near in flow || !state.fluidState.`is`(first.fluidState.type)) continue
            if (!running(state)) {
                fed = fed || state.fluidState.isSource
            } else if (seen.add(near)) {
                flow[near] = state
                queue += near
            } else {
                fed = true
            }
        }
    }
    return Flow(flow, fed || queue.isNotEmpty())
}

/**
 * Fire within [DOUSE_REACH] of every plan position, put out once the blocks are in, or it burns them
 * again. What stood there, by position.
 */
private fun douse(level: ServerLevel, back: List<BlockPos>, codec: ItemFormCodec): List<Pair<BlockPos, Standing>> {
    val out = LinkedHashMap<BlockPos, Standing>()
    val reach = Vec3i(DOUSE_REACH, DOUSE_REACH, DOUSE_REACH)
    for (spot in back) for (pos in BlockPos.betweenClosed(spot.subtract(reach), spot.offset(reach))) {
        if (pos in out || !owned(level, pos) || !strayFire(level.getBlockState(pos), level.getBlockState(pos.below()))) continue
        val at = pos.immutable()
        out[at] = standingAt(level, at, codec)
        level.setBlock(at, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
    }
    return out.toList()
}

private val HEARTHS = listOf(BlockTags.INFINIBURN_OVERWORLD, BlockTags.INFINIBURN_NETHER, BlockTags.INFINIBURN_END)

// Fire on an infiniburn block is somebody's hearth and stays, and so does soul fire, which never spreads.
internal fun strayFire(state: BlockState, below: BlockState): Boolean = state.block is FireBlock && HEARTHS.none(below::`is`)

// What a block set by hand does the moment it is there: sand and water start their clocks, a wire counts its power. But a
// rail would work its shape out anew and bend the ones beside it, and a pumpkin on a statue's shoulders would walk off
// with it. A rail, a shelf and a repeater ask for the signal of a lever that stood there all along only when told of a
// change; a shelf let settle before that would part the ones beside it. Water in a block runs on at the block's own update.
private fun settle(level: ServerLevel, pos: BlockPos) {
    val state = level.getBlockState(pos)
    val block = state.block
    val asks = block is BaseRailBlock || block is ShelfBlock
    if (!asks && block !is CarvedPumpkinBlock) state.onPlace(level, pos, Blocks.AIR.defaultBlockState(), false)
    if (asks || block is DiodeBlock) level.neighborChanged(pos, block, null)
    val fluid = state.fluidState.type
    if (fluid !== Fluids.EMPTY && block !is LiquidBlock) level.scheduleTick(pos, fluid, fluid.getTickDelay(level))
}

/**
 * The neighbours outside the plan told of what came back beside them, the way the game tells them of any
 * block set: leaves count their way to a log again. One that takes its shape from what is beside it is
 * left as it stands, since what a griefer made of it is a row of its own and in the plan: worked out
 * again it would lose a shape no rule of the game gives, which a builder's tool put there. So is what the
 * rollback [changed] itself, in whatever chunk. But a chest's half whose other half never came, its chunk skipped by a
 * /pp cancel, stands alone. Before the observers are quietened, which this would set off.
 */
private fun reshapeAround(level: ServerLevel, put: Set<BlockPos>, changed: Set<BlockPos>) {
    fun shapedByNeighbours(state: BlockState) = shapeKeysOf(blockNameOf(state.asBlockData().asString)).isNotEmpty()
    for (pos in put) {
        val state = level.getBlockState(pos)
        for (face in Direction.entries) {
            val near = pos.relative(face)
            if (near in changed || !owned(level, near) || shapedByNeighbours(level.getBlockState(near))) continue
            level.neighborShapeChanged(face.opposite, near, pos, state, SHAPE_FLAGS, Block.UPDATE_LIMIT - 1)
        }
        if (state.block is ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            val other = ChestBlock.getConnectedBlockPos(pos, state)
            if (!owned(level, other)) continue
            val face = ChestBlock.getConnectedDirection(state)
            level.neighborShapeChanged(face, pos, other, level.getBlockState(other), SHAPE_FLAGS, Block.UPDATE_LIMIT - 1)
        }
    }
}

/**
 * A player standing where a wall came back is inside it and chokes: lifted to the first space above
 * that holds them. Only players of this region; a mob in a restored wall is pushed out by the world.
 */
private fun lift(level: ServerLevel, put: List<BlockPos>) {
    if (put.isEmpty()) return
    // The players standing over this chunk's positions, found in its own sections: the world's list of
    // players is every region's.
    val around = AABB(put.first()).let { first -> put.fold(first) { box, pos -> box.minmax(AABB(pos)) } }.inflate(1.0)
    for (player in level.getEntitiesOfClass(ServerPlayer::class.java, around)) {
        val box = player.boundingBox
        if (put.none { box.intersects(AABB(it)) } || level.noCollision(player, box)) continue
        var up = 1.0
        while (box.minY + up < level.maxY && !level.noCollision(player, box.move(0.0, up, 0.0))) up++
        val at = player.bukkitEntity.location
        player.bukkitEntity.teleportAsync(at.clone().add(0.0, floor(box.minY + up) - at.y, 0.0))
    }
}

// Leaves put back at distance 1 count their way to a log again: the tick sets the distance and tells the
// leaves beside it, which count on from there.
private fun settleLeaves(level: ServerLevel, put: Set<BlockPos>) {
    for (spot in put) {
        val state = level.getBlockState(spot)
        if (state.block is LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) level.scheduleTick(spot, state.block, 1)
    }
}

// An observer sees the rollback put a block in front of it, or take the griefer's trigger away, and fires:
// the flying machine it is part of, just put back, set off again under the rollback's name.
private fun quietObservers(level: ServerLevel, put: Set<BlockPos>) {
    for (spot in put) for (face in Direction.entries) {
        val at = spot.relative(face)
        if (!owned(level, at)) continue
        val state = level.getBlockState(at)
        if (state.block is ObserverBlock && at.relative(state.getValue(ObserverBlock.FACING)) == spot) {
            level.blockTicks.clearArea(BoundingBox(at))
        }
    }
}
