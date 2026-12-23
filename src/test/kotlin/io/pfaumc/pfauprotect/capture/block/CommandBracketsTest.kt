package io.pfaumc.pfauprotect.capture.block

import com.mojang.brigadier.Command
import com.mojang.brigadier.tree.CommandNode
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.NoPlacedForms
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.disabledPlugin
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.Commands
import net.minecraft.world.flag.FeatureFlags
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        val brackets = CommandBrackets(disabledPlugin(), logs, codec, NoPlacedForms) {}
        fun executors() = listOf("setblock", "fill", "clone", "place").flatMap { listOf(it, "minecraft:$it") }
            .associateWith { executorsUnder(commands.parseBox().dispatcher.root.getChild(it)) }

        val vanilla = executors()
        assertEquals(emptyList<String>(), brackets.wrap(commands))
        for ((name, bracketed) in executors()) {
            assertTrue(bracketed.isNotEmpty(), name)
            assertEquals(vanilla.getValue(name).size, bracketed.size, name)
            assertTrue(bracketed.none { it in vanilla.getValue(name) }, name)
        }
    }

    private fun executorsUnder(node: CommandNode<*>): List<Command<*>> =
        listOfNotNull(node.command) + node.children.flatMap(::executorsUnder)
}
