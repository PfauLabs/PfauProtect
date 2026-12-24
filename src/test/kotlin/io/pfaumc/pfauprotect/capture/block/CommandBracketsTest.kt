package io.pfaumc.pfauprotect.capture.block

import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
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
import net.minecraft.network.chat.Component
import net.minecraft.server.commands.LootCommand
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import sun.misc.Unsafe
import java.util.UUID
import java.util.function.Supplier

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
        val brackets = CommandBrackets(logs, codec, NoPlacedForms) {}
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
    fun `a loot spawn is awaited until it answers or fails`() {
        // Ahead of the tree: building it needs the server bootstrapped.
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val building = CommandBuildContext.simple(FeatureFlags.VANILLA_SET)
        val commands = Commands.createVanilla(Commands.CommandSelection.DEDICATED, building, true)
        val spawn = commands.parseBox().dispatcher.root.getChild("loot")
            .getChild("spawn").getChild("targetPos").getChild("loot").getChild("loot_table")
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
        CommandBrackets(logs, codec, NoPlacedForms) {}.wrap(commands)

        val level = bareLevel()
        val source = CommandSourceStack(
            Heard(accepts = true, informs = false),
            Vec3.ZERO,
            Vec2.ZERO,
            level,
            PermissionSet.ALL_PERMISSIONS,
            Component.literal("console"),
            level.server,
        )
        // The server parses with a source of its own kind; the same words are parsed here and handed to its executor.
        val parsing = CommandDispatcher<CommandSourceStack>().also { LootCommand.register(it) }
        val words = "loot spawn 1 64 2 loot minecraft:empty"

        @Suppress("UNCHECKED_CAST") // whatever the tree is parsed with, its executors take a CommandSourceStack
        val bracketed = spawn.command as Command<CommandSourceStack>
        fun run() = bracketed.run(parsing.parse(words, source).context.build(words))

        run()
        val awaited = CommandBirths.awaited.single()
        assertEquals(Cause.CMD_LOOT, awaited.cause)
        assertEquals(LootCommand::class.java.name, awaited.command)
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

    // A level that only says which it is.
    private fun bareLevel(): ServerLevel {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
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
