package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.DIRT
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.GRASS
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.boxAround
import io.pfaumc.pfauprotect.capture.block.pagePayload
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.EventRef
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.Lookups
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.command.parseLookupQuery
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.senderInto
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.BlockCodec
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.MAX_REGION_RADIUS
import io.pfaumc.pfauprotect.storage.rawPut
import io.pfaumc.pfauprotect.stub
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

@ExtendWith(Vanilla::class)
class RollbackTest : PlannedRollbacks() {
    private val diamond = byteArrayOf(9)

    // Alice's dirt stair grew grass, which nobody answers for: the walk passes it and the dirt goes. Grass
    // that grew there before her, or where she never was, is no part of her rollback; Bob's stone on her
    // dirt still stops it.
    @Test
    fun `nature on a position being undone is walked past and a player still stops the walk`() {
        log.submit(listOf(BlockChange(1, 64, 1, DIRT, GRASS, Cause.BLK_GROW, T0)))
        log.submit(listOf(BlockChange(1, 64, 1, GRASS, AIR, Cause.BLK_PLAYER_BREAK, T0 + 1, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 2, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, DIRT, GRASS, Cause.BLK_GROW, T0 + 3)))
        log.submit(listOf(BlockChange(3, 64, 1, DIRT, GRASS, Cause.BLK_GROW, T0 + 3)))
        log.submit(listOf(BlockChange(5, 64, 1, AIR, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 2, actor = alice)))
        log.submit(listOf(BlockChange(5, 64, 1, DIRT, STONE, Cause.BLK_PLAYER_PLACE, T0 + 3, actor = bob)))
        log.drain()

        val planned = around(rollbackFilter(alice))
        val stair = positions(planned).associateBy { it.at.x }
        assertEquals(setOf(1, 5), stair.keys)
        assertEquals(listOf(DIRT to GRASS, AIR to DIRT, GRASS to AIR), stair.getValue(1).steps.map { it.before to it.after })
        assertEquals(GRASS, settle(GRASS, stair.getValue(1).steps).back?.before)
        assertTrue(settle(STONE, stair.getValue(5).steps).conflict)
    }

    // A storm burnt Alice's planks: the bolt is named on the row, and still it is nature the walk passes,
    // where Bob's fire stops it.
    @Test
    fun `a storm's fire on a position being undone is walked past like any nature`() {
        val planks = "minecraft:oak_planks"
        val fire = "minecraft:fire[age=3]"
        for ((x, by) in listOf(7 to LIGHTNING, 9 to bob)) {
            log.submit(listOf(BlockChange(x, 64, 1, AIR, planks, Cause.BLK_PLAYER_PLACE, T0 + 2, actor = alice)))
            log.submit(listOf(BlockChange(x, 64, 1, planks, fire, Cause.BLK_FIRE_BURN, T0 + 3, Confidence.INFERRED, actor = by)))
        }
        log.drain()

        val planned = around(rollbackFilter(alice))
        val steps = positions(planned).associate { it.at.x to it.steps.map { s -> s.before to s.after } }
        assertEquals(listOf(planks to fire, AIR to planks), steps.getValue(7))
        assertEquals(listOf(AIR to planks), steps.getValue(9))
    }

    // Alice took the poppy out of a pot and planted a cactus of her own in it: the poppy goes back into the pot, so she
    // owes one, and the cactus that goes with the undoing is that much less of what she owes of them.
    @Test
    fun `a plant taken out of a flower pot is owed by whoever took it`() {
        val codec = ItemFormCodec(shared.registries, ServerRegistries.access)
        val pot = "minecraft:flower_pot"
        for ((n, change) in listOf("minecraft:potted_poppy" to pot, pot to "minecraft:potted_cactus").withIndex()) {
            log.submit(listOf(BlockChange(1, 64, 1, change.first, change.second, Cause.BLK_PLAYER_USE, T0 + n, actor = alice)))
        }
        log.drain()
        val forms = listOf(Items.POPPY, Items.CACTUS).map { codec.encode(ItemStack(it)).form }
        forms.forEach { shared.submit(Transfer(Cause.INVENTORY_LOAD, Void, PlayerInv(alice, 0), it, null, 1, T0)) }
        shared.drain()
        val ids = forms.map { shared.forms.lookup(it) }

        val reader = RollbackReader(shared, logs, formOf = { item -> shared.forms.lookup(codec.encode(ItemStack(item)).form) })
        val planned = reader.around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, rollbackFilter(alice)) as Planned
        val plan = positions(planned).single()
        val tally = Tally()
        val decision = decide("minecraft:potted_cactus", null, { false }, plan)
        assertTrue(tally.count(plan, decision))
        tally.countChanged(plan, decision)
        assertEquals(mapOf(ids[0] to 1, ids[1] to -1), tally.traces.associate { it.formId to it.qty })
        // Standing as before her already, nothing is given back and nothing is owed.
        val again = Tally()
        assertFalse(again.count(plan, decide("minecraft:potted_poppy", null, { false }, plan)))
        assertTrue(again.traces.isEmpty())
    }

    // The grass under the griefer's block went to dirt a while after he put it down: taking his block away
    // brings the grass back. Grass that died under nothing of his stays as the world left it.
    @Test
    fun `grass gone to dirt under a block taken away comes back`() {
        log.submit(listOf(BlockChange(1, 65, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, GRASS, DIRT, Cause.BLK_FADE, T0 + 50)))
        log.submit(listOf(BlockChange(3, 64, 1, GRASS, DIRT, Cause.BLK_FADE, T0 + 50)))
        // Rolled back once: the planks are back, and the grass that died under them since is the world's.
        log.submit(listOf(BlockChange(1, 65, 5, "minecraft:oak_planks", AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 65, 5, AIR, "minecraft:oak_planks", Cause.ROLLBACK, T0 + 10)))
        log.submit(listOf(BlockChange(1, 64, 5, GRASS, DIRT, Cause.BLK_FADE, T0 + 60)))
        // Fire under the stone went out: a fade too, and never to be lit again.
        log.submit(listOf(BlockChange(1, 65, 3, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(
            listOf(
                BlockChange(
                    1,
                    64,
                    3,
                    "minecraft:fire[age=0,east=false,north=false,south=false,up=false,west=false]",
                    AIR,
                    Cause.BLK_FADE,
                    T0 + 50,
                ),
            ),
        )
        log.drain()

        val planned = around(rollbackFilter(alice))
        val at = positions(planned).associateBy { Triple(it.at.x, it.at.y, it.at.z) }
        assertEquals(setOf(Triple(1, 65, 1), Triple(1, 64, 1), Triple(1, 65, 3), Triple(1, 65, 5)), at.keys)
        assertEquals(GRASS, settle(DIRT, at.getValue(Triple(1, 64, 1)).steps).back?.before)
    }

    // The griefer planted a sapling and a stalk of bamboo; both grew on their own after. Taking the planting
    // away takes the tree with it, every block of the one event, and the stalk above the shoot.
    @Test
    fun `what grew out of a planting goes with it`() {
        val sapling = "minecraft:oak_sapling[stage=0]"
        val log0 = "minecraft:oak_log[axis=y]"
        val leaves = "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]"
        val bamboo = "minecraft:bamboo[age=0,leaves=none,stage=0]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, sapling, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(5, 64, 1, AIR, bamboo, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(
            listOf(
                BlockChange(1, 64, 1, sapling, log0, Cause.BLK_GROW, T0 + 50),
                BlockChange(1, 65, 1, AIR, log0, Cause.BLK_GROW, T0 + 50),
                BlockChange(2, 66, 1, AIR, leaves, Cause.BLK_GROW, T0 + 50),
            ),
        )
        log.submit(listOf(BlockChange(5, 65, 1, AIR, bamboo, Cause.BLK_GROW, T0 + 60)))
        log.submit(listOf(BlockChange(5, 66, 1, AIR, bamboo, Cause.BLK_GROW, T0 + 70)))
        log.submit(listOf(BlockChange(9, 65, 1, AIR, bamboo, Cause.BLK_GROW, T0 + 70)))
        log.drain()

        val planned = around(rollbackFilter(alice))
        val at = positions(planned).map { Triple(it.at.x, it.at.y, it.at.z) }.toSet()
        assertEquals(setOf(Triple(1, 64, 1), Triple(1, 65, 1), Triple(2, 66, 1), Triple(5, 64, 1), Triple(5, 65, 1), Triple(5, 66, 1)), at)
    }

    // Alice broke the door and put dirt in its place, grass grew on it, and a rollback cut short took the
    // grass away. Rolled back again, the door's lower half comes back: the earlier rollback's row is walked
    // past like nature, not taken for somebody's later change.
    @Test
    fun `an earlier rollback on a position being undone is walked past`() {
        val door = "minecraft:oak_door[half=lower]"
        log.submit(listOf(BlockChange(1, 64, 1, door, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 1, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, DIRT, GRASS, Cause.BLK_GROW, T0 + 2)))
        log.submit(listOf(BlockChange(1, 64, 1, GRASS, AIR, Cause.ROLLBACK, T0 + 3)))
        log.drain()

        val planned = around(rollbackFilter(alice))
        val settled = settle(AIR, steps(planned))
        assertEquals(door, settled.back?.before)
        assertFalse(settled.conflict)
    }

    // Alice's blast took the grass; the rollback put it back; the wall restored over it turned it to dirt.
    // That last is the world's own doing after the position was already put back, so a second rollback
    // has nothing to do here and must not dig the dirt up for grass again.
    @Test
    fun `nature after an earlier rollback is not walked past`() {
        log.submit(listOf(BlockChange(1, 64, 1, GRASS, AIR, Cause.BLK_TNT, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, GRASS, Cause.ROLLBACK, T0 + 1)))
        log.submit(listOf(BlockChange(1, 64, 1, GRASS, DIRT, Cause.BLK_FADE, T0 + 2)))
        log.drain()

        val planned = around(rollbackFilter(alice))
        val settled = settle(DIRT, steps(planned))
        assertNull(settled.back)
    }

    // Alice put the stone down before the window and broke it inside: rolled back from the window's start, the
    // position goes back to her own stone, and the preview has to say so. Bob's stone before the window, and
    // an earlier rollback's, are nobody's grief to warn about.
    @Test
    fun `a window opening on what the player left is counted for the warning`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        log.submit(listOf(BlockChange(2, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(2, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        log.submit(listOf(BlockChange(3, 64, 1, AIR, STONE, Cause.ROLLBACK, T0, actor = alice)))
        log.submit(listOf(BlockChange(3, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        log.submit(listOf(BlockChange(4, 64, 1, AIR, DIRT, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(4, 64, 1, DIRT, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        log.drain()

        val planned = around(rollbackFilter(alice), from = T0 + 50)
        assertEquals(4, planned.positions)
        assertEquals(2, RollbackReader(shared, logs).leftByThemBefore(listOf(planned), setOf(alice), T0 + 50))
    }

    // Bob's dynamite stood before the window, and Alice's blast set it off inside. A rollback of the place puts
    // the crater back, but not the dynamite: set again beside the fire or the trap that lit it, it goes off a
    // second time. Dynamite somebody broke by hand is only a block, and comes back.
    @Test
    fun `dynamite a blast or a fire set off is not put back`() {
        val tnt = "minecraft:tnt[unstable=false]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(3, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(4, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(
            listOf(
                BlockChange(1, 64, 1, tnt, AIR, Cause.BLK_TNT, T0 + 100, actor = alice),
                BlockChange(2, 64, 1, STONE, AIR, Cause.BLK_TNT, T0 + 100, actor = alice),
            ),
        )
        log.submit(listOf(BlockChange(3, 64, 1, tnt, AIR, Cause.BLK_FIRE_BURN, T0 + 100)))
        log.submit(listOf(BlockChange(4, 64, 1, tnt, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = alice)))
        // Alice broke the stone, put her dynamite in its place and set it off: the stone still comes back.
        log.submit(listOf(BlockChange(5, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 60, actor = alice)))
        log.submit(listOf(BlockChange(5, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0 + 70, actor = alice)))
        log.submit(listOf(BlockChange(5, 64, 1, tnt, AIR, Cause.BLK_TNT, T0 + 100, actor = alice)))
        // Straight into the place of what stood there, with no air between: a command, or a click into water or grass.
        val water = "minecraft:water[level=0]"
        val chest = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        for ((x, was) in listOf(6 to STONE, 7 to water, 8 to chest)) {
            log.submit(listOf(BlockChange(x, 64, 1, was, tnt, Cause.BLK_COMMAND, T0 + 60, actor = alice)))
            log.submit(listOf(BlockChange(x, 64, 1, tnt, AIR, if (x == 6) Cause.BLK_FIRE_BURN else Cause.BLK_TNT, T0 + 100, actor = alice)))
        }
        // Set off, and somebody put another there and built over it since: Bob's change stops it, and leaves no dynamite.
        log.submit(listOf(BlockChange(9, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 60, actor = alice)))
        log.submit(listOf(BlockChange(9, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0 + 70, actor = bob)))
        log.submit(listOf(BlockChange(9, 64, 1, tnt, AIR, Cause.BLK_TNT, T0 + 100, actor = alice)))
        // Lit twice over.
        log.submit(listOf(BlockChange(10, 64, 1, STONE, tnt, Cause.BLK_COMMAND, T0 + 60, actor = alice)))
        log.submit(listOf(BlockChange(10, 64, 1, tnt, AIR, Cause.BLK_TNT, T0 + 70, actor = alice)))
        log.submit(listOf(BlockChange(10, 64, 1, AIR, tnt, Cause.BLK_PLAYER_PLACE, T0 + 80, actor = alice)))
        log.submit(listOf(BlockChange(10, 64, 1, tnt, AIR, Cause.BLK_TNT, T0 + 100, actor = alice)))
        log.drain()

        val planned = positions(around(RowFilter(shared, LookupQuery(), emptyList(), emptyMap(), rollback = true), from = T0 + 50))
        assertTrue(planned.none { it.at.x in setOf(1, 3) }, "there is nothing to do for the dynamite")
        val back = planned.mapNotNull { p -> settle(AIR, p.steps, p.origin).back?.let { p.at.x to it.before } }.toMap()
        assertEquals(mapOf(2 to STONE, 4 to tnt, 5 to STONE, 6 to STONE, 7 to water, 8 to chest, 9 to STONE, 10 to STONE), back)

        val hers = positions(around(rollbackFilter(alice), from = T0 + 50)).filter { it.at.x == 9 }
        assertTrue(hers.all { settle(AIR, it.steps, it.origin).back == null }, "Bob's dynamite is not hers to give back")
        // The words leave out her own setting of it, and the stone she broke for it is still to come back.
        val words = Action.EXPLOSION.causes + Cause.BLK_PLAYER_BREAK
        val left = positions(around(rollbackFilter(alice, causes = words), from = T0 + 50)).single { it.at.x == 5 }
        assertEquals(STONE, settle(AIR, left.steps, left.origin).back?.before)
    }

    // Standing near a lever someone else pulled is a fact about where a player stood, not about what
    // they did, and a rollback of that player must not undo it.
    @Test
    fun `a user answers for what they did and never for having stood near`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(2, 64, 1, AIR, STONE, Cause.BLK_TNT, T0, Confidence.INFERRED, actor = alice)))
        log.submit(listOf(BlockChange(3, 64, 1, AIR, STONE, Cause.BLK_ENTITY_SWITCH, T0, Confidence.NEARBY, actor = alice)))
        log.submit(listOf(BlockChange(4, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.drain()
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 5, 64, 1, 0), PlayerInv(bob, 0), diamond, null, 1, T0))
        shared.drain()

        val planned = around(rollbackFilter(alice))
        assertTrue(positions(planned).none { it.refills.isNotEmpty() }, "Bob's theft is not refilled")
        assertEquals(setOf(1, 2), positions(planned).map { it.at.x }.toSet())
    }

    // A narrower rollback run after a wider one would otherwise find the first rollback's rows inside
    // its window and put the grief back.
    @Test
    fun `a rollback's own rows are left alone unless asked for`() {
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.ROLLBACK, T0 + 10, actor = bob)))
        log.drain()

        val plain = around(rollbackFilter())
        assertEquals(listOf(STONE, AIR), steps(plain).map { it.after })
        assertEquals(STONE, settle(STONE, steps(plain)).back?.before)
        assertEquals(emptyList<PositionPlan>(), positions(around(rollbackFilter(bob))), "bob's only row is the rollback")
        val undo = around(rollbackFilter(causes = Action.ROLLBACK.causes))
        assertEquals(listOf(STONE), steps(undo).map { it.after }, "only the rollback")
        assertEquals(AIR, settle(STONE, steps(undo)).back?.before, "undone, the grief stands again")
    }

    // A window that ends in the past: what came after it is somebody's later change, Alice's own included,
    // and it stops the position from being undone.
    @Test
    fun `a row after the window's end is a later change`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, STONE, DIRT, Cause.BLK_PLAYER_PLACE, T0 + 100, actor = alice)))
        log.drain()

        val settled = settle(DIRT, steps(around(rollbackFilter(alice), to = T0 + 50)))
        assertTrue(settled.conflict)
        assertNull(settled.back)
    }

    @Test
    fun `a rollback over more positions than one may write is refused`() {
        log.submit((1..3).map { BlockChange(it, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice) })
        log.drain()
        val limit = Settings.maxRollbackPositions
        try {
            Settings.maxRollbackPositions = 3
            assertEquals(3, around(rollbackFilter(alice)).positions)
            Settings.maxRollbackPositions = 2
            val refused = RollbackReader(shared, logs).around(world, boxAround(0, 64, 0, 15), 0, Long.MAX_VALUE, rollbackFilter(alice))
            assertEquals(3, (refused as Refused).positions)
        } finally {
            Settings.maxRollbackPositions = limit
        }
    }

    // Going ahead over part of the history would put back part of the place, so a row the read could not
    // decode refuses the rollback, and so does one naming a state the ledger does not know.
    @Test
    fun `a rollback over a row it cannot read is refused`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(2, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        logs.close(world)
        putUnreadableRows(torn = 1 to 1, unknown = 2 to 1, ts = T0 + 5)
        log = logs.open(world)

        val reader = RollbackReader(shared, logs)
        for (x in 1..2) {
            val reading = reader.at(world, setOf(WorldBlock(world, x, 64, 1)), Within(0..Long.MAX_VALUE), rollbackFilter())
            assertTrue(
                (reading as? Refused)?.reason?.contains("could not be read") == true,
                "at x=$x: ${(reading as? Refused)?.reason ?: "planned"}",
            )
        }
    }

    // Around a place the read goes by the chunk-time index: a row it finds there and cannot decode refuses as well.
    @Test
    fun `a rollback around a place over a row it cannot read is refused`() {
        log.submit(listOf(BlockChange(3, 64, 3, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        val row = log.windowAt(3, 64, 3, 0, Long.MAX_VALUE, 100).rows.single()
        logs.close(world)
        rawPut(
            dir.resolve("blocks").resolve(world.toString()),
            "rows",
            BlockCodec.key(3, 64, 3, row.timestamp, row.eventId, row.ordinal),
            ByteArray(0),
        )
        log = logs.open(world)

        val reading = RollbackReader(shared, logs).around(world, boxAround(3, 64, 3, 2), 0, Long.MAX_VALUE, rollbackFilter())
        assertTrue((reading as? Refused)?.reason?.contains("could not be read") == true, (reading as? Refused)?.reason ?: "planned")
    }

    @Test
    fun `an excluded player's blocks and postings are left out`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.submit(listOf(BlockChange(2, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 3, 64, 1, 0), PlayerInv(bob, 0), diamond, null, 1, T0))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 4, 64, 1, 0), PlayerInv(alice, 0), diamond, null, 1, T0))
        shared.drain()

        val filter = RowFilter(shared, LookupQuery(excluded = listOf("bob")), excludedPlayers = mapOf("bob" to bob), rollback = true)
        assertEquals(setOf(2, 4), positions(around(filter)).map { it.at.x }.toSet())
    }

    // A neighbour's shape goes back with what changed beside it, so a rollback narrowed to explosions takes
    // it along; undoing a rollback wrote none, and a lookup has one for every fence beside every change.
    @Test
    fun `a neighbour's shape row rides with a rollback and shows in a lookup only when asked`() {
        val shape = BlockRow(2, 64, 1, T0, 1, 0, Cause.BLK_SHAPE, 0, 0, actor = alice)
        fun keeps(query: LookupQuery, rollback: Boolean) = RowFilter(shared, query, emptyList(), emptyMap(), rollback).keeps(shape)

        assertTrue(keeps(LookupQuery(causes = Action.EXPLOSION.causes), rollback = true))
        assertTrue(keeps(LookupQuery(), rollback = true))
        assertFalse(keeps(LookupQuery(causes = Action.ROLLBACK.causes), rollback = true))
        assertFalse(keeps(LookupQuery(), rollback = false))
        assertFalse(keeps(LookupQuery(causes = Action.EXPLOSION.causes), rollback = false))
        assertTrue(keeps(LookupQuery(all = true), rollback = false))
        assertTrue(keeps(LookupQuery(causes = setOf(Cause.BLK_SHAPE)), rollback = false))
    }

    // A frame a creeper blew off is filed under the creeper, one that fell with its wall under a break: both
    // are an entity gone, and `-entity` takes both. The player the creeper went off at answers for it by name;
    // one who was only near does not.
    @Test
    fun `entity actions go by what became of the entity, and a creeper's target is rolled back by name`() {
        val blown = EntityRow(
            1, 64, 1, T0, 1, 0, EntityKind.REMOVED, Cause.BLK_CREEPER, "minecraft:item_frame", UUID.randomUUID(), Confidence.AGGRO, alice,
        )
        val fell = blown.copy(cause = Cause.ENTITY_BROKEN, confidence = Confidence.INFERRED)
        val placed = blown.copy(kind = EntityKind.CREATED, cause = Cause.PLACE_ENTITY_ITEM, confidence = Confidence.FACT)
        val undone = blown.copy(cause = Cause.ROLLBACK)
        fun keeps(words: String, row: EntityRow, users: Set<UUID> = emptySet()) =
            RowFilter(shared, parseLookupQuery(words), users.map { setOf(it) }, rollback = true).keeps(row)

        assertTrue(keeps("action:-entity", blown) && keeps("action:-entity", fell))
        assertFalse(keeps("action:-entity", placed))
        assertTrue(keeps("action:+entity", placed))
        assertTrue(keeps("action:entity", blown) && keeps("action:entity", placed))
        assertFalse(keeps("action:-entity", undone))
        assertTrue(keeps("action:explosion", blown))
        val popped = blown.copy(kind = EntityKind.TOTEM_POPPED, cause = Cause.TOTEM_CONSUME, type = "minecraft:player")
        assertTrue(keeps("action:pvp", popped) && keeps("action:-entity", popped))
        assertFalse(keeps("action:pvp", blown))

        assertTrue(keeps("", blown, setOf(alice)))
        assertFalse(keeps("", blown.copy(confidence = Confidence.NEARBY), setOf(alice)))
    }

    // A neighbour's chest emptied or block broken in the same second is somebody else's doing, not part of
    // the event.
    @Test
    fun `one event's rollback gives back only the blocks and slots where the event stood`() {
        log.submit(listOf(BlockChange(5, 64, 5, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice)))
        log.submit(listOf(BlockChange(7, 64, 5, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 1, actor = bob)))
        log.drain()
        val broken = Container(world, 5, 64, 5, 0)
        val neighbour = Container(world, 6, 64, 5, 0)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, broken, PlayerInv(alice, 0), diamond, null, 3, T0))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, neighbour, PlayerInv(bob, 0), diamond, null, 7, T0 + 1))
        shared.drain()
        val event = log.at(5, 64, 5, 0, Long.MAX_VALUE, limit = 10, reverse = false).single().eventId
        val filter = RowFilter(shared, LookupQuery(event = EventRef(event, 5, 64, 5, T0)), emptyList(), emptyMap(), rollback = true)

        val planned = positions(around(filter))
        assertEquals(listOf(WorldBlock(world, 5, 64, 5)), planned.map { it.at })
        assertEquals(listOf(WorldBlock(world, 5, 64, 5)), planned.filter { it.refills.isNotEmpty() }.map { it.at })

        // Narrowed to the container's own rows it leaves the block out, and is the same place all the same.
        val words = LookupQuery(event = EventRef(event, 5, 64, 5, T0), causes = Action.CONTAINER.causes)
        val slots = positions(around(RowFilter(shared, words, emptyList(), emptyMap(), rollback = true)))
        assertEquals(listOf(WorldBlock(world, 5, 64, 5)), slots.filter { it.refills.isNotEmpty() }.map { it.at })
    }

    // Bob broke Alice's shulker box and emptied her chest. `action:block` puts the box back with what its break
    // packed, not empty, and follows the box that fell out to take it back; the chest is a container action and
    // stays out of it.
    @Test
    fun `a block's rollback narrowed to blocks gives back what its break carried out`() {
        val box = WorldBlock(world, 5, 64, 5)
        log.submit(listOf(BlockChange(5, 64, 5, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = bob)))
        log.drain()
        shared.submit(Transfer(Cause.BLOCK_DROP, box, Void, diamond, null, 1, T0, actor = bob))
        shared.submit(
            Transfer(
                Cause.CONTAINER_BREAK_PACK,
                Container(world, 5, 64, 5, 0),
                Nested(UUID.randomUUID(), 0),
                diamond,
                null,
                16,
                T0,
                actor = bob,
            ),
        )
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 6, 64, 5, 0), PlayerInv(bob, 0), diamond, null, 3, T0))
        shared.drain()

        val planned = positions(around(rollbackFilter(bob, causes = Action.BLOCK.causes)))
        assertEquals(listOf(box to listOf(16)), planned.map { p -> p.at to p.refills.map { it.qty } })
        assertEquals(listOf(Cause.BLOCK_DROP), planned.single().gone.breaks.map { it.cause })
    }

    // Bob set the box down and broke it within the same second. `action:-block` keeps the break, and with it only
    // what the break moved: the unpacking at the placing is the placing's.
    @Test
    fun `what a block's other row moved stays out of a narrowed rollback`() {
        val owner = UUID.randomUUID()
        val slot = Container(world, 5, 64, 5, 0)
        log.submit(listOf(BlockChange(5, 64, 5, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0 - 500, actor = bob)))
        log.submit(listOf(BlockChange(5, 64, 5, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = bob)))
        log.drain()
        shared.submit(Transfer(Cause.CONTAINER_PLACE_UNPACK, Nested(owner, 0), slot, diamond, null, 16, T0 - 500, actor = bob))
        shared.submit(Transfer(Cause.CONTAINER_BREAK_PACK, slot, Nested(owner, 0), diamond, null, 16, T0, actor = bob))
        shared.drain()

        val planned = positions(around(rollbackFilter(bob, causes = Action.BLOCK_BREAK.causes)))
        assertEquals(listOf(16), planned.single().refills.map { it.qty })
    }

    // Bob set off a dispenser that put a cart down, and another whose cart is not in this rollback. `action:spawn` takes the
    // first away, so its item goes back; the other's, and what was thrown out as an item, stay as they are.
    @Test
    fun `a dispenser gets back what it put down when a narrowed rollback takes that away`() {
        val cart = UUID.randomUUID()
        val put = EntityChange(5, 64, 6, EntityKind.CREATED, Cause.PLACE_ENTITY_ITEM, "minecraft:minecart", cart, T0, actor = bob)
        log.submit(listOf(put))
        log.drain()
        fun out(slot: Int, to: Holder) =
            shared.submit(Transfer(Cause.DISPENSER_EJECT, Container(world, 5, 64, 5, slot), to, diamond, null, 1, T0, actor = bob))
        out(0, EntitySlot(cart, 16))
        out(1, EntitySlot(UUID.randomUUID(), 16))
        out(2, ItemEntityRef(UUID.randomUUID()))
        shared.drain()

        val planned = positions(around(rollbackFilter(bob, causes = Action.SPAWN.causes)))
        assertEquals(listOf(cart), planned.flatMap { p -> p.entities.map { it.uuid } })
        assertEquals(listOf(0), planned.flatMap { p -> p.refills.map { it.at.slot } })
        val broken = positions(around(rollbackFilter(bob, causes = Action.BLOCK.causes)))
        assertEquals(emptyList<Int>(), broken.flatMap { p -> p.refills.map { it.at.slot } })
    }

    // Bob turned the page and broke the lectern within the same second. `action:interact` keeps the turn alone, and
    // the book the break threw out is the break's to give back.
    @Test
    fun `a page turned beside a break does not bring back what the break threw out`() {
        val lectern = "minecraft:lectern[facing=south,has_book=true,powered=false]"
        val turned = BlockChange(
            5, 64, 5, lectern, lectern, Cause.BLK_LECTERN_PAGE, T0 - 500, actor = bob,
            payloadBefore = pagePayload(0), payloadAfter = pagePayload(1),
        )
        log.submit(listOf(turned))
        log.submit(listOf(BlockChange(5, 64, 5, lectern, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = bob)))
        log.drain()
        val fell = ItemEntityRef(UUID.randomUUID())
        shared.submit(Transfer(Cause.CONTAINER_BREAK_DROP, Container(world, 5, 64, 5, 0), fell, diamond, null, 1, T0, actor = bob))
        shared.drain()

        val page = positions(around(rollbackFilter(bob, causes = Action.INTERACT.causes)))
        assertEquals(emptyList<Int>(), page.flatMap { p -> p.refills.map { it.qty } })
        val whole = positions(around(rollbackFilter(bob, causes = Action.BLOCK_BREAK.causes)))
        assertEquals(listOf(1), whole.single().refills.map { it.qty })
    }

    // The second rollback of the same theft would mint the diamonds a second time.
    @Test
    fun `a slot posting already given back is not planned again`() {
        val chest = Container(world, 6, 64, 5, 3)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), diamond, null, 7, T0))
        shared.drain()
        val theft = shared.holderEntries(chest, 0, Long.MAX_VALUE).single()
        // The lead is who the diamonds are taken back from.
        assertEquals(
            listOf(7 to PlayerInv(alice, 0)),
            positions(around(rollbackFilter())).flatMap { p -> p.refills.map { it.qty to it.lead } },
        )
        shared.submit(Transfer(Cause.ROLLBACK, Void, chest, diamond, null, 7, T0 + 10, reverts = listOf(theft.ref)))
        shared.drain()

        val planned = around(rollbackFilter())
        assertTrue(planned.chunks.isEmpty(), "${positions(planned).map { it.at }}")
    }

    // An opening stands for what the chest held before a purge, not for anything done in the window: undone,
    // it would empty a chest nobody touched.
    @Test
    fun `a purge's opening balance and what was found in a slot are not rolled back`() {
        val chest = Container(world, 6, 64, 5, 0)
        shared.submit(Transfer(Cause.PURGE_OPENING, Void, chest, diamond, null, 5, T0))
        shared.submit(Transfer(Cause.INVENTORY_LOAD, Void, chest.copy(slot = 1), diamond, null, 5, T0))
        shared.drain()

        assertTrue(around(rollbackFilter()).chunks.isEmpty())
    }

    // A rollback undone and then both rolled back together by `action:rollback`: the blocks of the two
    // cancel out, so the slots have to as well. Skipping the first rollback's posting because the undo
    // gave it back would empty the chest the blocks leave standing.
    @Test
    fun `a rollback rolled back together with its undo moves nothing and marks both`() {
        val chest = Container(world, 6, 64, 5, 0)
        shared.submit(Transfer(Cause.ROLLBACK, chest, Void, diamond, null, 5, T0))
        shared.drain()
        val first = shared.holderEntries(chest, 0, Long.MAX_VALUE).single()
        shared.submit(Transfer(Cause.ROLLBACK, Void, chest, diamond, null, 5, T0 + 10, reverts = listOf(first.ref)))
        shared.drain()

        val planned = around(rollbackFilter(causes = Action.ROLLBACK.causes))
        val refills = planned.chunks.single().positions.single().refills
        // Moved out and in again, what somebody has taken since would be made anew.
        assertEquals(listOf(0 to 0, 0 to 0), refills.map { it.qty to it.undoes })
        val given = GivenBack()
        val tally = Tally()
        for (refill in refills) tally.giveBack(refill, null, null, given) { error("nothing moves") }
        assertEquals(refills.map { it.posting }, given.postings)
        assertTrue(tally.undid.isEmpty(), "nobody gets or pays anything for the two")
        val plain = around(rollbackFilter())
        assertTrue(plain.chunks.isEmpty(), "a rollback's rows are not touched unless named")
    }

    // Five were stolen and put back. The rollback of that rollback answers for the five; one that takes the theft along
    // answers for none, and one of the theft alone finds it given back.
    @Test
    fun `a posting put back by a rollback says how much of that rollback it undoes`() {
        val chest = Container(world, 6, 64, 5, 0)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), diamond, null, 5, T0))
        shared.drain()
        val theft = shared.holderEntries(chest, 0, Long.MAX_VALUE).single()
        shared.submit(Transfer(Cause.ROLLBACK, Void, chest, diamond, null, 5, T0 + 100, reverts = listOf(theft.ref)))
        shared.drain()
        fun undone(from: Long) = positions(around(rollbackFilter(causes = Action.ROLLBACK.causes + Cause.CONTAINER_REMOVE), from = from))
            .flatMap { p -> p.refills.map { it.qty to it.undoes } }.toSet()

        assertEquals(setOf(-5 to 5), undone(T0 + 50))
        assertEquals(setOf(0 to 0), undone(T0))
    }

    // Without a radius a player's history is found where it stands: the blocks they changed through the
    // block plane's index, and the chests they took from as the far ends of their own rows, however far
    // apart. Somebody else's rows at the same places are not theirs to undo.
    @Test
    fun `a player's rollback without a radius finds every place they touched`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 2, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = bob)))
        log.drain()
        val far = Container(world, 5000, 64, -5000, 2)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, far, PlayerInv(alice, 0), diamond, null, 3, T0))
        shared.drain()

        val reader = RollbackReader(shared, logs)
        val touched = reader.touchedBy(setOf(alice), 0, Long.MAX_VALUE)!!
        assertEquals(setOf(WorldBlock(world, 1, 64, 1), WorldBlock(world, 5000, 64, -5000)), touched.getValue(world))
        val spots = touched.getValue(world) + WorldBlock(world, 1, 64, 2)
        val planned = reader.at(world, spots, Within(0..Long.MAX_VALUE), rollbackFilter(alice))
            as Planned
        val positions = positions(planned).associateBy { it.at }
        assertEquals(setOf(WorldBlock(world, 1, 64, 1), WorldBlock(world, 5000, 64, -5000)), positions.keys)
        assertEquals(3, positions.getValue(WorldBlock(world, 5000, 64, -5000)).refills.single().qty)
    }

    // A throw out of somebody's chest touches no block and none of the thrower's slots: only the ledger's actor index
    // leads a rollback without a radius to that chest, and the chest gets its items back.
    @Test
    fun `a player's rollback without a radius finds the chest they threw out of`() {
        val far = Container(world, 5000, 64, -5000, 2)
        shared.submit(
            Transfer(
                Cause.CONTAINER_THROW, far,
                ItemEntityRef(UUID.randomUUID()),
                diamond, null, 3, T0, actor = alice, spot = WorldBlock(world, 5000, 64, -5000),
            ),
        )
        shared.drain()

        val reader = RollbackReader(shared, logs)
        val touched = reader.touchedBy(setOf(alice), 0, Long.MAX_VALUE)!!
        assertEquals(setOf(WorldBlock(world, 5000, 64, -5000)), touched.getValue(world))
        val planned = reader.at(world, touched.getValue(world), Within(0..Long.MAX_VALUE), rollbackFilter(alice)) as Planned
        assertEquals(3, positions(planned).single().refills.single().qty)
    }

    // A fall or a zombie killed the victim: nobody carried the drops off, so there is nobody to take them from.
    @Test
    fun `a death with no player behind it is not planned for give-back`() {
        val victim = UUID.randomUUID()
        log.submit(listOf(EntityChange(1, 64, 1, EntityKind.PLAYER_DIED, Cause.PLAYER_DIED, "minecraft:player", victim, T0)))
        log.submit(
            listOf(EntityChange(2, 64, 2, EntityKind.PLAYER_DIED, Cause.PLAYER_KILLED, "minecraft:player", victim, T0 + 1, actor = alice)),
        )
        log.drain()

        assertEquals(listOf(alice), around(rollbackFilter()).deaths.map { it.actor })
    }

    // The widest radius the config allows has to stay inside what the region read takes, wherever in
    // its chunk the centre falls.
    @Test
    fun `the widest radius the config allows is read rather than refused`() {
        val configured = Settings.maxRadius
        try {
            val widest = MAX_REGION_RADIUS
            Settings.maxRadius = widest
            // The centre whose square starts on a chunk's last block and so spans the most chunks.
            val centre = 15 + widest % 16
            val reading = RollbackReader(shared, logs).around(
                world,
                boxAround(centre, 64, centre, widest),
                0,
                Long.MAX_VALUE,
                RowFilter(shared, LookupQuery(all = true), emptyList(), emptyMap()),
            )
            assertTrue(reading is Planned)
            val said = ArrayList<String>()
            Lookups(stub(Plugin::class.java), shared, logs, ItemFormCodec(shared.registries, ServerRegistries.access))
                .report(senderInto(said), LookupTarget(world, centre, 64, centre, "here"), LookupQuery(radius = widest))
            val answer = said.single()
            assertTrue(answer.startsWith("PfauProtect") && "$widest" in answer && "$centre 64 $centre" in answer, answer)
        } finally {
            Settings.maxRadius = configured
        }
    }

    @Test
    fun `a world with no open base is refused`() {
        val refused = RollbackReader(shared, logs).around(
            UUID.randomUUID(),
            boxAround(0, 64, 0, 4),
            0,
            Long.MAX_VALUE,
            RowFilter(shared, LookupQuery(all = true), emptyList(), emptyMap()),
        )
        assertTrue(refused is Refused, "a world with no open base has nothing to roll back over")
    }

    // Alice poured lava from forty blocks over the house. Her rollback reaches it; a rollback of nobody in
    // particular keeps to the cube, so a build high above is not someone else's to lose.
    @Test
    fun `a rollback of named players reaches the whole height of its square`() {
        log.submit(listOf(BlockChange(2, 104, 2, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        val named = around(rollbackFilter(alice), column = true)
        assertEquals(listOf(WorldBlock(world, 2, 104, 2)), positions(named).map { it.at })
        assertTrue(positions(around(rollbackFilter(alice))).isEmpty())
    }

    // A busy hopper line in the same chunk filed more postings in the window than one rollback may undo. None of
    // them stand in Alice's box or are hers, so they cost the walk steps and never a place under the cap; the old
    // read of whole chunks counted them and refused every rollback there.
    @Test
    fun `others' postings in the chunk do not count against a small rollback's cap`() {
        val hopper = Container(world, 12, 64, 12, 0)
        val below = Container(world, 12, 63, 12, 0)
        for (batch in (0..MAX_ROLLBACK_ROWS).chunked(1000)) {
            for (i in batch) shared.submit(Transfer(Cause.HOPPER_PUSH, hopper, below, diamond, null, 1, T0 + i))
            shared.drain()
        }
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, 2, 64, 2, 0), PlayerInv(alice, 0), diamond, null, 1, T0))
        shared.drain()

        val lines = ArrayList<String>()
        Debug.sink = { lines += it }
        Debug.on = true
        val reading = try {
            RollbackReader(shared, logs).around(world, boxAround(2, 64, 2, 2).column(), 0, Long.MAX_VALUE, rollbackFilter(alice))
        } finally {
            Debug.on = false
        }
        val planned = reading as? Planned ?: throw AssertionError((reading as Refused).reason)
        assertEquals(listOf(WorldBlock(world, 2, 64, 2)), positions(planned).map { it.at })
        assertTrue(lines.any { "item plane: kept 1 postings" in it }, lines.joinToString("\n"))
        // And a rollback that would undo the line itself is refused, naming the plane in the answer and the
        // limit in the log.
        lines.clear()
        Debug.on = true
        val refused = try {
            RollbackReader(shared, logs).around(world, boxAround(12, 64, 12, 1), 0, Long.MAX_VALUE, rollbackFilter())
        } finally {
            Debug.on = false
        }
        assertTrue((refused as Refused).reason.startsWith("that window holds more item history"), refused.reason)
        assertTrue(lines.any { "refused: item history over the item rows cap" in it }, lines.joinToString("\n"))
    }

    // The rollback took Alice's dirt away, and Bob put his stone there the moment it was done: the dirt is written off
    // and his stone keeps its item.
    @Test
    fun `a block put down right after a rollback keeps its own item`() {
        val at = WorldBlock(world, 3, 64, 3)
        val dirt = byteArrayOf(3)
        val stone = byteArrayOf(1)
        shared.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(alice, 0), at, dirt, null, 1, T0))
        shared.setFormAt(at, dirt)
        shared.drain()

        val difference = rollbackDifference(world, alice, T0 + 100).apply { replaced += at }
        file(difference, emptyList(), log, shared, shared::submit)
        shared.setFormAt(at, stone)
        shared.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(bob, 0), at, stone, null, 1, T0 + 101))
        shared.drain()

        assertArrayEquals(stone, shared.formAt(at))
        val held = shared.holderEntries(at, 0, Long.MAX_VALUE).groupBy { it.itemFormId }.mapValues { (_, rows) -> rows.sumOf { it.qty } }
        assertEquals(mapOf(shared.forms.lookup(dirt) to 0, shared.forms.lookup(stone) to 1), held)
    }
}
