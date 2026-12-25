package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.api.ApiFixture
import io.pfaumc.pfauprotect.api.LookupRequest
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.pagePayload
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityChange
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal class MarksTest : ApiFixture() {
    // Alice turned the page and Bob turned it on; his turning was undone, hers was not.
    @Test
    fun `undoing one player's page leaves the other's unmarked`() {
        val lectern = "minecraft:lectern[facing=north,has_book=true,powered=false]"
        // Within one millisecond the events say which came first.
        for ((x, gap) in listOf(1 to 1_000L, 10 to 0L)) {
            fun turned(from: Int, to: Int, cause: Cause, at: Long, by: UUID?) = log.submit(
                listOf(
                    BlockChange(
                        x, 64, 1, lectern, lectern, cause, at,
                        actor = by, payloadBefore = pagePayload(from), payloadAfter = pagePayload(to),
                    ),
                ),
            )
            turned(0, 1, Cause.BLK_LECTERN_PAGE, T0, alice)
            turned(1, 2, Cause.BLK_LECTERN_PAGE, T0 + gap, bob)
            turned(2, 1, Cause.ROLLBACK, T0 + 3_000, null)
            log.drain()

            val rows = api().lookup(LookupRequest(world, x, 64, 1, "a:interact r:1"), null).answer().rows
            assertEquals(mapOf("Alice" to false, "Bob" to true), rows.associate { it.actor?.name to it.rolledBack }, "$gap")
        }
    }

    // A chest filled twice by a command has nothing written in it to tell one filling from the other by.
    @Test
    fun `a chest emptied again by a rollback marks every command that filled it`() {
        val chest = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        fun tag(name: String?) = CompoundTag().apply { name?.let { putString("CustomName", it) } }.let(::bytesOf)
        fun named(from: String?, to: String?, cause: Cause, at: Long) =
            BlockChange(1, 64, 1, chest, chest, cause, at, actor = alice, payloadBefore = tag(from), payloadAfter = tag(to))
        log.submit(listOf(named(null, "a", Cause.BLK_COMMAND, T0)))
        log.submit(listOf(named("a", "b", Cause.BLK_COMMAND, T0 + 1_000)))
        log.submit(listOf(named("b", null, Cause.ROLLBACK, T0 + 3_000)))
        log.drain()

        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).answer().rows
        assertEquals(mapOf(T0 to true, T0 + 1_000 to true), rows.filter { it.time < T0 + 3_000 }.associate { it.time to it.rolledBack })
    }

    // Three breaks of one stone, the last alone rolled back, then that rollback undone.
    @Test
    fun `a rollback marks what it put back and no older row, and none once it is undone`() {
        fun change(from: String, to: String, cause: Cause, at: Long, by: UUID?) =
            log.submit(listOf(BlockChange(1, 64, 1, from, to, cause, at, actor = by)))
        fun marks() = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).also { log.drain() }.answer().rows
            .filter { it.cause != "rollback" }.associate { it.time - T0 to it.rolledBack }
        change(STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, alice)
        change(AIR, STONE, Cause.BLK_PLAYER_PLACE, T0 + 1_000, alice)
        change(STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 2_000, bob)
        // Bob's own cobblestone in the hole found it as no rollback left it, and went with the break all the same.
        change(AIR, "minecraft:cobblestone", Cause.BLK_PLAYER_PLACE, T0 + 3_000, bob)
        change("minecraft:cobblestone", STONE, Cause.ROLLBACK, T0 + 4_000, carol)
        log.drain()
        assertEquals(mapOf(0L to false, 1_000L to false, 2_000L to true, 3_000L to true), marks())

        change(STONE, "minecraft:cobblestone", Cause.ROLLBACK, T0 + 5_000, carol)
        log.drain()
        assertEquals(setOf(false), marks().values.toSet())

        change("minecraft:cobblestone", STONE, Cause.ROLLBACK, T0 + 6_000, carol)
        log.drain()
        assertEquals(mapOf(0L to false, 1_000L to false, 2_000L to true, 3_000L to true), marks())
    }

    // Alice dyed the sheep and named it, Bob killed it: brought back, only the killing is undone. Then all of it is.
    @Test
    fun `a rollback of a killing leaves what somebody else did to the mob unmarked`() {
        val sheep = UUID.randomUUID()
        fun tag(n: Int) = bytesOf(CompoundTag().apply { putInt("Color", n) })
        fun row(kind: EntityKind, cause: Cause, at: Long, by: UUID?, before: Int? = null, after: Int? = null) = log.submit(
            listOf(
                EntityChange(
                    1, 64, 1, kind, cause, "minecraft:sheep", sheep, at,
                    actor = by, before = before?.let(::tag), after = after?.let(::tag),
                ),
            ),
        )
        fun marks() = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).answer().rows
            .filter { it.cause != "rollback" }.sortedBy { it.time }.map { it.rolledBack }
        row(EntityKind.CHANGED, Cause.ENTITY_CHANGED, T0, alice, 1, 2)
        row(EntityKind.CHANGED, Cause.ENTITY_CHANGED, T0 + 1_000, bob, 2, 3)
        row(EntityKind.REMOVED, Cause.ENTITY_KILLED, T0 + 2_000, bob, 3)
        // One of before the rows said as what it was brought back: only the killing is known to be undone.
        row(EntityKind.CREATED, Cause.ROLLBACK, T0 + 3_000, carol)
        log.drain()
        assertEquals(listOf(false, false, true), marks())

        row(EntityKind.REMOVED, Cause.ROLLBACK, T0 + 4_000, carol, 2)
        log.drain()
        assertEquals(listOf(false, false, false), marks())

        row(EntityKind.CREATED, Cause.ROLLBACK, T0 + 5_000, carol, after = 1)
        log.drain()
        assertEquals(listOf(true, true, true), marks())
    }

    // Alice sheared the sheep and Bob dyed it; only the dye is undone, and asked about Alice alone the answer is the same.
    @Test
    fun `what somebody did to a mob is judged by its whole story whoever is asked about`() {
        val sheep = UUID.randomUUID()
        fun tag(sheared: Boolean, color: Int) = CompoundTag().apply {
            putBoolean("Sheared", sheared)
            putInt("Color", color)
        }.let(::bytesOf)
        fun row(cause: Cause, at: Long, by: UUID, was: ByteArray, now: ByteArray) {
            val kind = EntityKind.CHANGED
            log.submit(listOf(EntityChange(1, 64, 1, kind, cause, "minecraft:sheep", sheep, at, actor = by, before = was, after = now)))
        }
        row(Cause.ENTITY_CHANGED, T0, alice, tag(false, 1), tag(true, 1))
        row(Cause.ENTITY_CHANGED, T0 + 1_000, bob, tag(true, 1), tag(true, 2))
        row(Cause.ROLLBACK, T0 + 2_000, carol, tag(true, 2), tag(true, 1))
        log.drain()
        fun marks(who: String) = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 u:$who"), null).answer().rows.map { it.rolledBack }
        assertEquals(listOf(false) to listOf(true), marks("Alice") to marks("Bob"))

        // Undone, and then done for both of them: the row says how far back it went.
        row(Cause.ROLLBACK, T0 + 3_000, carol, tag(true, 1), tag(true, 2))
        row(Cause.ROLLBACK, T0 + 4_000, carol, tag(true, 2), tag(false, 1))
        log.drain()
        assertEquals(listOf(true) to listOf(true), marks("Alice") to marks("Bob"))
    }

    // Alice struck the donkey and then sheared it of its name; Bob put a stack into it since, which the rollback laid in again.
    @Test
    fun `a rollback of a mob is known by its health and whatever others put into it`() {
        val donkey = UUID.randomUUID()
        fun tag(health: Float, name: String?, held: Boolean) = CompoundTag().apply {
            putFloat("Health", health)
            name?.let { putString("CustomName", it) }
            if (held) put("Items", ListTag().apply { add(CompoundTag().apply { putInt("Slot", 1) }) })
        }.let(::bytesOf)
        fun row(cause: Cause, at: Long, by: UUID, was: ByteArray, now: ByteArray) {
            val kind = EntityKind.CHANGED
            log.submit(listOf(EntityChange(1, 64, 1, kind, cause, "minecraft:donkey", donkey, at, actor = by, before = was, after = now)))
        }
        // Struck by Bob as well, before it healed: that blow stands.
        row(Cause.ENTITY_HURT, T0 - 1_000, bob, tag(20f, "Old", false), tag(15f, "Old", false))
        row(Cause.ENTITY_CHANGED, T0, bob, tag(20f, "Old", false), tag(20f, "Ia", false))
        row(Cause.ENTITY_HURT, T0 + 1_000, alice, tag(20f, "Ia", false), tag(12f, "Ia", false))
        row(Cause.ENTITY_CHANGED, T0 + 2_000, alice, tag(12f, "Ia", false), tag(12f, null, false))
        row(Cause.ROLLBACK, T0 + 3_000, carol, tag(12f, null, true), tag(20f, "Ia", true))
        log.drain()
        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).answer().rows
        assertEquals(listOf(false, false, true, true), rows.filter { it.cause != "rollback" }.sortedBy { it.time }.map { it.rolledBack })
    }

    // Kept by a build that wrote them otherwise, one of its snapshots does not read any more.
    @Test
    fun `a snapshot that does not read costs a mob its mark and nothing else`() {
        val donkey = UUID.randomUUID()
        fun row(cause: Cause, at: Long, was: ByteArray, now: ByteArray) {
            val kind = EntityKind.CHANGED
            log.submit(listOf(EntityChange(1, 64, 1, kind, cause, "minecraft:donkey", donkey, at, actor = bob, before = was, after = now)))
        }
        row(Cause.ENTITY_HURT, T0, byteArrayOf(10, 0), byteArrayOf(10, 0))
        row(Cause.ROLLBACK, T0 + 1_000, bytesOf(CompoundTag()), bytesOf(CompoundTag().apply { putFloat("Health", 20f) }))
        log.drain()
        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).answer().rows
        assertEquals(listOf(false, false), rows.map { it.rolledBack })
    }

    // A chest with a name: the name is on every row, and tells no filling from another.
    @Test
    fun `every command that filled a named chest is marked`() {
        val chest = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        val tag = bytesOf(CompoundTag().apply { putString("CustomName", "Store") })
        fun filled(cause: Cause, at: Long) =
            log.submit(listOf(BlockChange(1, 64, 1, chest, chest, cause, at, actor = alice, payloadBefore = tag, payloadAfter = tag)))
        filled(Cause.BLK_COMMAND, T0)
        filled(Cause.BLK_COMMAND, T0 + 1_000)
        filled(Cause.ROLLBACK, T0 + 2_000)
        log.drain()
        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "r:1 #all"), null).answer().rows
        assertEquals(listOf(true, true), rows.filter { it.cause != "rollback" }.map { it.rolledBack })
    }

    // What was given back after the first page was read is not given back on its second.
    @Test
    fun `a page read as of a moment keeps its marks while a rollback runs`() {
        val chest = Container(world, 10, 64, -3, 0)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), form, null, 4, T0))
        shared.drain()
        val read = checkNotNull(api().lookup(at(), null).answer().asOf)
        val theft = shared.holderEntries(chest, 0, Long.MAX_VALUE).single()
        shared.submit(Transfer(Cause.ROLLBACK, Void, chest, form, null, 4, read + 10, reverts = listOf(theft.ref)))
        shared.drain()
        fun marks(asOf: Long) = api().lookup(at("asof:$asOf"), null).answer().rows.map { it.rolledBack }
        assertEquals(listOf(false), marks(read))
        assertTrue(true in marks(read + 3_600_000))
    }
}
