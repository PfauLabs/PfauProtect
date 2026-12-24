package io.pfaumc.pfauprotect.capture.block

import com.mojang.brigadier.Command
import com.mojang.brigadier.tree.CommandNode
import io.papermc.paper.brigadier.NullCommandSender
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.function.Supplier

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
