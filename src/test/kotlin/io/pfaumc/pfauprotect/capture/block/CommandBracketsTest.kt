package io.pfaumc.pfauprotect.capture.block

import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.CommandNode
import io.papermc.paper.brigadier.NullCommandSender
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.capture.item.CommandBirths
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.ParseContext
import net.minecraft.commands.PlaceholderRegistries
import net.minecraft.commands.PlaceholderRegistries.PlaceholderBehavior
import net.minecraft.commands.arguments.ValidationWrapper
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.resources.RegistryDataLoader
import net.minecraft.server.commands.LootCommand
import net.minecraft.server.commands.SummonCommand
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.player.Player
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.storage.loot.BuiltInLootTables
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import sun.misc.Unsafe
import java.util.UUID
import java.util.function.Supplier

private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

private val COMMAND = CommandNode::class.java.getDeclaredField("command").apply { isAccessible = true }

class CommandBracketsTest : BothPlanes() {
    // The server runs a copy of the tree plugins are shown: a bracket left only in the shown one logs nothing.
    @Test
    fun `the tree the server runs is bracketed`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val commands = Commands.createVanilla(
            Commands.CommandSelection.DEDICATED,
            CommandBuildContext.simple(FeatureFlags.VANILLA_SET),
            true,
        )
        val brackets = CommandBrackets(logs, codec, NoPlacedForms, { _, _, _ -> {} }) {}
        fun executors() = listOf("setblock", "fill", "clone", "place", "data", "loot").flatMap { listOf(it, "minecraft:$it") }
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
        for (accepts in listOf(true, false)) for (informs in listOf(true, false)) {
            val plain = Heard(accepts, informs)
            answer(plain.stack())
            val told = Heard(accepts, informs)
            val stack = told.stack()
            var answers = 0
            Told(stack) { told.words += "answering ${++answers}" }.let { answer(stack.withSource(it)) }

            assertEquals(plain.words, told.words.filterNot { it.startsWith("answering") }, "accepts $accepts, informs $informs")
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
        CommandBrackets(logs, codec, NoPlacedForms, { _, _, _ -> {} }) {}.wrap(commands)

        val level = bareLevel()
        val source = CommandSourceStack(
            Heard(accepts = true, informs = false),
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
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "answered later")

        then = { it.sendFailure(Component.literal("no loot table")) }
        run()
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "refused")

        then = { error("thrown") }
        assertThrows<IllegalStateException> { run() }
        assertEquals(emptyList<Any>(), CommandBirths.awaited.toList(), "thrown")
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
        val seen = ArrayList<String>()
        var fails = false
        for (node in listOf(merge, replace)) {
            COMMAND.set(
                node,
                Command<CommandSourceStack> { context ->
                    seen += "ran"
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
        CommandBrackets(logs, codec, NoPlacedForms, reads, { true }) {}.wrap(commands)

        val level = bareLevel()
        // Named by the selector for whoever runs it; nothing of it is asked but by the faked reading.
        val entity = unsafe.allocateInstance(ArmorStand::class.java) as ArmorStand
        val source = CommandSourceStack(
            Heard(accepts = true, informs = false),
            Vec3.ZERO,
            Vec2.ZERO,
            level,
            PermissionSet.ALL_PERMISSIONS,
            level.server,
            entity,
        )

        // Parsed as the server parses it, which alone lets `@s` through, and handed the sender the way the server does.
        fun run(words: String, node: CommandNode<*>) {
            seen.clear()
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
            (node.command as Command<CommandSourceStack>).run((parsed as CommandContext<CommandSourceStack>).copyFor(source))
        }

        run("data merge entity @s {Silent:1b}", merge)
        assertEquals(listOf("read CMD_DATA_MERGE", "ran", "filed CMD_DATA_MERGE"), seen)
        run("loot replace entity @s weapon.mainhand loot minecraft:empty", replace)
        assertEquals(listOf("read CMD_LOOT", "ran", "filed CMD_LOOT"), seen)
        fails = true
        run("data merge entity @s {Silent:1b}", merge)
        assertEquals(listOf("read CMD_DATA_MERGE", "ran"), seen)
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

    private fun answer(stack: CommandSourceStack) {
        stack.sendSuccess(Supplier { Component.literal("done") }, false)
        stack.sendFailure(Component.literal("no"))
        stack.sendFailure(Component.literal("plain"), false)
    }

    private class Heard(private val accepts: Boolean, private val informs: Boolean) : CommandSource {
        val words = ArrayList<String>()

        fun stack() = CommandSourceStack(this, Vec3.ZERO, Vec2.ZERO, none(), PermissionSet.NO_PERMISSIONS, Component.literal("me"), none())

        // Nothing asked here needs a world or a server.
        @Suppress("UNCHECKED_CAST")
        private fun <T> none(): T = null as T

        override fun sendSystemMessage(message: Component) {
            words += message.toString()
        }

        override fun acceptsSuccess() = accepts

        override fun acceptsFailure() = accepts

        override fun shouldInformAdmins() = informs

        override fun getBukkitSender(wrapper: CommandSourceStack): CommandSender = NullCommandSender.INSTANCE
    }

    private fun executorsUnder(node: CommandNode<*>): List<Command<*>> =
        listOfNotNull(node.command) + node.children.flatMap(::executorsUnder)
}
