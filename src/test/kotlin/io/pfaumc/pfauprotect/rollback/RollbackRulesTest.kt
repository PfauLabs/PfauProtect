package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.Marks
import io.pfaumc.pfauprotect.SOURCE_WATER
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.allayFollowing
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.Standing
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.likedOf
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.Restock
import io.pfaumc.pfauprotect.command.EventRef
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.ledgerEntry
import io.pfaumc.pfauprotect.markedDuring
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.world
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.server.network.Filterable
import net.minecraft.world.SimpleContainer
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.WritableBookContent
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.ChiseledBookShelfBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.entity.CampfireBlockEntity
import net.minecraft.world.level.block.entity.LecternBlockEntity
import net.minecraft.world.level.block.entity.SignBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.ChestType
import org.bukkit.util.Vector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import net.minecraft.world.item.ItemStack as NmsItemStack

private const val LAVA = "minecraft:lava[level=0]"

@ExtendWith(Vanilla::class)
class RollbackRulesTest {
    // Rollbacks.kt's statics register a ticket type: run first in a fresh JVM, an unbooted registry breaks every
    // later test of that JVM.
    init {
        ServerRegistries.access
    }

    private val diamond = byteArrayOf(9)

    private fun step(before: String, after: String) = Step(before, after, null)

    private fun planOf(vararg steps: Step, origin: String? = null) =
        PositionPlan(WorldBlock(world, 1, 64, 1), steps.toList(), around = Around(origin?.let(::Beginning)))

    private fun counted(standing: String, payload: ByteArray? = null, vararg steps: Step): Pair<Tally, Boolean> {
        val plan = planOf(*steps)
        val tally = Tally()
        val changes = tally.count(plan, decide(standing, payload, { false }, plan))
        return tally to changes
    }

    // Undone once already, the position stands on the row's `before`; a second rollback finds nothing
    // to do there, and that is not a conflict. So for a chain: the plank that burnt and then took the
    // griefer's lava is a plank again. Dirt somebody else put in its place is still somebody else's.
    @Test
    fun `a row already undone is stepped over`() {
        val settled = settle(STONE, listOf(step(STONE, AIR)))
        assertNull(settled.back)
        assertFalse(settled.conflict)
        val chain =
            listOf(step("minecraft:fire[age=13]", "minecraft:lava[level=8]"), step("minecraft:oak_planks", "minecraft:fire[age=13]"))
        val again = settle("minecraft:oak_planks", chain)
        assertNull(again.back)
        assertFalse(again.conflict)
        assertTrue(settle(DIRT, chain).conflict)
    }

    // Bob built on the hole Alice left. Rolling Alice back must not tear Bob's block out, and undoing her
    // later row stays undone.
    @Test
    fun `a change by something the rollback leaves alone stops the walk where it got to`() {
        val lava = step(DIRT, LAVA)
        val settled = settle(LAVA, listOf(lava, step(STONE, AIR)))
        assertSame(lava, settled.back)
        assertTrue(settled.conflict)
    }

    // A fence joins its new neighbours without a row of its own, and it is still the fence the row put
    // down; so is a door the row opened, whatever else changed on it.
    @Test
    fun `blocks are compared and not whole states`() {
        val fence = step(AIR, "minecraft:oak_fence[east=false,north=false,south=false,waterlogged=false,west=false]")
        assertSame(fence, settle("minecraft:oak_fence[east=true,north=false,south=false,waterlogged=false,west=false]", listOf(fence)).back)
        val opened = step("minecraft:oak_door[open=false,powered=false]", "minecraft:oak_door[open=true,powered=false]")
        assertSame(opened, settle("minecraft:oak_door[open=true,powered=true]", listOf(opened)).back)
    }

    // A plank burnt out and lava ran into the hole: the lava wrote no row and goes when its source does,
    // so the plank goes back. A source standing there is somebody's bucket, and that is a later change.
    @Test
    fun `liquid that ran in is the air it ran into`() {
        val burnt = step("minecraft:oak_planks", AIR)
        val settled = settle("minecraft:lava[level=3]", listOf(burnt))
        assertSame(burnt, settled.back)
        assertFalse(settled.conflict)
        assertTrue(settle(LAVA, listOf(burnt)).conflict)
        // Her water ran in, became a source by itself between two others, and her sponge drank it twice
        // over: the source the walk meets where her row left a flow is the same water.
        val drunk = settle(AIR, listOf(step(SOURCE_WATER, AIR), step(SOURCE_WATER, AIR), step(AIR, "minecraft:water[level=3]")))
        assertEquals(AIR, drunk.back?.before)
        assertFalse(drunk.conflict)
    }

    // The griefer's fire took the plank and went out by itself, which is nobody's row; the plank goes back.
    @Test
    fun `a fire that went out is no later change`() {
        val burnt = step("minecraft:oak_planks", "minecraft:fire[age=3]")
        val settled = settle(AIR, listOf(burnt))
        assertSame(burnt, settled.back)
        assertFalse(settled.conflict)
        // Nor is a fire ever put back: lit again it would burn down what the rollback put back.
        assertTrue(passing("minecraft:soul_fire[age=13]"))
        assertFalse(passing(LAVA))
    }

    // TNT caught a piston mid-stroke and the row says a moving block stood there. Put back without its block
    // entity it is an invisible block nothing breaks or builds into: it goes back as air.
    @Test
    fun `a piston's moving block goes back as air`() {
        val moving = "minecraft:moving_piston[facing=east,type=normal]"
        assertFalse(decide(AIR, null, { false }, planOf(step(moving, AIR))).reshaped)
        // A block in flight into a hole the row left is a later change, not air to build over.
        assertTrue(decide(moving, null, { false }, planOf(step(STONE, AIR))).settled.conflict)
    }

    // Alice put stone into running water before the window and broke it inside. The air the break left is
    // not the running water it was put into: the stone is what the window opens on, and it goes back.
    @Test
    fun `air left by a break is not the running water the block was put into`() {
        val flow = "minecraft:water[level=3]"
        assertEquals(STONE, settle(AIR, listOf(step(STONE, AIR)), flow).back?.before)
        assertNull(settle(AIR, listOf(step(STONE, AIR)), AIR).back)
    }

    // A row this build cannot read may be anybody's change, so no beginning is known past it.
    @Test
    fun `an unreadable row ends the walk back to the origin`() {
        val placed = BlockRow(1, 64, 1, T0, 1, 0, Cause.BLK_PLAYER_PLACE, 0, 1, actor = alice)
        assertEquals(0, originOf(listOf(placed)) { it.actor == alice }?.stateBefore)
        assertNull(originOf(listOf(null, placed)) { it.actor == alice })
    }

    // Undoing a rollback goes back to what that rollback found, not on past it to before the player it
    // undid; a rollback the filter leaves alone is walked past like nature.
    @Test
    fun `a kept rollback row leaves the position without an origin`() {
        val placed = BlockRow(1, 64, 1, T0, 1, 0, Cause.BLK_PLAYER_PLACE, 0, 1, actor = alice)
        val undone = BlockRow(1, 64, 1, T0 + 10, 2, 0, Cause.ROLLBACK, 1, 0, actor = alice)
        assertNull(originOf(listOf(undone, placed)) { true })
        assertEquals(0, originOf(listOf(undone, placed)) { it.cause != Cause.ROLLBACK }?.stateBefore)
    }

    @Test
    fun `a wall joined otherwise than at the origin is not as it was`() {
        val joined = "minecraft:diorite_wall[east=low,north=none,south=none,up=false,waterlogged=false,west=low]"
        val loose = "minecraft:diorite_wall[east=low,north=none,south=none,up=true,waterlogged=false,west=none]"
        val rebuilt = listOf(step(AIR, loose), step(joined, AIR))
        assertEquals(joined, settle(loose, rebuilt, joined).back?.before)
        assertNull(settle(joined, rebuilt, joined).back)
    }

    @Test
    fun `a block only changed within the window and standing as at first is left alone`() {
        val joined = "minecraft:diorite_wall[east=low,north=none,south=none,up=false,waterlogged=false,west=low]"
        val loose = "minecraft:diorite_wall[east=low,north=none,south=none,up=true,waterlogged=false,west=none]"
        assertNull(settle(joined, listOf(step(loose, joined)), joined).back)
        assertEquals(joined, settle(loose, listOf(step(joined, loose)), joined).back?.before)
    }

    @Test
    fun `a block only changed within the window goes back to how the window found it`() {
        val door = { open: Boolean -> "minecraft:oak_door[facing=south,half=lower,hinge=left,open=$open,powered=false]" }
        val lever = { on: Boolean -> "minecraft:lever[face=floor,facing=north,powered=$on]" }
        for ((was, now) in listOf(door(false) to door(true), door(true) to door(false), lever(false) to lever(true))) {
            for (origin in listOf(null, was)) {
                val plan = planOf(step(was, now), origin = origin)
                assertEquals(was, decide(now, null, { false }, plan).target, "$now, first $origin")
                assertFalse(decide(was, null, { false }, plan).reshaped, "$was again, first $origin")
            }
        }
    }

    @Test
    fun `a lever put there anew keeps how it is mounted`() {
        val lever = { on: Boolean -> "minecraft:lever[face=floor,facing=north,powered=$on]" }
        val another = "minecraft:lever[face=wall,facing=east,powered=true]"
        val flipped = step(lever(false), lever(true))
        val put = step(AIR, lever(false))
        val moved = "minecraft:lever[face=wall,facing=east,powered=false]"
        val plans = listOf(planOf(flipped), planOf(flipped, origin = lever(false)), planOf(flipped, origin = moved))
        for (plan in plans + planOf(flipped, put, origin = AIR)) {
            val decision = decide(another, null, { false }, plan)
            assertTrue(decision.settled.conflict)
            assertNull(decision.target)
        }
    }

    // A gate opened from its other side turns round, and one put across the way is another gate.
    @Test
    fun `a gate opened from its other side is shut again`() {
        val gate = { facing: String, open: Boolean -> "minecraft:oak_fence_gate[facing=$facing,in_wall=false,open=$open,powered=false]" }
        val plan = planOf(step(gate("north", false), gate("north", true)))
        assertEquals(gate("north", false), decide(gate("south", true), null, { false }, plan).target)
        assertTrue(decide(gate("east", true), null, { false }, plan).settled.conflict)
    }

    @Test
    fun `a block mounted as at the origin is not another one`() {
        val lever = { facing: String -> "minecraft:lever[face=wall,facing=$facing,powered=false]" }
        val plan = planOf(step(lever("north"), AIR), origin = lever("east"))
        val decision = decide(lever("east"), null, { false }, plan)
        assertFalse(decision.settled.conflict)
        assertNull(decision.target)
        val on = decide(lever("east").replace("=false", "=true"), null, { false }, plan)
        assertFalse(on.settled.conflict, "switched since it was put back")
    }

    // What the block changes in its tag by itself, or another plugin keeps there, is nobody's later edit.
    @Test
    fun `a tag is compared by what was written in it`() {
        fun tag(snbt: String) = bytesOf(TagParser.parseCompoundFully(snbt))
        fun spawner(mob: String, delay: Int) = tag("{Delay:$delay,SpawnPotentials:[],SpawnData:{entity:{id:'$mob'}}}")
        fun sign(line: String, rest: String = "") = tag("{front_text:{messages:[$line,'','',''],color:'black'}$rest}")
        fun decided(state: String, before: ByteArray, after: ByteArray, live: ByteArray, stands: String = state) =
            decide(stands, live, { false }, planOf(Step(state, state, before, payloadAfter = after))).settled

        val cage = "minecraft:spawner"
        val board = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        val pig = spawner("minecraft:pig", 20)
        val cow = spawner("minecraft:cow", 20)
        assertSame(pig, decided(cage, pig, cow, live = spawner("minecraft:cow", 7)).back?.payloadBefore)
        assertTrue(decided(cage, pig, cow, live = spawner("minecraft:bee", 7)).conflict)

        val old = sign("'old'")
        val styled = sign("{text:'new',color:'red'}", ",BukkitValues:{'other:mark':1b}")
        assertSame(old, decided(board, old, sign("'new'"), live = styled).back?.payloadBefore)
        assertTrue(decided(board, old, sign("'new'"), live = sign("'other'")).conflict)
        assertTrue(decided(board, old, sign("'new'"), live = styled, stands = board.replace("=0", "=4")).conflict, "a sign put anew")

        fun trial(mob: String) = tag("{normal_config:{spawn_potentials:[{data:{entity:{id:'$mob'}},weight:1}]},next_mob_spawns_at:7L}")
        val (zombie, husk) = trial("minecraft:zombie") to trial("minecraft:husk")
        assertTrue(decided("minecraft:trial_spawner", zombie, husk, live = trial("minecraft:stray")).conflict)

        // Water poured into the sign after its text was changed: one position, and two steps of the same block.
        val wet = board.replace("=false", "=true")
        fun poured(text: ByteArray, live: ByteArray) =
            decide(wet, live, { false }, planOf(Step(board, wet, text), Step(board, board, old, payloadAfter = sign("'new'"))))
        val undone = poured(sign("'new'"), live = sign("'new'"))
        assertEquals(board, undone.target)
        assertSame(old, undone.settled.back?.payloadBefore)
        val between = sign("'between'")
        val drained = planOf(Step(wet, board, old), origin = board)
        assertNull(decide(board, old, { false }, drained).target, "dry as at first")
        assertTrue(decide(board, sign("'later'"), { false }, drained).settled.conflict, "rewritten since it was drained")
        val rewrittenBack = poured(sign("'new'"), live = old)
        assertEquals(board, rewrittenBack.target, "the text is back already, the water is not")
        assertSame(old, rewrittenBack.settled.back?.payloadBefore)
        val (water, text) = Step(board, wet, sign("'new'")) to Step(board, board, old, payloadAfter = sign("'new'"))
        val earlier = Step(board, board, sign("'bob'"), rollback = true, payloadAfter = old)
        val past = decide(wet, old, { false }, planOf(water, text, earlier))
        assertSame(old, past.settled.back?.payloadBefore, "not past the earlier rollback, to what it undid")
        assertFalse(past.settled.conflict)
        assertEquals(board, past.target)
        val (first, second) = Step(board, board, old, payloadAfter = between) to Step(wet, wet, between, payloadAfter = sign("'new'"))
        assertNull(decide(wet, old, { false }, planOf(second, first)).target, "another's water between her two texts stays")
        assertTrue(poured(sign("'new'"), live = sign("'later'")).let { it.settled.conflict && it.target == null }, "rewritten since")
        val stopped = poured(between, live = between).settled
        assertTrue(stopped.conflict, "rewritten in between")
        assertSame(between, stopped.back?.payloadBefore)
    }

    @Test
    fun `a sign rewritten within the window gets its text back`() {
        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        fun line(text: String) = bytesOf(TagParser.parseCompoundFully("{front_text:{messages:['$text','','',''],color:'black'}}"))
        val (old, new) = line("old") to line("new")
        val plan = planOf(Step(sign, sign, old, payloadAfter = new), origin = sign)
        assertSame(old, decide(sign, new, { false }, plan).settled.back?.payloadBefore)
        assertTrue(decide(sign, new, { false }, plan).retagged)
        assertFalse(decide(sign, old, { false }, plan).retagged)
        val later = decide(sign, line("later"), { false }, plan)
        assertTrue(later.settled.conflict)
        assertNull(later.target)
    }

    // Bob rewrote her sign, and she poured water into it after that: his text is undone, her water is not.
    @Test
    fun `a text put back leaves the water another player poured in since`() {
        val dry = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        val wet = dry.replace("=false", "=true")
        fun line(text: String) = bytesOf(TagParser.parseCompoundFully("{front_text:{messages:['$text','','',''],color:'black'}}"))
        val (old, new) = line("old") to line("new")
        val undone = decide(wet, new, { false }, planOf(Step(dry, dry, old, payloadAfter = new), origin = dry))
        assertFalse(undone.reshaped || undone.settled.conflict)
        assertTrue(undone.retagged)
        assertSame(old, undone.settled.back?.payloadBefore)
    }

    // A trench of running water along x, in stone; the flow is left to the game where a source may feed it.
    @Test
    fun `a flow is dry only where it was walked to its end and met no source`() {
        val runs = Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3)
        fun flow(length: Int, end: BlockState?, seen: MutableSet<BlockPos> = HashSet(), from: Int = 0) =
            flowFrom(BlockPos(from, 64, 0), seen) { pos ->
                when {
                    pos.y != 64 || pos.z != 0 || pos.x < 0 -> Blocks.STONE.defaultBlockState()
                    pos.x < length -> runs
                    pos.x == length -> end
                    else -> Blocks.STONE.defaultBlockState()
                }
            }

        val dry = flow(5, Blocks.STONE.defaultBlockState())
        assertEquals(5 to false, dry.blocks.size to dry.fed)
        assertTrue(flow(5, Blocks.WATER.defaultBlockState()).fed, "a source")
        assertTrue(flow(5, null).fed, "another region")
        assertFalse(flow(5, Blocks.LAVA.defaultBlockState()).fed, "the other liquid")
        val seen = HashSet<BlockPos>()
        assertTrue(flow(10_000, Blocks.STONE.defaultBlockState(), seen).fed, "a river")
        val rest = generateSequence(0) { it + 1 }.first { BlockPos(it, 64, 0) !in seen }
        assertTrue(flow(10_000, Blocks.STONE.defaultBlockState(), seen, rest).fed, "the rest of that river")
    }

    @Test
    fun `fire that burns on by itself is left and the rest put out`() {
        val fire = Blocks.FIRE.defaultBlockState()
        assertTrue(strayFire(fire, Blocks.OAK_PLANKS.defaultBlockState()))
        assertFalse(strayFire(fire, Blocks.NETHERRACK.defaultBlockState()))
        assertFalse(strayFire(Blocks.SOUL_FIRE.defaultBlockState(), Blocks.SOUL_SAND.defaultBlockState()))
    }

    @Test
    fun `the airs are one`() {
        val dug = step(STONE, AIR)
        assertSame(dug, settle("minecraft:cave_air", listOf(dug)).back)
    }

    @Test
    fun `a rollback is refused without a place and a time to undo`() {
        val refusals = mapOf(
            "r:5" to "needs time",
            "t:1h r:5 player:Steve" to "use user:",
            "t:1h" to "needs radius",
            "t:1h r:global" to "give user:",
            "t:1h r:5 amount:>=8" to "amount:",
            "t:1h r:5 rolledback:no" to "rolledback:",
            "t:1h r:5 part:contents" to "part:",
            "t:1h r:5 a:steal" to "action:steal",
            EventRef(1, 0, 64, 0, T0).toString() to null,
            "t:1h r:5" to null,
            "t:1h r:global u:Steve" to null,
            "t:1h a:-inventory" to "give user:",
            "t:1h r:5 u:Steve a:-inventory" to "no radius:",
            "t:1h u:Steve a:-inventory,block" to "no radius:",
            "t:1h u:Steve a:-inventory" to null,
            "t:1h r:global u:Steve a:item" to null,
        )
        for ((query, refusal) in refusals) {
            val said = refusalOf(parseLookupQuery(query))?.en
            if (refusal == null) assertNull(said, "$query") else assertTrue(said?.contains(refusal) == true, "$query -> $said")
        }
    }

    // A posting given back is filed against the rows that carry it, so the next rollback skips it. With no
    // slot moving to carry it, a bare mark has to, or it is given back a second time.
    @Test
    fun `postings given back ride on what moved or else on a bare mark`() {
        val given = listOf(PostingRef(7, 0), PostingRef(7, 1))
        val back = GivenBack().apply {
            postings += given
            marker = diamond
        }
        val chest = Blocks.CHEST.defaultBlockState()
        fun difference() = rollbackDifference(world, alice, T0)

        val nothing = difference().apply { add(1, 64, 1, Standing(chest, null, listOf(null)), Standing(chest, null, listOf(null))) }
        val mark = givenBackRows(nothing, back, alice).single()
        assertTrue(mark.from == Void && mark.to == Void && mark.cause == Cause.ROLLBACK, "${mark.from} -> ${mark.to}")
        assertEquals(given, mark.reverts)
        assertTrue(givenBackRows(nothing, GivenBack(), alice).isEmpty())

        val stack = ItemKey(diamond, null) to 7
        val filled = difference().apply { add(1, 64, 1, Standing(chest, null, listOf(null)), Standing(chest, null, listOf(stack))) }
        val rows = givenBackRows(filled, back, alice)
        assertEquals(listOf(Container(world, 1, 64, 1, 0)), rows.map { it.to })
        assertTrue(rows.all { it.cause == Cause.ROLLBACK && it.from == Void && it.qty == 7 }, "$rows")
        assertEquals(given, rows.flatMap { it.reverts })

        val stone = Standing(Blocks.STONE.defaultBlockState(), null, null)
        val air = Standing(Blocks.AIR.defaultBlockState(), null, null)
        val dug = difference().apply { add(1, 64, 2, stone, air) }
        assertEquals(listOf(Cause.ROLLBACK), dug.rows.map { it.cause })
        assertEquals(listOf(WorldBlock(world, 1, 64, 2)), dug.replaced)
        val over = difference().apply { add(1, 64, 2, air, stone) }
        assertEquals(emptyList<WorldBlock>() to listOf(WorldBlock(world, 1, 64, 2)), over.replaced to over.overAir)
        val wet = difference().apply { add(1, 64, 2, air, Standing(Blocks.WATER.defaultBlockState(), null, null)) }
        assertEquals(1, wet.replaced.size, "another block may be put down into it at once")
    }

    // A stolen stack goes back into the slot it left; when somebody has filled that slot since, it goes
    // wherever else in the same chest it fits, and what fits nowhere is said rather than lost quietly.
    // Out of the chest, back in with less in it and out again, all within the window.
    @Test
    fun `a box given back twice fills its rows once`() {
        val chest = Container(world, 1, 64, 1, 0)
        val inside = Nested(UUID.randomUUID(), 0)
        fun refill(qty: Int, held: Int) = Refill(
            ledgerEntry(chest, PlayerInv(alice, 0)).copy(qty = -qty), diamond,
            Made(NmsItemStack(Items.SHULKER_BOX), listOf(Restock(inside, diamond, null, held))),
        )
        val (last, back, first) = Triple(refill(1, 3), refill(-1, 0), refill(1, 5))
        fun rows(vararg given: Refill) = Restocks().apply { given.forEach(::moved) }.rows(0, alice).map { it.to to it.qty }
        assertEquals(listOf(inside to 5), rows(last, back, first))
        assertEquals(emptyList<Any>(), rows(last, back))
    }

    @Test
    fun `a slot posting goes back into its own slot first and then wherever it fits`() {
        val chest = ContainerSlots(SimpleContainer(3))
        val diamonds = NmsItemStack(Items.DIAMOND)
        chest.set(1, NmsItemStack(Items.DIRT, 64))

        assertEquals(10, putBack(chest, 0, diamonds, 10) { false })
        assertEquals(10, chest.get(0).count)
        assertEquals(64, putBack(chest, 1, diamonds, 64) { false })
        assertEquals(64, chest.get(0).count, "topped up where the same item already lay")
        assertEquals(10, chest.get(2).count, "and the rest into the free slot")
        assertEquals(54, putBack(chest, 1, diamonds, 200) { false }, "54 more fit, the rest has no room")
    }

    @Test
    fun `a book goes back onto a lectern and food back onto a campfire`() {
        val lectern = LecternBlockEntity(BlockPos(1, 64, 1), Blocks.LECTERN.defaultBlockState())
        assertEquals(1, putBack(slotsOf(lectern)!!, 0, NmsItemStack(Items.WRITABLE_BOOK), 1) { false })
        assertEquals(Items.WRITABLE_BOOK, lectern.book.item)

        val campfire = CampfireBlockEntity(BlockPos(2, 64, 1), Blocks.CAMPFIRE.defaultBlockState())
        assertEquals(2, putBack(slotsOf(campfire)!!, 1, NmsItemStack(Items.BEEF), 2) { false })
        assertEquals(listOf(true, true, false, false), campfire.items.map { it.item == Items.BEEF })

        assertNull(slotsOf(SignBlockEntity(BlockPos(3, 64, 1), Blocks.OAK_SIGN.defaultBlockState())))
    }

    private fun lectern(book: Boolean) = "minecraft:lectern[facing=south,has_book=$book,powered=false]"

    private fun page(number: Int) = bytesOf(TagParser.parseCompoundFully("{Page:$number}"))

    @Test
    fun `a page turned goes back, unless somebody turned it since`() {
        val state = lectern(book = true)
        val plan = planOf(Step(state, state, page(0), payloadAfter = page(2)), origin = state)
        fun decided(live: Int) = decide(state, page(live), { true }, plan)

        val turned = decided(live = 2)
        assertEquals(listOf(0, true, false), listOf(turned.page, turned.retagged, turned.reshaped))
        assertFalse(decided(live = 0).let { it.retagged || it.settled.conflict }, "back already")
        assertTrue(decided(live = 1).let { it.settled.conflict && !it.retagged })
    }

    // Taken off the lectern the book leaves no page behind, and put back it opens at the first one.
    @Test
    fun `a page turned before the book was taken goes back with the book`() {
        val state = lectern(book = true)
        val book = Refill(ledgerEntry(Container(world, 1, 64, 1, 0), PlayerInv(alice, 0)).copy(qty = -1), diamond)
        val steps = listOf(Step(state, state, page(1), payloadAfter = page(2)))
        fun decided(vararg refills: Refill): Decision {
            val at = WorldBlock(world, 1, 64, 1)
            val plan = PositionPlan(at, steps, refills.toList(), around = Around(Beginning(state)))
            return decide(lectern(book = false), bytesOf(CompoundTag()), { true }, plan)
        }

        val returned = decided(book)
        assertEquals(1, returned.page)
        assertTrue(returned.retagged && !returned.reshaped, "the book put back marks the lectern itself")
        assertTrue(decided().let { it.settled.conflict && it.page == null }, "taken by somebody else, it stays taken")
        val broken = decide(AIR, null, { false }, planOf(Step(state, AIR, page(2)), Step(state, state, page(1), payloadAfter = page(2))))
        assertEquals(1 to state, broken.page to broken.target)
        // Bob put a lectern and a book of his own where hers was broken.
        val hers = planOf(Step(state, AIR, page(2)), Step(state, state, page(1), payloadAfter = page(2)))
        val another = decide(state, page(3), { true }, hers)
        assertTrue(another.page == null && !another.retagged && !another.reshaped, "his book stays open where he left it")
    }

    // What the book opens at is on no record: by its page the book just put there would look turned by somebody since.
    @Test
    fun `a book put on an empty lectern goes with it, its pages turned or not`() {
        val (empty, full) = lectern(book = false) to lectern(book = true)
        val put = Step(empty, full, bytesOf(CompoundTag()))
        val turned = Step(full, full, page(0), payloadAfter = page(2))
        for ((steps, live) in listOf(listOf(put) to 0, listOf(turned, put) to 2, listOf(put) to 1)) {
            val decision = decide(full, page(live), { true }, planOf(*steps.toTypedArray()))
            assertFalse(decision.settled.conflict, "$live")
            assertEquals(empty, decision.target, "$live")
        }
    }

    // Broken and put again by the same player, before the window opened they had touched the place already.
    @Test
    fun `a block put anew is as it was only facing as it faced and reading as it read`() {
        val door = { facing: String -> "minecraft:oak_door[facing=$facing,half=lower,hinge=left,open=false,powered=false]" }
        val turned = planOf(step(AIR, door("south")), step(door("north"), AIR), origin = door("north"))
        assertEquals(door("north"), decide(door("south"), null, { false }, turned).target)
        assertNull(decide(door("north"), null, { false }, turned).target, "back already")

        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        fun line(text: String) = bytesOf(TagParser.parseCompoundFully("{front_text:{messages:['$text','','',''],color:'black'}}"))
        val text = line("old")
        val at = WorldBlock(world, 1, 64, 1)
        val blank = PositionPlan(at, listOf(step(AIR, sign), Step(sign, AIR, text)), around = Around(Beginning(sign, text)))
        assertTrue(decide(sign, line(""), { false }, blank).retagged)
        assertFalse(decide(sign, text, { false }, blank).let { it.retagged || it.settled.conflict }, "back already")
    }

    @Test
    fun `a lectern opened at a page keeps its book`() {
        val lectern = LecternBlockEntity(BlockPos(1, 64, 1), Blocks.LECTERN.defaultBlockState())
        openAt(lectern, 2, ServerRegistries.access)
        assertTrue(lectern.book.isEmpty)
        val book = NmsItemStack(Items.WRITABLE_BOOK)
        book.set(DataComponents.WRITABLE_BOOK_CONTENT, WritableBookContent(List(3) { Filterable.passThrough("page $it") }))
        lectern.setBook(book)

        openAt(lectern, 2, ServerRegistries.access)

        assertEquals(2, lectern.page)
        assertTrue(NmsItemStack.matches(book, lectern.book))
    }

    @Test
    fun `a slot posting taken out is looked for in the whole chest`() {
        val chest = ContainerSlots(SimpleContainer(3))
        chest.set(2, NmsItemStack(Items.TNT, 5))
        val isTnt = { stack: NmsItemStack -> stack.item == Items.TNT }

        assertEquals(5, putBack(chest, 0, NmsItemStack(Items.TNT), -8, isTnt))
        assertTrue(chest.get(2).isEmpty)
    }

    @Test
    fun `a rollback puts redstone back with no signal in it`() {
        assertEquals(
            "minecraft:comparator[facing=west,mode=subtract,powered=false]",
            quiet("minecraft:comparator[facing=west,mode=subtract,powered=true]"),
        )
        assertEquals(
            "minecraft:redstone_wire[east=side,north=none,power=0,south=side,west=none]",
            quiet("minecraft:redstone_wire[east=side,north=none,power=15,south=side,west=none]"),
        )
        assertEquals("minecraft:observer[facing=north,powered=false]", quiet("minecraft:observer[facing=north,powered=true]"))
        assertEquals("minecraft:redstone_torch[lit=true]", quiet("minecraft:redstone_torch[lit=false]"))
        // A leaf's distance is its neighbours'; one a player placed keeps it, never decaying anyway.
        assertEquals(
            "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]",
            quiet("minecraft:oak_leaves[distance=7,persistent=false,waterlogged=false]"),
        )
        for (kept in listOf(
            "minecraft:lever[face=floor,facing=east,powered=true]",
            "minecraft:light_weighted_pressure_plate[power=4]",
            "minecraft:dispenser[facing=east,triggered=true]",
            "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]",
            "minecraft:stone",
        )) assertEquals(kept, quiet(kept))
    }

    @Test
    fun `a preview shows the nearest ghosts first`() {
        val stone = Blocks.STONE.defaultBlockState().asBlockData()
        val nether = UUID.fromString("00000000-0000-4000-8000-000000000007")
        val ghosts = listOf(
            Ghost(WorldBlock(world, 150, 64, 0), stone),
            Ghost(WorldBlock(nether, 1, 64, 0), stone),
            Ghost(WorldBlock(world, 3, 64, 0), stone),
            Ghost(WorldBlock(world, -40, 64, 0), stone),
            Ghost(WorldBlock(world, 0, 70, 0), stone),
        )
        val shown = nearest(ghosts, world, Vector(0.5, 64.0, 0.5), 4).map { Triple(it.at.world == world, it.at.x, it.at.y) }
        assertEquals(listOf(Triple(true, 3, 64), Triple(true, 0, 70), Triple(true, -40, 64), Triple(true, 150, 64)), shown)
        assertEquals(nether, nearest(ghosts, world, Vector(0.5, 64.0, 0.5), 5).last().at.world)
    }

    @Test
    fun `a position is counted as changed, as it was, or stopped by a later change`() {
        val (broken, changes) = counted(STONE, null, step(AIR, STONE))
        assertTrue(changes)
        assertEquals(listOf(1, 0, 0), listOf(broken.changed, broken.unchanged, broken.conflicts))
        assertEquals(listOf(WorldBlock(world, 1, 64, 1)), broken.undone)

        val (already, _) = counted(AIR, null, step(AIR, STONE))
        assertEquals(listOf(0, 1, 0), listOf(already.changed, already.unchanged, already.conflicts))

        val (stopped, _) = counted(DIRT, null, step(AIR, STONE))
        assertEquals(listOf(0, 0, 1), listOf(stopped.changed, stopped.unchanged, stopped.conflicts))

        // Walked back past the newest row and then stopped by an older one: what it got to is put back, and
        // the stop is said all the same.
        val (partial, _) = counted(DIRT, null, step(STONE, DIRT), step(AIR, LAVA))
        assertEquals(listOf(1, 0, 1), listOf(partial.changed, partial.unchanged, partial.conflicts))
    }

    @Test
    fun `a block standing as it stood gets its tag back unless its slots carry what it held`() {
        val sign = "minecraft:oak_sign[rotation=0,waterlogged=false]"
        val written = Step(sign, sign, byteArrayOf(1))
        val plan = planOf(written)

        val retagged = decide(sign, byteArrayOf(2), { false }, plan)
        assertFalse(retagged.reshaped)
        assertTrue(retagged.retagged)
        assertFalse(decide(sign, byteArrayOf(2), { true }, plan).retagged, "a container's contents are its postings' to give back")
        assertFalse(decide(sign, byteArrayOf(1), { false }, plan).retagged)
        assertEquals(listOf(1, 0), counted(sign, byteArrayOf(2), written).first.let { listOf(it.changed, it.undone.size) })
    }

    @Test
    fun `the postings of a container the rollback took away are given back with it`() {
        val chest = Container(world, 1, 64, 1, 0)
        val player = PlayerInv(alice, 0)
        fun refill(ordinal: Int, qty: Int, lead: Holder) =
            Refill(ledgerEntry(chest, lead).copy(txId = 9, ordinal = ordinal, itemFormId = 5, qty = -qty, damage = null), diamond)
        val hopper = refill(0, 3, Container(world, 1, 63, 1, 0))
        val carried = refill(1, 2, player)
        val arrived = refill(2, -4, Container(world, 1, 65, 1, 0))
        val tally = Tally()
        val given = GivenBack()
        for (r in listOf(
            hopper,
            carried,
            arrived,
        )) tally.giveBack(r, null, removedHere = true, given) { error("no container to move into") }

        assertEquals(listOf(PostingRef(9, 0), PostingRef(9, 1), PostingRef(9, 2)), given.postings)
        assertTrue(given.marker.contentEquals(diamond))
        assertEquals(0, tally.missed)
        assertEquals(
            listOf(hopper.lead to 3, player to 2, arrived.lead to -4),
            tally.traces.map {
                it.lead to it.qty
            },
            "where the far end of a hop is undone too, the two cancel out when the debts are read",
        )

        val left = Tally()
        val none = GivenBack()
        left.giveBack(hopper, null, removedHere = false, none) { error("no container to move into") }
        assertEquals(1, left.missed, "a container that went some other way leaves the posting unmet")
        assertTrue(none.postings.isEmpty())

        val short = Tally()
        val some = GivenBack()
        short.giveBack(hopper, ContainerSlots(SimpleContainer(1)), removedHere = false, some) { 1 }
        assertEquals(1, short.missed)
        assertEquals(listOf(PostingRef(9, 0)), some.postings)
        assertEquals(listOf(1), short.traces.map { it.qty }, "what moved is followed, not what was asked")
    }

    // One half of a chest was broken and the radius takes in only that half: put back from its rows, it names a
    // partner the other, left single, does not. The single one becomes its other half; a half with nothing to
    // join is single; two singles side by side and a whole pair are left as they stand.
    @Test
    fun `the halves of a chest go back as a pair`() {
        fun chest(type: ChestType, facing: Direction = Direction.NORTH) =
            Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, facing).setValue(ChestBlock.TYPE, type)
        val left = BlockPos(0, 64, 0)
        val right = ChestBlock.getConnectedBlockPos(left, chest(ChestType.LEFT))
        fun pair(world: Map<BlockPos, BlockState>, put: List<BlockPos> = world.keys.toList()) =
            pairChests(put, { world[it] ?: Blocks.AIR.defaultBlockState() }) { true }

        assertEquals(mapOf(right to chest(ChestType.RIGHT)), pair(mapOf(left to chest(ChestType.LEFT), right to chest(ChestType.SINGLE))))
        assertEquals(mapOf(left to chest(ChestType.SINGLE)), pair(mapOf(left to chest(ChestType.LEFT))))
        assertEquals(
            mapOf(left to chest(ChestType.SINGLE)),
            pair(mapOf(left to chest(ChestType.LEFT), right to chest(ChestType.SINGLE, Direction.SOUTH))),
            "a chest turned the other way is no partner",
        )
        assertTrue(pair(mapOf(left to chest(ChestType.SINGLE), right to chest(ChestType.SINGLE))).isEmpty())
        assertTrue(pair(mapOf(left to chest(ChestType.LEFT), right to chest(ChestType.RIGHT))).isEmpty())
        // A partner in a region this thread does not own is left to its own chunk's pass.
        assertTrue(
            pairChests(
                listOf(left),
                { if (it == left) chest(ChestType.LEFT) else Blocks.AIR.defaultBlockState() },
            ) { it == left }.isEmpty(),
        )
    }

    @Test
    fun `a shelf put back shows only the books its slots hold`() {
        val logged = ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES
            .fold(Blocks.CHISELED_BOOKSHELF.defaultBlockState()) { state, slot -> state.setValue(slot, true) }
        val shelf = SimpleContainer(6).apply { setItem(2, NmsItemStack(Items.BOOK)) }
        val shown = shelfState(logged, shelf)
        ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES.forEachIndexed { slot, property ->
            assertEquals(slot == 2, shown.getValue(property), "slot $slot")
        }
    }

    // A rollback that brought a cow back through a portal saved it as it stood beyond: undoing it sends the cow back
    // to that world, which its snapshot names, not to the one whose journal holds the row.
    @Test
    fun `a snapshot names the world it was taken in`() {
        val beyond = UUID.randomUUID()
        val tag = CompoundTag().apply {
            putLong("WorldUUIDMost", beyond.mostSignificantBits)
            putLong("WorldUUIDLeast", beyond.leastSignificantBits)
        }
        assertEquals(beyond, worldOf(tag))
        assertNull(worldOf(CompoundTag()))
    }

    // A rollback puts back whom an allay followed, the rest of its brain as it is now, and an allay that followed
    // nobody before follows nobody again.
    @Test
    fun `an allay goes back to following whoever it followed`() {
        val stolen = allayFollowing(bob, 2)
        followingAsBefore(stolen, allayFollowing(alice, 1))
        assertEquals(likedOf(allayFollowing(alice, 1)), likedOf(stolen))
        assertEquals(2, stolen.getCompoundOrEmpty("Brain").getCompoundOrEmpty("memories").getIntOr("minecraft:walk_target", 0))
        followingAsBefore(stolen, allayFollowing(null, 1))
        assertNull(likedOf(stolen))
    }

    @Test
    fun `a row clamped to a rollback's time still sees the mark that rollback opened`() {
        val stamp = 10_000L
        val marks = Marks(intArrayOf(7), longArrayOf(stamp + 1), LongArray(0))
        val clamped = markSpan(Step(STONE, AIR, null, stamp))
        val own = markSpan(Step(AIR, STONE, null, stamp, rollback = true))
        assertTrue(marks.markedDuring(7, clamped.first, clamped.last))
        assertFalse(marks.markedDuring(7, own.first, own.last))
    }
}
