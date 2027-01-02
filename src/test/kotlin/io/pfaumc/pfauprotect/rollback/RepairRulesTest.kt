package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.contentsOf
import io.pfaumc.pfauprotect.capture.block.lootIsFiled
import io.pfaumc.pfauprotect.capture.block.refit
import io.pfaumc.pfauprotect.capture.block.slotsPayload
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.item.Made
import io.pfaumc.pfauprotect.capture.item.NestedItems
import io.pfaumc.pfauprotect.capture.item.Restock
import io.pfaumc.pfauprotect.ledgerEntry
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.ItemKey
import io.pfaumc.pfauprotect.testCodec
import io.pfaumc.pfauprotect.world
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.server.network.Filterable
import net.minecraft.util.ProblemReporter
import net.minecraft.world.SimpleContainer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.item.component.WritableBookContent
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import net.minecraft.world.level.block.entity.LecternBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.TagValueInput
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

    // Beside the thief's bundle others' diamonds lie loose and in a bundle of their own.
    @Test
    fun `loot in one bundle is taken out of that one alone`() {
        val codec = testCodec()
        val bundles = List(2) {
            NmsItemStack(Items.BUNDLE).apply {
                set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(listOf(NmsItemStack(Items.DIAMOND, 5))))
            }
        }
        val names = bundles.map(NestedItems::own)
        val slots = SimpleContainer(NmsItemStack(Items.DIAMOND, 9), bundles[0], bundles[1])
        val haul = Haul(codec, codec.encode(NmsItemStack(Items.DIAMOND)).form, 7, bob, inside = names[1])
        haul.outOf(ContainerSlots(slots), Container(UUID.randomUUID(), 0, 64, 0, 0))

        assertEquals(5, haul.got)
        assertEquals(9, slots.getItem(0).count)
        assertEquals(listOf(5, 0), listOf(1, 2).map { slot -> NestedItems.contents(slots.getItem(slot)).sumOf { it.second.count } })
    }

    // A bundle has no empty places: the dirt behind the diamonds moves to theirs, and the rows have to say so.
    @Test
    fun `what lay behind the loot in a bundle is filed under its new place`() {
        val codec = testCodec()
        fun taken(item: Item, watching: Boolean): Pair<UUID, Haul> {
            // A bundle empties the stacks it is made of.
            val held = listOf(NmsItemStack(Items.DIAMOND, 5), NmsItemStack(Items.DIRT, 2))
            val box = NmsItemStack(item)
            if (item == Items.BUNDLE) {
                box.set(DataComponents.BUNDLE_CONTENTS, NestedItems.bundled(held))
            } else {
                box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(held))
            }
            val owner = NestedItems.own(box)
            val haul = Haul(codec, codec.encode(NmsItemStack(Items.DIAMOND)).form, 5, bob)
            haul.outOfBox(CraftItemStack.asBukkitCopy(box), watching) {}
            return owner to haul
        }

        val (owner, haul) = taken(Items.BUNDLE, watching = false)
        assertEquals(listOf(Nested(owner, 0) to 5), haul.rows.map { it.from to it.qty })
        assertEquals(listOf(Triple(Nested(owner, 1), Nested(owner, 0), 2)), haul.shifts.map { Triple(it.from, it.to, it.qty) })
        assertTrue(taken(Items.SHULKER_BOX, watching = false).second.shifts.isEmpty(), "a shulker box keeps its places")

        // In the player's own slots their pass finds both by itself, and is only told why.
        val seen = taken(Items.BUNDLE, watching = true).second
        assertEquals(listOf(5, 5), listOf(seen.got, seen.seen))
        assertTrue(seen.rows.isEmpty() && seen.shifts.isEmpty())
    }

    @Test
    fun `a page turned goes back, unless somebody turned it since`() {
        val state = lectern(book = true)
        val plan = planOf(Step(state, state, page(0), payloadAfter = page(2)), origin = state)
        fun decided(live: Int) = decide(state, page(live), { true }, plan)

        val turned = decided(live = 2)
        assertEquals(listOf(0, true, false), listOf(turned.setting?.page, turned.retagged, turned.reshaped))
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
        assertEquals(1, returned.setting?.page)
        assertTrue(returned.retagged && !returned.reshaped, "the book put back marks the lectern itself")
        assertTrue(decided().let { it.settled.conflict && it.setting == null }, "taken by somebody else, it stays taken")
        val broken = decide(AIR, null, { false }, planOf(Step(state, AIR, page(2)), Step(state, state, page(1), payloadAfter = page(2))))
        assertEquals(1 to state, broken.setting?.page to broken.target)
        // Bob put a lectern and a book of his own where hers was broken.
        val hers = planOf(Step(state, AIR, page(2)), Step(state, state, page(1), payloadAfter = page(2)))
        val another = decide(state, page(3), { true }, hers)
        assertTrue(another.setting == null && !another.retagged && !another.reshaped, "his book stays open where he left it")
    }

    private val crafterState = "minecraft:crafter[crafting=false,orientation=north_up,triggered=false]"

    private fun off(vararg slots: Int, name: String? = null) =
        slotsPayload(CompoundTag().apply { name?.let { putString("CustomName", it) } }, slots.toList())

    @Test
    fun `slots of a crafter switched go back, unless somebody switched them since`() {
        val plan = planOf(Step(crafterState, crafterState, off(3), payloadAfter = off(3, 5)), origin = crafterState)
        fun decided(live: ByteArray) = decide(crafterState, live, { true }, plan)

        val switched = decided(off(3, 5))
        assertEquals(listOf(3), switched.setting?.disabled)
        assertTrue(switched.settingOnly && switched.retagged && !switched.reshaped)
        assertFalse(decided(off(3)).let { it.retagged || it.settled.conflict }, "back already")
        assertTrue(decided(off(6)).let { it.settled.conflict && !it.retagged })
    }

    @Test
    fun `a crafter broken after its slots were switched goes back with them as they were and with its name`() {
        val steps = arrayOf(
            Step(crafterState, AIR, off(5, name = "farm")),
            Step(crafterState, crafterState, off(3, name = "farm"), payloadAfter = off(5, name = "farm")),
        )
        val broken = decide(AIR, null, { false }, planOf(*steps))
        assertEquals(listOf(listOf(3), crafterState, false), listOf(broken.setting?.disabled, broken.target, broken.settingOnly))
        assertTrue("CustomName" in nbtOf(checkNotNull(broken.settled.back?.payloadBefore)))
        // Bob put a crafter of his own where hers was broken.
        val another = decide(crafterState, off(7, name = "farm"), { true }, planOf(*steps))
        assertTrue(another.setting == null && !another.retagged && !another.reshaped, "his stays as he set it")
    }

    // Bob broke hers and put his own there, with other slots off: it is his own doing that goes, and nobody else's.
    @Test
    fun `a crafter put in place of another takes on the slots of the one broken`() {
        val steps = arrayOf(
            Step(crafterState, crafterState, off(), payloadAfter = off(5)),
            Step(AIR, crafterState, null),
            Step(crafterState, AIR, off(3)),
        )
        val own = decide(crafterState, off(5), { true }, planOf(*steps))
        assertTrue(own.settingOnly && own.retagged)
        assertEquals(listOf(3), own.setting?.disabled)
        val later = decide(crafterState, off(6), { true }, planOf(*steps))
        assertTrue(later.setting == null && !later.retagged, "another one put there since, or switched since")
    }

    // Seen crafting when its slot was switched, it would go back crafting for good: nothing counts it down.
    @Test
    fun `a crafter goes back with no craft under way`() {
        val busy = crafterState.replace("crafting=false", "crafting=true")
        val broken = decide(AIR, null, { false }, planOf(Step(crafterState, AIR, off(5)), Step(busy, busy, off(), payloadAfter = off(5))))
        assertEquals(crafterState, broken.target)
    }

    @Test
    fun `a slot that holds somebody else's item stays on and is told of as in the way`() {
        val switched = Step(crafterState, crafterState, off(3), payloadAfter = off())
        fun decided(vararg refills: Refill, held: Int = 1): Decision {
            val plan = PositionPlan(WorldBlock(world, 1, 64, 1), listOf(switched), refills.toList())
            return decide(crafterState, off(), { true }, plan, List(9) { slot -> (ItemKey(diamond, null) to held).takeIf { slot == 3 } })
        }
        assertTrue(decided().let { it.settled.conflict && !it.retagged })
        val his = Refill(ledgerEntry(Container(world, 1, 64, 1, 3), PlayerInv(bob, 0)), diamond)
        assertTrue(decided(his).let { !it.settled.conflict && it.retagged }, "taken out with the rest of his doing")
        assertTrue(decided(his, held = 2).settled.conflict, "one more is left in it")
    }

    // What lies in a slot keeps it on, as under a player's hand.
    @Test
    fun `a crafter's slots are switched without touching what it holds`() {
        val crafter = CrafterBlockEntity(BlockPos(1, 64, 1), Blocks.CRAFTER.defaultBlockState())
        crafter.setItem(0, NmsItemStack(Items.DIAMOND, 4))
        crafter.setSlotState(5, false)

        Setting(page = null, disabled = listOf(0, 3)).putOn(crafter, ServerRegistries.access)

        assertEquals(listOf(3), (0 until 9).filter(crafter::isSlotDisabled))
        assertEquals(4, crafter.getItem(0).count)
    }

    private val chestState = "minecraft:chest[facing=north,type=single,waterlogged=false]"
    private val table = bytesOf(TagParser.parseCompoundFully("{LootTable:\"minecraft:chests/simple_dungeon\"}"))
    private val other = bytesOf(TagParser.parseCompoundFully("{LootTable:\"minecraft:chests/igloo_chest\"}"))
    private val noTable = bytesOf(CompoundTag())

    // One that would roll whatever table it is left with, and says who files the loot.
    private class Chest(val rolls: ArrayList<Boolean> = ArrayList()) :
        ChestBlockEntity(BlockPos(1, 64, 1), Blocks.CHEST.defaultBlockState()) {
        override fun unpackLootTable(player: Player?) {
            if (lootTable == null) return
            lootTable = null
            rolls += lootIsFiled()
            setItem(26, NmsItemStack(Items.BONE))
        }
    }

    private fun held(chest: ChestBlockEntity) = (0 until chest.containerSize).map(chest::getItem).filterNot { it.isEmpty }
        .joinToString { "${it.count} ${it.item}" }

    // Whatever the postings do not speak of is somebody else's, in the owner's chest and in one the griefer put in its place:
    // Bob's five diamonds stay, and so they do where Alice only took out what she had put in.
    @Test
    fun `a chest keeps what nobody's postings take out of it`() {
        val at = WorldBlock(world, 1, 64, 1)
        val chest = Chest().apply { setItem(4, NmsItemStack(Items.DIAMOND, 5)) }
        val contents = contentsOf(chest, testCodec())
        val form = contents!![4]!!.first.form
        fun posting(qty: Int) = Refill(ledgerEntry(Container(world, 1, 64, 1, 4), PlayerInv(alice, 0)).copy(qty = -qty), form)
        val same = listOf(Step(chestState, chestState, table, payloadAfter = table))
        val another = listOf(step(AIR, chestState), Step(chestState, AIR, table))
        fun kept(steps: List<Step>, tag: ByteArray?, vararg postings: Refill) =
            leftIn(chest, tag, PositionPlan(at, steps, postings.toList()), contents)?.sumOf { it.count }

        assertEquals(5, kept(same, table), "opened after the row, its loot was had already")
        assertEquals(5, kept(another, noTable, posting(-5)), "the postings take it out themselves")
        assertEquals(5, kept(another, table))
        assertEquals(5, kept(another, table, posting(-3)), "two are somebody else's")
        assertEquals(5, kept(another, table, posting(-5), posting(5)), "hers went in and out again")
        assertEquals(5, kept(another, table, posting(3)), "what fell out of the first one")
        assertNull(kept(another, table, posting(-5)), "all hers: it goes back to waiting for its loot")
        assertNull(kept(listOf(Step(chestState, chestState, table, payloadAfter = noTable)), table, posting(-5)), "the row took the table")
        val between = listOf(
            Step(chestState, chestState, noTable, payloadAfter = noTable),
            Step(chestState, chestState, table, payloadAfter = table),
        )
        assertEquals(5, kept(between, table, posting(-5)), "opened between two rows")
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON)
        assertNull(kept(same, table), "loot nobody has rolled yet is no item")
    }

    // Put back beside somebody's things, its loot comes out of the postings, or where a command wiped it out of the table.
    @Test
    fun `a table that comes back beside somebody's things is rolled only where its loot went nowhere`() {
        val theirs = Chest().apply { setItem(4, NmsItemStack(Items.DIAMOND, 5)) }.let { chest -> List(27) { chest.getItem(it).copy() } }
        fun refitted(rolls: Boolean) = Chest().apply {
            setLootTable(BuiltInLootTables.SIMPLE_DUNGEON)
            refit(this, theirs, rolls) { true }
        }
        assertEquals("5 minecraft:diamond", held(refitted(rolls = false)))
        assertEquals("5 minecraft:diamond, 1 minecraft:bone", held(refitted(rolls = true)))
        assertEquals(listOf(true), refitted(rolls = true).rolls, "and filed by the rollback")
        assertFalse(lootIsFiled())
    }

    @Test
    fun `a chest the server refills keeps its table where it is put back beside somebody's things`() {
        val theirs = List(27) { if (it == 4) NmsItemStack(Items.DIAMOND, 5) else NmsItemStack.EMPTY }
        val filled = "{LootTable:\"minecraft:chests/simple_dungeon\",\"Paper.LootableData\":{lastFill:1700000000000L}}"
        val tag = TagValueInput.create(ProblemReporter.DISCARDING, ServerRegistries.access, TagParser.parseCompoundFully(filled))
        fun refitted(refills: Boolean) = Chest().apply {
            loadWithComponents(tag)
            refit(this, theirs, rolls = false) { refills }
        }
        assertNull(refitted(refills = false).lootTable, "it would roll at once where the server refills no more")
        val chest = refitted(refills = true)
        assertEquals(BuiltInLootTables.SIMPLE_DUNGEON, chest.lootTable)
        assertEquals(emptyList<Boolean>(), chest.rolls)
        // Not the server's own chest, which looks at when it was filled: this one rolls at the first look.
        chest.lootTable = null
        assertEquals("5 minecraft:diamond", held(chest))
    }

    @Test
    fun `a chest a command wiped gets its table back where it stands`() {
        fun decided(wiped: Boolean, standing: ByteArray, vararg steps: Step): Boolean {
            val plan = PositionPlan(WorldBlock(world, 1, 64, 1), steps.toList(), around = Around(wiped = wiped))
            return decide(chestState, standing, { true }, plan).retagged
        }
        val over = Step(chestState, chestState, table, payloadAfter = noTable)
        assertTrue(decided(true, noTable, over))
        assertTrue(decided(true, noTable, step(AIR, chestState), Step(chestState, AIR, table)))
        assertTrue(decided(true, noTable, Step(chestState, chestState, table, payloadAfter = other)), "opened with the command's table")
        assertFalse(decided(false, noTable, over), "a rollback has been here, or its loot fell out")
        assertFalse(decided(true, table, over), "it waits for its loot still")
        assertFalse(decided(true, noTable, Step(chestState, chestState, table, payloadAfter = table)), "opened since")
    }

    // `/data` locked and named a chest: its things stand for themselves, and the tag goes back about them.
    @Test
    fun `a name and a lock a command put on a chest go back`() {
        fun tag(text: String) = bytesOf(TagParser.parseCompoundFully(text))
        val plain = tag("{Items:[]}")
        val locked = tag("{lock:{items:\"minecraft:stick\"},CustomName:\"mine\",Items:[]}")
        fun retagged(standing: ByteArray, before: ByteArray, after: ByteArray): Decision {
            val steps = listOf(Step(chestState, chestState, before, payloadAfter = after))
            return decide(chestState, standing, { true }, PositionPlan(WorldBlock(world, 1, 64, 1), steps))
        }
        assertTrue(retagged(locked, plain, locked).retagged)
        assertTrue(retagged(tag("{CustomName:\"mine\",lock:{items:\"minecraft:stick\"},Items:[{Slot:0b}]}"), plain, locked).retagged)
        assertFalse(retagged(plain, plain, locked).retagged, "back already")
        assertFalse(retagged(tag("{Items:[{Slot:0b}]}"), plain, plain).retagged, "what it holds is its postings' to give back")
        val named = tag("{CustomName:\"his\",Items:[]}")
        assertTrue(retagged(named, plain, locked).let { it.settled.conflict && !it.retagged }, "somebody named it anew since")
        assertFalse(retagged(table, plain, tag("{CustomName:\"mine\"}")).retagged, "it waits for loot of another's")
    }

    // The things of the chest it covered go back into it by their postings; the table left there would roll its loot as well.
    @Test
    fun `an unopened chest a command put over another leaves its table to nobody`() {
        val over = Step(chestState, chestState, noTable, payloadAfter = table)
        fun retagged(standing: ByteArray, step: Step) =
            decide(chestState, standing, { true }, PositionPlan(WorldBlock(world, 1, 64, 1), listOf(step))).retagged
        assertTrue(retagged(table, over))
        assertFalse(retagged(noTable, over), "its loot was rolled since")
        val wet = chestState.replace("waterlogged=false", "waterlogged=true")
        val poured = PositionPlan(WorldBlock(world, 1, 64, 1), listOf(Step(chestState, wet, null), over))
        assertTrue(decide(chestState, table, { true }, poured).retagged, "water stood in it for a while")
        assertFalse(retagged(table, Step(chestState, chestState, noTable, payloadAfter = noTable)), "the table came later")
        assertTrue(retagged(table, Step(chestState, chestState, other, payloadAfter = table)), "over one with another table")
        assertFalse(retagged(other, over), "another table came later")

        // The other one was broken first, and a rollback of one player knows how the place began.
        val anew = listOf(Step(AIR, chestState, null, payloadAfter = table), Step(chestState, AIR, noTable))
        fun begun(tag: ByteArray): Decision {
            val plan = PositionPlan(WorldBlock(world, 1, 64, 1), anew, around = Around(Beginning(chestState, tag)))
            return decide(chestState, table, { true }, plan)
        }
        assertTrue(begun(noTable).retagged)
        assertFalse(begun(table).retagged, "as it was at first")

        // The rollback of that is undone: nobody rolled the table it took away.
        assertTrue(retagged(noTable, Step(chestState, chestState, table, by = By.ROLLBACK, payloadAfter = noTable)))
        assertFalse(retagged(noTable, Step(chestState, chestState, table, payloadAfter = noTable)), "a hand's, and no command's")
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
