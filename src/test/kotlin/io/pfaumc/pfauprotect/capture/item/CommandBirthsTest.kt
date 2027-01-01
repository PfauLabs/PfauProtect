package io.pfaumc.pfauprotect.capture.item

import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.model.Cause
import net.minecraft.world.level.levelgen.structure.BoundingBox
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CommandBirthsTest {
    private val here = UUID.randomUUID()
    private val there = UUID.randomUUID()

    private fun area(world: UUID, at: Int) =
        CommandBirths.Area(world, BoundingBox(at, 64, at, at + 3, 66, at + 3), Cause.CMD_CLONE_CONTAINER, alice)

    // A clone that moves writes where it copied from and where it copied to, in another world here: a torch left without
    // its wall in either is the command's.
    @Test
    fun `whatever a command writes is its own in each of its areas and only while it runs`() {
        CommandBirths.during(listOf(area(here, 0), area(there, 100))) {
            assertTrue(CommandBirths.writing(here, 3, 66, 3))
            assertTrue(CommandBirths.writing(there, 100, 64, 100))
            assertFalse(CommandBirths.writing(here, 100, 64, 100))
            assertFalse(CommandBirths.writing(there, 104, 64, 100))
            assertEquals(alice, CommandBirths.at(there, 104.9, 64.5, 101.0)?.actor, "a drop bounces a block's width off")
            assertNull(CommandBirths.at(there, 105.1, 64.5, 101.0))
        }
        assertFalse(CommandBirths.writing(there, 100, 64, 100))
        assertNull(CommandBirths.at(there, 101.0, 64.5, 101.0))
    }

    // The clone has not got there yet: what a player does in its way meanwhile is theirs.
    @Test
    fun `an area a clone is on its way to is nobody's until the clone itself writes it`() {
        val target = area(there, 100)
        CommandBirths.await(target)
        try {
            assertFalse(CommandBirths.writing(there, 100, 64, 100))
            assertNull(CommandBirths.at(there, 101.0, 64.5, 101.0))
        } finally {
            CommandBirths.written(target)
        }
    }

    // `/loot spawn` drops from its own class, in a task no thread is marked for: this class stands for it.
    @Test
    fun `an area awaited by another command is its own inside that command until patience runs out`() {
        fun loot(patience: Long) = CommandBirths.Area(
            there,
            BoundingBox(100, 64, 100, 100, 64, 100),
            Cause.CMD_LOOT,
            alice,
            javaClass.name,
            patience,
        )
        val gone = loot(-1)
        CommandBirths.await(gone)
        assertNull(CommandBirths.at(there, 100.5, 64.0, 100.5))
        val drops = loot(Long.MAX_VALUE)
        CommandBirths.await(drops)
        try {
            assertEquals(Cause.CMD_LOOT, CommandBirths.at(there, 100.5, 64.0, 100.5)?.cause)
            assertEquals(listOf(drops), CommandBirths.awaited.toList(), "what was given up on is dropped")
        } finally {
            CommandBirths.written(drops)
        }
    }

    // A grief of somebody's far away goes on while the clone waits for its region.
    @Test
    fun `what gives way far from where a command is due is not the command's`() {
        val due = CommandBirths.Area(there, BoundingBox(100, 64, 100, 103, 66, 103), Cause.CMD_CLONE_CONTAINER, alice, javaClass.name)
        CommandBirths.await(due)
        try {
            assertEquals(alice, CommandBirths.behind(there, 110, 90)?.actor)
            assertNull(CommandBirths.behind(there, 400, 100))
            assertNull(CommandBirths.behind(there, 100, 400))
            assertNull(CommandBirths.behind(here, 100, 100))
        } finally {
            CommandBirths.written(due)
        }
        CommandBirths.during(listOf(area(there, 100))) { assertEquals(alice, CommandBirths.behind(there, 400, 400)?.actor) }
    }

    // Two of them hop to one place at once, and which gets there first is not theirs to say.
    @Test
    fun `what drops where two authors' commands are due is nobody's`() {
        val due = listOf(alice, bob, alice).map {
            CommandBirths.Area(there, BoundingBox(100, 64, 100, 100, 64, 100), Cause.CMD_LOOT, it, javaClass.name)
        }
        fun named() = CommandBirths.at(there, 100.5, 64.0, 100.5)
        try {
            CommandBirths.await(due[0])
            CommandBirths.await(due[1])
            assertEquals(listOf(Cause.CMD_LOOT, null), listOf(named()?.cause, named()?.actor))
            CommandBirths.written(due[1])
            CommandBirths.await(due[2])
            assertEquals(alice, named()?.actor)
        } finally {
            due.forEach(CommandBirths::written)
        }
    }
}
