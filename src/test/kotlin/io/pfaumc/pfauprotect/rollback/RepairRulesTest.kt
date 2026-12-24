package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.Restock
import io.pfaumc.pfauprotect.ledgerEntry
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.testCodec
import io.pfaumc.pfauprotect.world
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.server.network.Filterable
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.item.component.WritableBookContent
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.LecternBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.loot.BuiltInLootTables
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import net.minecraft.world.item.ItemStack as NmsItemStack

/** What a rollback does with one place and what it holds. */
@ExtendWith(Vanilla::class)
class RepairRulesTest {
    // As in RollbackRulesTest: the registries first.
    init {
        ServerRegistries.access
    }

    private val diamond = byteArrayOf(9)

    private fun step(before: String, after: String) = Step(before, after, null)

    private fun planOf(vararg steps: Step, origin: String? = null) =
        PositionPlan(WorldBlock(world, 1, 64, 1), steps.toList(), around = Around(origin?.let(::Beginning)))

    private fun lectern(book: Boolean) = "minecraft:lectern[facing=south,has_book=$book,powered=false]"

    private fun page(number: Int) = bytesOf(TagParser.parseCompoundFully("{Page:$number}"))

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

    // A stolen stack goes back into the slot it left; when somebody has filled that slot since, it goes
    // wherever else in the same chest it fits, and what fits nowhere is said rather than lost quietly.
    // Out of the chest, back in with less in it and out again, all within the window.
    @Test
    fun `a box given back twice fills its rows once`() {
        val chest = Container(world, 1, 64, 1, 0)
        val inside = Nested(UUID.randomUUID(), 0)
        fun refill(tx: Long, qty: Int, held: Int) = Refill(
            ledgerEntry(chest, PlayerInv(alice, 0)).copy(txId = tx, qty = -qty),
            diamond,
            Made(NmsItemStack(Items.SHULKER_BOX), listOf(Restock(inside, diamond, null, held))),
        )
        val (first, back, last) = Triple(refill(1, 1, 5), refill(2, -1, 0), refill(3, 1, 3))
        fun rows(vararg given: Refill) = Restocks().apply { given.forEach(::moved) }.rows(0, alice).map { it.to to it.qty }
        assertEquals(listOf(inside to 5), rows(last, back, first))
        assertEquals(listOf(inside to 5), rows(first, back), "gone through place by place, out of one chest and into another")
        assertEquals(emptyList<Any>(), rows(last, back))
        val (left, arrived) = refill(4, 1, 7) to refill(4, -1, 0)
        assertEquals(listOf(inside to 7), rows(arrived, left), "carried from chest to chest by a hopper, one transaction")
    }

    // The thief moved the diamonds out of the chest into a bundle or a shulker box they carry.
    @Test
    fun `loot is taken out of a bundle as out of a shulker box`() {
        val codec = testCodec()
        for (item in listOf(Items.BUNDLE, Items.SHULKER_BOX)) {
            val box = NmsItemStack(item)
            val held = listOf(NmsItemStack(Items.DIRT, 2), NmsItemStack(Items.DIAMOND, 5))
            if (item == Items.BUNDLE) {
                box.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(held))
            } else {
                box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(held))
            }
            val owner = NestedItems.own(box)
            var left: NmsItemStack? = null
            val haul = Haul(codec, codec.encode(NmsItemStack(Items.DIAMOND)).form, 3, bob)
            haul.outOfBox(CraftItemStack.asBukkitCopy(box)) { left = CraftItemStack.asNMSCopy(it) }

            assertEquals(3, haul.got)
            assertEquals(listOf(Nested(owner, 1) to 3), haul.rows.map { it.from to it.qty }, "$item")
            val inside = NestedItems.contents(checkNotNull(left)).map { (index, stack) -> Triple(index, stack.item, stack.count) }
            assertEquals(listOf(Triple(0, Items.DIRT, 2), Triple(1, Items.DIAMOND, 2)), inside, "$item")
        }
    }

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

    // A command that only named a full chest must not empty it, and a griefer's chest on the spot of the owner's is no chest
    // of the owner's.
    @Test
    fun `a chest that stood all along keeps what it holds, another in its place does not`() {
        val at = WorldBlock(world, 1, 64, 1)
        val state = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        val taken = Refill(ledgerEntry(Container(world, 1, 64, 1, 0), PlayerInv(alice, 0)).copy(qty = -1), diamond)
        val chest = ChestBlockEntity(BlockPos(1, 64, 1), Blocks.CHEST.defaultBlockState())
        fun kept(stayed: Boolean, vararg refills: Refill): Int? {
            val steps = if (stayed) listOf(step(state, state)) else listOf(step(AIR, state), step(state, AIR))
            return leftIn(chest, PositionPlan(at, steps, refills.toList()))?.sumOf { it.count }
        }
        assertEquals(listOf(0, 0, null, null), listOf(kept(true), kept(true, taken), kept(false), kept(false, taken)))
        val table = bytesOf(TagParser.parseCompoundFully("{LootTable:\"minecraft:chests/simple_dungeon\"}"))
        val none = bytesOf(CompoundTag())
        val rolledSince = PositionPlan(at, listOf(Step(state, state, table, payloadAfter = table)))
        assertEquals(0, leftIn(chest, rolledSince)?.sumOf { it.count }, "opened after the row, its loot was had already")
        assertNull(leftIn(chest, PositionPlan(at, listOf(Step(state, state, table, payloadAfter = none)))), "the row took the table")
        val between = listOf(Step(state, state, none, payloadAfter = none), Step(state, state, table, payloadAfter = table))
        assertEquals(0, leftIn(chest, PositionPlan(at, between))?.sumOf { it.count }, "opened between two rows")
        chest.setItem(4, NmsItemStack(Items.DIAMOND, 5))
        assertEquals(listOf(5, 5, 5, null), listOf(kept(true), kept(true, taken), kept(false), kept(false, taken)))
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON)
        assertNull(kept(true), "loot nobody has rolled yet is no item")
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
}
