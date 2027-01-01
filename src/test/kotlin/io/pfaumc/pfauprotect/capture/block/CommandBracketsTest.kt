package io.pfaumc.pfauprotect.capture.block

import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.RedirectModifier
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.CommandNode
import io.papermc.paper.brigadier.NullCommandSender
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.capture.item.CommandBirths
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.world
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandResultCallback
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.ParseContext
import net.minecraft.commands.PlaceholderRegistries
import net.minecraft.commands.PlaceholderRegistries.PlaceholderBehavior
import net.minecraft.commands.arguments.ValidationWrapper
import net.minecraft.commands.arguments.selector.EntitySelector
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.network.chat.Component
import net.minecraft.resources.RegistryDataLoader
import net.minecraft.server.commands.LootCommand
import net.minecraft.server.commands.SummonCommand
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.player.Player
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.storage.loot.BuiltInLootTables
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import sun.misc.Unsafe
import java.util.UUID
import java.util.function.Supplier

private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

private val COMMAND = CommandNode::class.java.getDeclaredField("command").apply { isAccessible = true }

private val MODIFIER = CommandNode::class.java.getDeclaredField("modifier").apply { isAccessible = true }

class CommandBracketsTest : BothPlanes() {
    private val filing: (UUID, List<BlockChange>) -> Unit = { world, rows -> logs.get(world)?.submit(rows) }

    // The server runs a copy of the tree plugins are shown: a bracket left only in the shown one logs nothing.
    @Test
    fun `the tree the server runs is bracketed`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val commands = Commands.createVanilla(
            Commands.CommandSelection.DEDICATED,
            CommandBuildContext.simple(FeatureFlags.VANILLA_SET),
            true,
        )
        val brackets = CommandBrackets(filing, codec, NoPlacedForms, { _, _, _ -> {} }) {}
        fun executors() = listOf("setblock", "fill", "clone", "place", "data", "loot", "summon", "enchant", "kill")
            .flatMap { listOf(it, "minecraft:$it") }
            .associateWith { executorsUnder(commands.parseBox().dispatcher.root.getChild(it)) }

        val vanilla = executors()
        assertEquals(emptyList<String>(), brackets.wrap(commands))
        for ((name, bracketed) in executors()) {
            assertTrue(bracketed.isNotEmpty(), name)
            assertEquals(vanilla.getValue(name).size, bracketed.size, name)
            assertTrue(bracketed.none { it in vanilla.getValue(name) }, name)
        }
    }

    // Whoever ran the command, a player, a console or a command block, is answered as if nothing stood in between.
    @Test
    fun `a command's answer reaches whoever ran it unchanged and is heard before it is given`() {
        for (accepts in listOf(true, false)) for (operators in listOf(true, false)) {
            val plain = Heard(accepts)
            answer(plain.stack(), operators)
            val told = Heard(accepts)
            val stack = told.stack()
            var answers = 0
            Told(stack) { told.words += "answering ${++answers}" }.let { answer(stack.withSource(it), operators) }

            assertEquals(plain.words, told.words.filterNot { it.startsWith("answering") }, "accepts $accepts, operators $operators")
            assertEquals(3, answers, "one for each answer, given or not")
            assertEquals("answering 1", told.words.first())
        }
    }

    // The drop is made on the region of the point, maybe after the command came back: only its answer ends the wait.
    @Test
    fun `a loot spawn is awaited until it answers or fails`() = awaited(
        listOf("loot", "spawn", "targetPos", "loot", "loot_table"),
        "loot spawn 1 64 2 loot minecraft:empty",
        Cause.CMD_LOOT,
        LootCommand::class.java,
    ) { LootCommand.register(it) }

    // Its own words need the registry of entities to parse: the place it takes by default is where it is run from.
    @Test
    fun `a summon is awaited until it answers or fails`() = awaited(
        listOf("summon", "entity"),
        "here",
        Cause.CMD_SUMMON_ITEMS,
        SummonCommand::class.java,
    ) { it.register(Commands.literal("here").executes { 1 }) }

    private fun awaited(
        path: List<String>,
        words: String,
        cause: Cause,
        command: Class<*>,
        parses: (CommandDispatcher<CommandSourceStack>) -> Unit,
    ) {
        // Ahead of the tree: building it needs the server bootstrapped.
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val building = CommandBuildContext.simple(FeatureFlags.VANILLA_SET)
        val commands = Commands.createVanilla(Commands.CommandSelection.DEDICATED, building, true)
        val spawn = path.fold(commands.parseBox().dispatcher.root as CommandNode<*>) { node, name -> node.getChild(name) }
        var then: (CommandSourceStack) -> Unit = {}
        var answering: CommandSourceStack? = null
        COMMAND.set(
            spawn,
            Command<CommandSourceStack> { context ->
                answering = context.source
                then(context.source)
                1
            },
        )
        val threads = OtherRegion()
        CommandBrackets(filing, codec, NoPlacedForms, { _, _, _ -> {} }, threads) {}.wrap(commands)

        val level = bareLevel()
        val source = CommandSourceStack(
            Heard(accepts = true),
            Vec3(1.0, 64.0, 2.0),
            Vec2.ZERO,
            level,
            PermissionSet.ALL_PERMISSIONS,
            Component.literal("console"),
            level.server,
        )
        // The server parses with a source of its own kind; the same words are parsed here and handed to its executor.
        val parsing = CommandDispatcher<CommandSourceStack>().also(parses)

        @Suppress("UNCHECKED_CAST") // whatever the tree is parsed with, its executors take a CommandSourceStack
        val bracketed = spawn.command as Command<CommandSourceStack>
        fun run() = bracketed.run(parsing.parse(words, source).context.build(words))

        run()
        val awaited = CommandBirths.awaited.single()
        assertEquals(cause, awaited.cause)
        assertEquals(command.name, awaited.command)
        assertTrue(awaited.writes(level.uuid, 1, 64, 2))
        answering!!.sendSuccess(Supplier { Component.literal("dropped") }, false)
        assertEquals(listOf(awaited), CommandBirths.awaited.toList(), "what a summon makes is queued there still")
        threads.catchUp()
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "answered later")

        then = { it.sendFailure(Component.literal("no loot table")) }
        run()
        threads.catchUp()
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "refused")

        then = { error("thrown") }
        assertThrows<IllegalStateException> { run() }
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "thrown")
    }

    private fun sentBy(entity: Entity): CommandSourceStack {
        val level = bareLevel()
        return CommandSourceStack(
            Heard(accepts = true),
            Vec3.ZERO,
            Vec2.ZERO,
            level,
            PermissionSet.ALL_PERMISSIONS,
            level.server,
            entity,
        )
    }

    // Parsed as the server parses it, which alone lets `@s` through, and handed the sender the way the server does.
    private fun parsed(commands: Commands, words: String, source: CommandSourceStack): CommandContext<CommandSourceStack> {
        // Not `ParseContext.of`: that asks the server for its features and its loot tables.
        val asking = ParseContext.Simple(
            source.permissions(),
            PlaceholderRegistries.create(RegistryDataLoader.allKnownRegistries(), PlaceholderBehavior.ACCEPT_ALL),
            FeatureFlags.VANILLA_SET,
            ValidationWrapper.Provider.LAZY,
            source,
        )
        val parsed = commands.parseBox().parse(words, asking).parseResults.context.build(words)

        @Suppress("UNCHECKED_CAST") // whatever the tree is parsed with, its executors take a CommandSourceStack
        return (parsed as CommandContext<CommandSourceStack>).copyFor(source)
    }

    // What `/data` and `/loot replace` write on an entity is read before the command and filed once it says it wrote.
    @Test
    fun `an entity a command writes to is read before it and filed only on a success`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val building = CommandBuildContext.simple(FeatureFlags.VANILLA_SET)
        val commands = Commands.createVanilla(Commands.CommandSelection.DEDICATED, building, true)
        val executed = commands.parseBox().dispatcher.root
        val merge = executed.getChild("data").getChild("merge").getChild("entity").getChild("target").getChild("nbt")
        val replace = executed.getChild("loot").getChild("replace").getChild("entity").getChild("entities")
            .getChild("slot").getChild("loot").getChild("loot_table")
        val store = listOf("execute", "store", "result", "entity", "target", "path", "float", "scale")
            .fold(executed as CommandNode<*>) { node, word -> node.getChild(word) }
        val seen = ArrayList<String>()
        MODIFIER.set(
            store,
            RedirectModifier<CommandSourceStack> { context ->
                listOf(context.source.withCallback({ _, result -> seen += "stored $result" }, CommandResultCallback::chain))
            },
        )
        var fails = false
        // Named by the selector for whoever runs it; nothing of it is asked but by the faked reading.
        val picked = unsafe.allocateInstance(ArmorStand::class.java) as ArmorStand
        for (node in listOf(merge, replace)) {
            COMMAND.set(
                node,
                Command<CommandSourceStack> { context ->
                    seen += "ran"
                    // Picked once: asked for somebody who has no entity, it is the one that was read.
                    val target = context.nodes[3].node.name
                    val stranger = context.source.withEntity(unsafe.allocateInstance(ArmorStand::class.java) as ArmorStand)
                    assertSame(picked, context.getArgument(target, EntitySelector::class.java).findEntities(stranger).single())
                    if (fails) {
                        context.source.sendFailure(Component.literal("no"))
                    } else {
                        context.source.sendSuccess(Supplier { Component.literal("done") }, false)
                    }
                    1
                },
            )
        }
        val reads = { _: Any, cause: Cause, _: UUID? ->
            seen += "read $cause"
            fun file() {
                seen += "filed $cause"
            }
            ::file
        }
        CommandBrackets(filing, codec, NoPlacedForms, reads, OtherRegion()) {}.wrap(commands)

        val source = sentBy(picked)

        @Suppress("UNCHECKED_CAST") // whatever the tree is parsed with, its executors take a CommandSourceStack
        fun run(words: String, node: CommandNode<*>) {
            seen.clear()
            (node.command as Command<CommandSourceStack>).run(parsed(commands, words, source))
        }

        run("data merge entity @s {Silent:1b}", merge)
        assertEquals(listOf("read CMD_DATA_MERGE", "ran", "filed CMD_DATA_MERGE"), seen)
        run("loot replace entity @s weapon.mainhand loot minecraft:empty", replace)
        assertEquals(listOf("read CMD_LOOT", "ran", "filed CMD_LOOT"), seen)
        fails = true
        run("data merge entity @s {Silent:1b}", merge)
        assertEquals(listOf("read CMD_DATA_MERGE", "ran"), seen)

        // `/execute store` writes when the command behind it has answered, and the stores ahead of it answer once.
        seen.clear()
        val ahead = source.withCallback { _, result -> seen += "ahead $result" }
        val words = parsed(commands, "execute store result entity @s Health float 1", ahead)

        @Suppress("UNCHECKED_CAST") // as above
        val behind = (store.redirectModifier as RedirectModifier<CommandSourceStack>).apply(words).single()
        assertEquals(emptyList<String>(), seen)
        behind.callback().onResult(true, 7)
        assertEquals(listOf("ahead 7", "read CMD_DATA_MERGE", "stored 7", "filed CMD_DATA_MERGE"), seen)
    }

    // On another's region the write waits in line, and what others do ahead of it or behind it is theirs.
    @Test
    fun `what writes with no answer is read right ahead of it and right behind it`() {
        val seen = ArrayList<String>()
        val line = ArrayDeque<() -> Unit>()
        val watched = object : Watched {
            override fun owned() = false
            override fun hop(task: () -> Unit) = queue(task)
            override fun queue(task: () -> Unit) = line.addLast(task)
            override fun read(): () -> Unit {
                seen += "read"
                return { seen += "filed" }
            }
            override fun answered(failed: Boolean, file: () -> Unit) = file()
        }
        line.addLast { seen += "others" }
        around(watched) { line.addLast { seen += "written" } }
        line.addLast { seen += "others" }
        while (line.isNotEmpty()) line.removeFirst()()
        assertEquals(listOf("others", "read", "written", "filed", "others"), seen)
    }

    @Test
    fun `a command runs also where what it changes cannot be read`() {
        fun broken(owned: Boolean, line: ArrayDeque<() -> Unit>, whenFiled: Boolean) = object : Watched {
            override fun owned() = owned
            override fun hop(task: () -> Unit) = queue(task)
            override fun queue(task: () -> Unit) = line.addLast(task)
            override fun read(): () -> Unit = if (whenFiled) ({ error("not to be filed") }) else error("not to be read")
            override fun answered(failed: Boolean, file: () -> Unit) = file()
        }
        for (owned in listOf(true, false)) for (whenFiled in listOf(true, false)) {
            val line = ArrayDeque<() -> Unit>()
            var written = 0
            around(broken(owned, line, whenFiled)) { written++ }
            val late = CommandBrackets.Late(broken(owned, line, whenFiled), alone = false)
            late.start()
            while (line.isNotEmpty()) line.removeFirst()()
            late.written(failed = false)
            assertEquals(1, written)
        }
    }

    // Of two mobs in different regions the near one is written within the call, and the answer comes ticks later: read once
    // more by then, it would be taken as it was left by the command.
    @Test
    fun `one of several targets is not read again once the command may have written it`() {
        fun readsOf(alone: Boolean): Int {
            var reads = 0
            var filed = 0
            val queued = ArrayDeque<() -> Unit>()
            val watched = object : Watched {
                override fun owned() = true
                override fun hop(task: () -> Unit) = queue(task)
                override fun queue(task: () -> Unit) = queued.addLast(task)
                override fun read(): () -> Unit {
                    reads++
                    return { filed += 1 }
                }
                override fun answered(failed: Boolean, file: () -> Unit) = file()
            }
            val late = CommandBrackets.Late(watched, alone = alone)
            late.start()
            late.returned()
            queued.removeFirstOrNull()?.invoke()
            late.written(failed = false)
            assertEquals(1, filed)
            return reads
        }
        assertEquals(1, readsOf(alone = false))
        assertEquals(2, readsOf(alone = true))
    }

    // Read for a command or a rollback, a chest nobody has opened yet keeps the table its loot is to be rolled from.
    @Test
    fun `reading a chest does not roll its loot`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        var rolled = 0
        val chest = object : ChestBlockEntity(BlockPos(1, 64, 1), Blocks.CHEST.defaultBlockState()) {
            override fun unpackLootTable(player: Player?) {
                rolled++
            }
        }
        assertEquals(chest.containerSize, contentsOf(chest, codec)?.size)
        rolled = 0
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON)
        assertNull(contentsOf(chest, codec))
        assertEquals(0, rolled)
    }

    // What waits in a chest is rolled ahead of `/loot`, which may write over it at once: a tick later it is not there to be found.
    @Test
    fun `loot rolled ahead of a command is filed as the chest's own`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val chest = object : ChestBlockEntity(BlockPos(1, 64, 1), Blocks.CHEST.defaultBlockState()) {
            override fun unpackLootTable(player: Player?) {
                if (lootTable == null) return
                lootTable = null
                assertTrue(lootIsFiled())
                setItem(3, ItemStack(Items.BONE, 2))
            }
        }
        assertFalse(rollLoot(chest))
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON)
        assertTrue(rollLoot(chest))
        assertFalse(lootIsFiled())

        val row = rolledRows(world, chest.blockPos, Standing(chest.blockState, null, contentsOf(chest, codec)), 5).single()
        assertEquals(listOf(Cause.LOOT_GENERATE, Void, Container(world, 1, 64, 1, 3), 2), listOf(row.cause, row.from, row.to, row.qty))
    }

    private fun waiting() = object : ChestBlockEntity(BlockPos(1, 64, 1), Blocks.CHEST.defaultBlockState()) {
        override fun unpackLootTable(player: Player?) {
            if (lootTable == null) return
            lootTable = null
            setItem(3, ItemStack(Items.BONE, 2))
        }
    }.apply { setLootTable(BuiltInLootTables.SIMPLE_DUNGEON) }

    // `/loot insert … mine` with nothing there to mine: nobody has opened the chest, and its loot is for whoever does.
    @Test
    fun `a chest a command wrote nothing into waits for its loot as before`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val filed = ArrayList<Transfer>()
        fun ahead(chest: BlockEntity) = RolledAhead(chest, codec, ServerRegistries.access, world, bob) { filed += it }
        val refused = waiting()
        val first = ahead(refused)
        assertFalse(lootWaits(refused))
        assertTrue(first.shut(refused))
        assertTrue(lootWaits(refused))
        assertFalse(first.shut(refused))
        assertEquals(0, filed.size)

        val written = waiting()
        val second = ahead(written)
        written.setItem(3, ItemStack(Items.DIAMOND))
        assertFalse(second.shut(written))
        val row = filed.single()
        assertEquals(
            listOf(Cause.LOOT_GENERATE, Void, Container(world, 1, 64, 1, 3), 2, bob),
            listOf(row.cause, row.from, row.to, row.qty, row.actor),
        )
        assertEquals(1, written.getItem(3).count)
        assertFalse(second.shut(written))
        assertFalse(ahead(waiting()).shut(standing = null), "broken meanwhile")
        val named = waiting()
        val third = ahead(named)
        named.setLootTable(BuiltInLootTables.IGLOO_CHEST)
        assertFalse(third.shut(named), "changed in something else")
        assertEquals(3, filed.size)

        // Opened before the command is through: on record before anything is taken out, and once.
        val opened = waiting()
        val fourth = ahead(opened)
        RolledAhead.file(WorldBlock(world, 1, 64, 1))
        assertEquals(4, filed.size)
        assertFalse(fourth.shut(opened))
        assertEquals(4, filed.size)
    }

    // Three in a row are carried one to the east: a chest with diamonds, one nobody opened, and dirt, onto a chest with bones.
    @Test
    fun `a clone that moves files what it carried as one movement and where an unopened chest went`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        fun held(stack: ItemStack) = listOf(codec.encode(stack).key to stack.count)
        val chest = Blocks.CHEST.defaultBlockState()
        val table = bytesOf(TagParser.parseCompoundFully("""{LootTable:"minecraft:chests/simple_dungeon"}"""))
        val gems = Standing(chest, null, held(ItemStack(Items.DIAMOND, 5)))
        val unopened = Standing(chest, table, null)
        val dirt = Standing(Blocks.DIRT.defaultBlockState(), null, null)
        val bones = Standing(chest, null, held(ItemStack(Items.BONE, 2)))
        val air = Standing(Blocks.AIR.defaultBlockState(), null, null)
        val level = bareLevel()
        fun row(from: Int) = Area(level, from, 64, 0, from + 2, 64, 0)
        val before = arrayOf(gems, unopened, dirt, bones)
        val after = arrayOf(air, gems, unopened, dirt)
        val moving = Moving(row(0), before.copyOfRange(0, 3), row(1), booleanArrayOf(true, true, true))
        val (cleared, filled) = Cause.CMD_CLONE_MOVE_VOID to Cause.CMD_CLONE_CONTAINER
        val difference = Difference(level.uuid, Cause.BLK_COMMAND, cleared, filled, Kind.CLONE, alice, 5)
        val source = CommandBrackets.Before(row(0), before.copyOfRange(0, 3), moving, listOf(row(1)))
        source.file(difference, Triple(0, 64, 0), before[0], after.copyOfRange(0, 3))
        val target = CommandBrackets.Before(row(1), before.copyOfRange(1, 4), moving)
        for (x in 1..3) {
            assertEquals(x < 3, moving.leaves(x, 64, 0), "$x")
            target.file(difference, Triple(x, 64, 0), before[x], after.copyOfRange(1, 4))
        }
        fun at(x: Int) = Container(level.uuid, x, 64, 0, 0)
        assertEquals(
            setOf(listOf(at(0), at(1), 5, Kind.TRANSFER), listOf(at(3), Void, 2, Kind.TRANSFER)),
            difference.transfers().mapTo(HashSet()) { listOf(it.from, it.to, it.qty, it.kind) },
        )
        assertNull(movedTo(moving.leftAs(0, 64, 0, air).payload), "its postings tell")
        assertEquals(WorldBlock(level.uuid, 2, 64, 0), movedTo(moving.leftAs(1, 64, 0, air).payload))
        val over = moving.leftAs(1, 64, 0, unopened)
        assertEquals(WorldBlock(level.uuid, 2, 64, 0), movedTo(over.payload), "another chest came to its place")
        assertTrue(lootWaitsIn(over.payload))
    }

    // Whether the two ends look alike says nothing: the filter does. A hopper by a block taken away changes and goes nowhere.
    @Test
    fun `a filtered clone carries only what the filter took`() {
        val level = bareLevel()
        val area = Area(level, 0, 64, 0, 1, 64, 0)
        val chest = Standing(Blocks.CHEST.defaultBlockState(), null, emptyList())
        val moving = Moving(area, arrayOf(chest, chest), Area(level, 10, 64, 0, 11, 64, 0), booleanArrayOf(false, true))
        assertEquals(listOf(false, true), listOf(moving.carries(0, 64, 0), moving.carries(1, 64, 0)))
        assertNull(moving.cameFrom(10, 64, 0))
        assertEquals(WorldBlock(level.uuid, 1, 64, 0), moving.cameFrom(11, 64, 0))
    }

    // The target is cut at the top of the world, and the server sets nothing past it: what a chest there held is lost.
    @Test
    fun `what a clone moves past the top of the world goes nowhere`() {
        val level = bareLevel()
        val chest = Standing(Blocks.CHEST.defaultBlockState(), null, emptyList())
        val everything = booleanArrayOf(true, true)
        val moving = Moving(Area(level, 0, 64, 0, 0, 65, 0), arrayOf(chest, chest), Area(level, 9, 319, 0, 9, 319, 0), everything)
        assertEquals(listOf(true, false), listOf(moving.carries(0, 64, 0), moving.carries(0, 65, 0)))
        assertEquals(WorldBlock(level.uuid, 0, 64, 0), moving.cameFrom(9, 319, 0))
    }

    // The place a command names is another region's, which gets to what waits for it only when told to.
    private class OtherRegion : Threads() {
        private val waiting = ArrayList<() -> Unit>()

        override fun owns(entity: Entity) = true

        override fun behind(level: ServerLevel, at: BlockPos, task: () -> Unit) {
            waiting += task
        }

        fun catchUp() = waiting.onEach { it() }.clear()
    }

    // A level that only says which it is.
    private fun bareLevel(): ServerLevel {
        fun <T> bare(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))
        fun set(owner: Class<*>, name: String, on: Any, value: Any) =
            owner.getDeclaredField(name).apply { isAccessible = true }.set(on, value)
        val level = bare(ServerLevel::class.java)
        val world = bare(CraftWorld::class.java)
        set(CraftWorld::class.java, "world", world, level)
        set(Level::class.java, "world", level, world)
        set(ServerLevel::class.java, "uuid", level, UUID.randomUUID())
        return level
    }

    private fun answer(stack: CommandSourceStack, operators: Boolean) {
        stack.sendSuccess(Supplier { Component.literal("done") }, operators)
        stack.sendFailure(Component.literal("no"))
        stack.sendFailure(Component.literal("plain"), false)
    }

    private class Heard(private val accepts: Boolean) : CommandSource {
        val words = ArrayList<String>()

        // Whether the operators are to hear it too is noted, and goes no further: they are found through a server.
        fun stack(): CommandSourceStack {
            val me = Component.literal("me")
            return object : CommandSourceStack(this, Vec3.ZERO, Vec2.ZERO, none(), PermissionSet.NO_PERMISSIONS, me, none()) {
                override fun sendSuccess(message: Supplier<Component>, broadcast: Boolean) {
                    words += "to operators: $broadcast"
                    super.sendSuccess(message, false)
                }
            }
        }

        // Nothing asked here needs a world or a server.
        @Suppress("UNCHECKED_CAST")
        private fun <T> none(): T = null as T

        override fun sendSystemMessage(message: Component) {
            words += message.toString()
        }

        override fun acceptsSuccess() = accepts

        override fun acceptsFailure() = accepts

        override fun shouldInformAdmins() = false

        override fun getBukkitSender(wrapper: CommandSourceStack): CommandSender = NullCommandSender.INSTANCE
    }

    private fun executorsUnder(node: CommandNode<*>): List<Command<*>> =
        listOfNotNull(node.command) + node.children.flatMap(::executorsUnder)

    // Where the server refills chests, the table stays on one that is full.
    @Test
    fun `a chest filled already has no loot waiting in it`() {
        fun chest(filled: Long?) = bytesOf(
            CompoundTag().apply {
                putString("LootTable", "minecraft:chests/simple_dungeon")
                if (filled != null) put("Paper.LootableData", CompoundTag().apply { putLong("lastFill", filled) })
            },
        )
        assertEquals(listOf(true, false), listOf(null, 1_700_000_000_000).map { lootWaitsIn(chest(it)) })
        assertTrue(tookTable(chest(null), chest(1_700_000_000_000)))
    }
}
