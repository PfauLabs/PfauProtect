package io.pfaumc.pfauprotect.api

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.RegionScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.blockAt
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.block.pagePayload
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.lookupsOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.ChatKind
import io.pfaumc.pfauprotect.storage.ChatLine
import io.pfaumc.pfauprotect.storage.ChatLog
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.Hit
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.block.Blocks
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

@ExtendWith(Vanilla::class)
class ApiTest : BothPlanes() {
    private val carol: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000c0")
    private val players = mapOf("Alice" to alice, "Bob" to bob, "Carol" to carol)
    private val form = byteArrayOf(3)
    private var chat: ChatLog? = null

    private fun api(
        ask: (Access, String) -> Boolean? = { _, _ -> true },
        playerOf: (UUID) -> Player? = { null },
        preview: (CommandSender, LookupTarget, LookupQuery, (PreviewResult) -> Unit) -> Unit = { _, _, _, _ -> },
        pendingSince: (UUID) -> Long? = { null },
        plugin: Plugin = stub(Plugin::class.java),
    ): Api {
        val names = players.entries.associate { (name, id) -> id to name }
        val lookups = lookupsOf(shared, logs, idOfName = players::get, nameOf = names::get)
        val log = chat ?: ChatLog(dir.resolve("chat")).also { chat = it }
        val changes = PluginChanges(logs, shared)
        return Api(plugin, lookups, log, changes, preview, pendingSince, playerOf, ask)
    }

    // The chat log writes on a thread of its own and has nothing to wait on but its close.
    private fun said(vararg lines: ChatLine) {
        ChatLog(dir.resolve("chat")).use { log -> lines.forEach(log::submit) }
    }

    @AfterEach
    fun closeChat() {
        chat?.close()
    }

    private fun <T> CompletableFuture<T>.answer(): T = get(30, TimeUnit.SECONDS)

    private fun CompletableFuture<*>.refusal(): PfauProtectException =
        assertThrows<ExecutionException> { answer() }.cause as PfauProtectException

    private fun at(words: String = "", since: Long? = null, until: Long? = null) = LookupRequest(world, 10, 64, -3, words, since, until)

    @Test
    fun `a lookup row says who did what to which thing where`() {
        log.submit(listOf(BlockChange(10, 64, -3, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        repeat(3) {
            log.submit(
                listOf(BlockChange(10, 64, -3, STONE, AIR, Cause.BLK_TNT, T0 + 1_000 + it, actor = bob, confidence = Confidence.INFERRED)),
            )
        }
        log.drain()

        val page = api().lookup(at(), null).answer()

        val (blasts, placed) = page.rows
        assertEquals(PlayerRef(bob, "Bob"), blasts.actor)
        assertEquals(
            listOf("removed", "blk_tnt", "inferred", "minecraft:stone", 3),
            listOf(blasts.action, blasts.cause, blasts.confidence, blasts.thing, blasts.repeats),
        )
        // A folded line is many events and has no one to roll back by.
        assertEquals(null, blasts.event)
        assertEquals(
            listOf("added", "blk_player_place", "fact", "player", 1),
            listOf(placed.action, placed.cause, placed.confidence, placed.actorKind, placed.repeats),
        )
        assertEquals(listOf(10, 64, -3), listOf(placed.x, placed.y, placed.z))
        assertTrue(placed.event!!.startsWith("event:"))
        assertFalse(page.more)
        assertTrue(page.complete)
    }

    // Alice's stone, and another plugin that took it away or put dirt there instead.
    @Test
    fun `a block a plugin replaced and logged holds no item any more`() {
        val stone = Blocks.STONE.defaultBlockState().asBlockData()
        for ((x, put) in listOf(10 to Blocks.AIR, 11 to Blocks.DIRT, 12 to Blocks.STONE)) {
            val at = WorldBlock(world, x, 64, -3)
            log.submit(listOf(BlockChange(x, 64, -3, AIR, STONE, Cause.BLK_PLAYER_PLACE, longAgo, actor = alice)))
            heldAt(x, 64, -3, form)
            shared.setFormAt(at, form)
            api().logChange(bob, blockAt(world, x, 64, -3), stone, put.defaultBlockState().asBlockData())
            drainBoth()

            val left = shared.holderEntries(at, now - 1, Long.MAX_VALUE).singleOrNull()
            val gone = put != Blocks.STONE
            assertEquals(gone, shared.formAt(at) == null, "$put")
            assertEquals(if (gone) Triple(Cause.BLK_PLUGIN, -1, bob) else null, left?.let { Triple(it.cause, it.qty, it.actor) }, "$put")
        }
    }

    @Test
    fun `since and until are a window of their own, not one beside time`() {
        log.submit(listOf(BlockChange(10, 64, -3, AIR, STONE, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(10, 64, -3, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 10_000, actor = bob)))
        log.drain()

        assertEquals(listOf("blk_player_break"), api().lookup(at(since = T0 + 5_000), null).answer().rows.map { it.cause })
        assertEquals(listOf("blk_player_place"), api().lookup(at(since = T0 - 1, until = T0 + 5_000), null).answer().rows.map { it.cause })
        assertEquals(PfauProtectException.REFUSED, api().lookup(at("t:1h", since = T0), null).refusal().code)
    }

    // Bob took from Alice's chest; Alice taking from her own is no theft, though Bob put his own there later.
    @Test
    fun `steal keeps only withdrawals from a chest somebody else placed`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, "minecraft:chest", Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, AIR, "minecraft:chest", Cause.BLK_PLAYER_PLACE, T0 + 3_000, actor = bob)))
        log.drain()
        val chest = Container(world, 1, 64, 1, 4)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), form, null, 2, T0 + 1_000, actor = bob))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), form, null, 1, T0 + 2_000, actor = alice))
        shared.drain()

        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "a:steal r:1"), null).answer().rows

        val taken = rows.single()
        assertEquals(PlayerRef(bob, "Bob"), taken.actor)
        assertEquals(listOf("removed", 2, 4), listOf(taken.action, taken.amount, taken.slot))
        assertEquals(
            listOf("container", 1, 64, 1),
            listOf(taken.container?.type, taken.container?.x, taken.container?.y, taken.container?.z),
        )
        assertEquals("inventory", taken.to?.type)
    }

    // Who put the chest down is not known, and its owner is as likely the taker as anybody.
    @Test
    fun `a withdrawal is no theft while the world's log is closed`() {
        val chest = Container(world, 1, 64, 1, 4)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), form, null, 1, T0 + 2_000, actor = alice))
        shared.drain()
        fun stolen() = api().lookup(LookupRequest(world, 1, 64, 1, "a:steal r:1"), null).answer().rows.map { it.amount }
        assertEquals(listOf(1), stolen(), "a chest nobody put down is the world's own")

        logs.close(world)

        assertEquals(emptyList<Int>(), stolen())
    }

    // The world's own chest was robbed and then broken: the oldest row there found a container, and who put it down is on no
    // record, but its loot was made in it.
    @Test
    fun `a theft from a generated chest is one after the chest was broken too`() {
        val single = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        val chest = Container(world, 1, 64, 1, 4)
        shared.submit(Transfer(Cause.LOOT_GENERATE, Void, chest, form, null, 3, T0))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), form, null, 1, T0 + 2_000, actor = bob))
        shared.drain()
        log.submit(listOf(BlockChange(1, 64, 1, single, AIR, Cause.BLK_PLAYER_BREAK, T0 + 3_000, actor = bob)))
        log.drain()

        assertEquals(listOf(1), api().lookup(LookupRequest(world, 1, 64, 1, "a:steal r:1"), null).answer().rows.map { it.amount })
    }

    // Nobody is near and the chunk is not loaded: the half asked of is known by its row for one of two.
    @Test
    fun `the other half of a double chest is read where the chunk is not loaded`() {
        val half = "minecraft:chest[facing=north,type=left,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, half, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        for ((x, n) in listOf(0 to 2, 1 to 1, 2 to 3)) {
            val chest = Container(world, x, 64, 1, 4)
            shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), form, null, n, T0 + 1_000L * n, actor = bob))
        }
        shared.drain()

        val away = stub(World::class.java, mapOf("isChunkLoaded" to false))
        val regions = stub(RegionScheduler::class.java, mapOf("execute" to { a: Array<out Any?> -> (a.last() as Runnable).run() }))
        val server = stub(Server::class.java, mapOf("getWorld" to away, "getRegionScheduler" to regions))
        val api = api(plugin = stub(Plugin::class.java, mapOf("getServer" to server)))
        val rows = api.lookup(LookupRequest(world, 1, 64, 1, "a:-container"), null).answer().rows
        assertEquals(listOf(3, 1), rows.map { it.amount })
    }

    // Alice turned the page and Bob turned it on; his turning was undone, hers was not.
    @Test
    fun `undoing one player's page leaves the other's unmarked`() {
        val lectern = "minecraft:lectern[facing=north,has_book=true,powered=false]"
        fun turned(from: Int, to: Int, cause: Cause, at: Long, by: UUID?) = BlockChange(
            1, 64, 1, lectern, lectern, cause, at, actor = by, payloadBefore = pagePayload(from), payloadAfter = pagePayload(to),
        )
        log.submit(listOf(turned(0, 1, Cause.BLK_LECTERN_PAGE, T0, alice)))
        log.submit(listOf(turned(1, 2, Cause.BLK_LECTERN_PAGE, T0 + 1_000, bob)))
        log.submit(listOf(turned(2, 1, Cause.ROLLBACK, T0 + 3_000, null)))
        log.drain()

        val rows = api().lookup(LookupRequest(world, 1, 64, 1, "a:interact r:1"), null).answer().rows
        assertEquals(mapOf(T0 to false, T0 + 1_000 to true), rows.associate { it.time to it.rolledBack })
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

    // Alice's cart and Bob's donkey: what each takes out of their own is no theft. Nobody is known to have put the third down.
    @Test
    fun `a withdrawal from a cart is a theft unless the taker brought it or tamed it`() {
        val cart = UUID.randomUUID()
        val donkey = UUID.randomUUID()
        val found = UUID.randomUUID()
        fun row(kind: EntityKind, uuid: UUID, by: UUID, was: ByteArray? = null, now: ByteArray? = null) = log.submit(
            listOf(EntityChange(1, 64, 1, kind, Cause.ENTITY_CHANGED, "minecraft:x", uuid, T0, actor = by, before = was, after = now)),
        )
        row(EntityKind.CREATED, cart, alice)
        row(EntityKind.CHANGED, donkey, bob, bytesOf(CompoundTag()), bytesOf(CompoundTag().apply { store("Owner", UUIDUtil.CODEC, bob) }))
        log.drain()
        fun taken(from: UUID, by: UUID, qty: Int) = shared.submit(
            Transfer(
                Cause.CONTAINER_REMOVE, EntitySlot(from, 3), PlayerInv(by, 0), form, null, qty, T0 + 1_000,
                actor = by, spot = WorldBlock(world, 1, 64, 1),
            ),
        )
        taken(cart, alice, 1)
        taken(cart, bob, 2)
        taken(donkey, bob, 3)
        taken(donkey, alice, 4)
        taken(found, alice, 5)
        // Put down from an item, it says itself whose it is; one whose row a purge took says nothing.
        val (boat, purged) = List(2) { UUID.randomUUID() }
        shared.submit(Transfer(Cause.PLACE_ENTITY_ITEM, PlayerInv(bob, 0), EntitySlot(boat, 16), form, null, 1, T0))
        shared.submit(Transfer(Cause.PURGE_OPENING, Void, EntitySlot(purged, 16), form, null, 1, T0))
        taken(boat, bob, 7)
        taken(boat, alice, 8)
        taken(purged, alice, 9)
        // Knocked out of a frame, it lies there: the frame's own row says whose that was.
        shared.submit(
            Transfer(
                Cause.CONTAINER_REMOVE, EntitySlot(UUID.randomUUID(), 0), ItemEntityRef(UUID.randomUUID()), form, null, 10, T0 + 1_000,
                actor = alice, spot = WorldBlock(world, 1, 64, 1),
            ),
        )
        // The crafting grid is a player's own.
        taken(alice, alice, 6)
        shared.drain()
        val stolen = listOf("Alice", "Bob").flatMap { name ->
            api().actorActions(LookupRequest(words = "u:$name a:steal"), null).answer().rows.map { it.amount }
        }
        assertEquals(setOf(2, 4, 5, 8), stolen.toSet())

        // Asked for around the place: a window's click names no place, and the cart that was opened there does.
        shared.submit(Transfer(Cause.QUICK_MOVE, EntitySlot(cart, 4), PlayerInv(bob, 0), form, null, 12, T0 + 1_000))
        shared.drain()
        row(EntityKind.CHANGED, cart, bob)
        log.drain()
        val around = api().lookup(LookupRequest(world, 1, 64, 1, "a:steal r:3 #all"), null).answer().rows.map { it.amount }
        assertTrue(12 in around, "$around")
        assertFalse(1 in around, "$around")
    }

    // Unknown to the server, `e:Stevee` would let a rollback take Steve's house with the rest.
    @Test
    fun `an exclude word that names nothing is refused`() {
        for (word in listOf("Stevee", "stnoe", "minecraft:stnoe")) {
            assertTrue(word in api().lookup(at("e:$word"), null).refusal().message.orEmpty(), word)
        }
        api().lookup(at("e:Alice,stone,creeper,minecraft:tnt,explosion"), null).answer()
    }

    @Test
    fun `a player's actions refuse words of one place`() {
        for (word in listOf("r:5", "at:1,2,3", "part:block", "p:Bob")) {
            val answer = api().actorActions(LookupRequest(words = "u:Alice $word"), null)
            assertEquals(PfauProtectException.REFUSED, answer.refusal().code, word)
        }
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
        assertTrue(true in marks(read + 20))
    }

    // One event, asked for by a console that stands elsewhere: its rows, the item that left where it was, and nothing else.
    @Test
    fun `an event is read where and when it was`() {
        log.submit(listOf(BlockChange(10, 64, -3, "minecraft:chest", AIR, Cause.BLK_CREEPER, T0, actor = alice)))
        log.submit(listOf(BlockChange(11, 64, -3, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 100, actor = bob)))
        log.drain()
        fun moved(x: Int, qty: Int, at: Long) =
            shared.submit(Transfer(Cause.CONTAINER_REMOVE, Container(world, x, 64, -3, 0), PlayerInv(bob, 0), form, null, qty, at))
        moved(10, 1, T0 + 10)
        moved(10, 2, T0 + 60_000)
        moved(11, 3, T0 + 10)
        shared.drain()
        val id = log.at(10, 64, -3, 0, Long.MAX_VALUE, limit = 1, reverse = true).single().eventId
        val rows = api().lookup(LookupRequest(world, 500, 64, 500, "event:$id@10,64,-3@$T0"), null).answer().rows
        assertEquals(setOf("blk_creeper", "container_remove"), rows.map { it.cause }.toSet())
        assertEquals(listOf(1), rows.filter { it.cause == "container_remove" }.map { it.amount })
        for (words in listOf("a:container", "amount:1", "r:global a:container")) {
            val narrowed = api().lookup(LookupRequest(world, 500, 64, 500, "event:$id@10,64,-3@$T0 $words"), null).answer().rows
            assertEquals(listOf("container_remove" to 1), narrowed.map { it.cause to it.amount }, words)
        }
        val both = api().lookup(LookupRequest(world, 500, 64, 500, "p:Bob event:$id@10,64,-3@$T0"), null)
        assertTrue("player:" in both.refusal().message.orEmpty())
    }

    // Folded, a thousand moves are one line: the next page has to read on past them, and the line counts them all.
    @Test
    fun `the pages of a player's hands read on past a long run`() {
        val chest = Container(world, 1, 64, 1, 0)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), byteArrayOf(9), null, 7, T0 - 500_000))
        repeat(1_000) {
            shared.submit(Transfer(Cause.PICKUP, ItemEntityRef(UUID(1, it.toLong())), PlayerInv(alice, 0), form, null, 1, T0 + it))
        }
        shared.drain()
        val page = api().lookup(LookupRequest(world, 1, 64, 1, "p:Alice limit:1"), null).answer()
        assertEquals(listOf(1_000), page.rows.map { it.repeats })
        assertTrue(page.more)
        val next = api().lookup(LookupRequest(world, 1, 64, 1, "p:Alice limit:1 page:2 asof:${page.asOf}"), null).answer()
        assertEquals(listOf(7), next.rows.map { it.amount })
    }

    // A purge takes a placement as soon as the position has a later row: here the chest's own break, long after.
    @Test
    fun `an owner's withdrawal is no theft once a purge took the placement`() {
        val single = "minecraft:chest[facing=north,type=single,waterlogged=false]"
        log.submit(listOf(BlockChange(1, 64, 1, AIR, single, Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.submit(listOf(BlockChange(1, 64, 1, single, AIR, Cause.BLK_PLAYER_BREAK, T0 + 3_000, actor = alice)))
        log.drain()
        assertEquals(1, log.purgeBefore(T0 + 500, dryRun = false).first)
        val chest = Container(world, 1, 64, 1, 4)
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), form, null, 1, T0 + 2_000, actor = alice))
        shared.drain()

        assertEquals(emptyList<Int>(), api().actorActions(LookupRequest(words = "u:Alice a:steal"), null).answer().rows.map { it.amount })
    }

    // A player's actions read a withdrawal from their own slots; beside other actions `steal` is one more of a list.
    @Test
    fun `a player's actions find a theft, and steal in a list leaves the others' rows`() {
        log.submit(listOf(BlockChange(1, 64, 1, AIR, "minecraft:chest", Cause.BLK_PLAYER_PLACE, T0, actor = alice)))
        log.drain()
        val chest = Container(world, 1, 64, 1, 4)
        // No actor: the taker is then whoever's slots the withdrawal went to.
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(bob, 0), form, null, 2, T0 + 1_000))
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, chest, PlayerInv(alice, 0), form, null, 1, T0 + 2_000))
        shared.drain()
        fun taken(words: String) = api().actorActions(LookupRequest(words = words), null).answer().rows.map { it.amount }

        assertEquals(listOf(2), taken("u:Bob a:steal"))
        assertEquals(emptyList<Int>(), taken("u:Alice a:steal"))
        assertEquals(listOf(1), taken("u:Alice a:-container,steal"))
        assertEquals(emptyList<Int>(), taken("u:Alice a:-block,steal"))
    }

    @Test
    fun `a player's actions come from every world, and a uuid names them as a name does`() {
        val other = UUID.fromString("00000000-0000-4000-8000-000000000002")
        val otherLog = logs.open(other)
        log.submit(listOf(BlockChange(1, 64, 1, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0, actor = alice)))
        log.submit(listOf(BlockChange(3, 64, 3, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 5, actor = bob)))
        otherLog.submit(listOf(BlockChange(2, 64, 2, STONE, AIR, Cause.BLK_PLAYER_BREAK, T0 + 10, actor = alice)))
        log.drain()
        otherLog.drain()

        val byName = api().actorActions(LookupRequest(words = "u:Alice #all"), null).answer().rows
        assertEquals(listOf(2, 1), byName.map { it.x })
        assertEquals(byName.map { it.x }, api().actorActions(LookupRequest(words = "u:$alice #all"), null).answer().rows.map { it.x })
    }

    // A&B is their fight whoever struck; a line of either with somebody else, or a word of chat, is not.
    @Test
    fun `the chat of a pair is their blows and deaths`() {
        said(
            ChatLine(T0, ChatKind.CHAT, alice, "hi"),
            ChatLine(T0 + 1, ChatKind.HIT, alice, "minecraft:iron_sword", "world", 1, 64, 1, Hit(bob, 6f, Confidence.FACT)),
            ChatLine(T0 + 2, ChatKind.HIT, bob, "", "world", 1, 64, 1, Hit(alice, 2f, Confidence.FACT)),
            ChatLine(T0 + 3, ChatKind.HIT, alice, "", "world", 1, 64, 1, Hit(carol, 1f, Confidence.FACT)),
        )
        log.submit(
            listOf(
                EntityChange(
                    1, 64, 1, EntityKind.PLAYER_DIED, Cause.PLAYER_KILLED, "minecraft:player", bob, T0 + 4,
                    actor = alice, via = "minecraft:iron_sword",
                ),
            ),
        )
        log.drain()

        val lines = api().chat(ChatRequest(words = "u:Alice&Bob #all"), null).answer().lines

        assertEquals(listOf("death", "hit", "hit"), lines.map { it.kind })
        val (death, back, first) = lines
        assertEquals(listOf(PlayerRef(alice, "Alice"), PlayerRef(bob, "Bob")), listOf(death.hit?.attacker, death.hit?.victim))
        assertEquals(listOf(bob, alice), listOf(back.hit?.attacker?.uuid, back.hit?.victim?.uuid))
        assertEquals(
            listOf(alice, bob, "minecraft:iron_sword"),
            listOf(first.hit?.attacker?.uuid, first.hit?.victim?.uuid, first.hit?.weapon),
        )
        assertEquals(
            listOf("death"),
            api().chat(ChatRequest(words = "u:Alice&Bob", kinds = setOf("death")), null).answer().lines.map { it.kind },
        )
        assertEquals(PfauProtectException.REFUSED, api().chat(ChatRequest(radius = 5), null).refusal().code)
    }

    @Test
    fun `a call for a player answers only as far as their permissions go`() {
        val asked = ArrayList<String>()
        val forbidden = api(ask = { _, permission ->
            asked += permission
            false
        }).lookup(at(), alice).refusal()
        assertEquals(PfauProtectException.FORBIDDEN, forbidden.code)
        assertEquals(listOf("pfauprotect.lookup"), asked)
        assertEquals(PfauProtectException.OFFLINE, api(ask = { _, _ -> null }).chat(ChatRequest(), alice).refusal().code)
        // Trusted code is asked nothing.
        api(ask = { _, _ -> error("asked") }).lookup(at(), null).answer()
    }

    @Test
    fun `a preview needs the rollback permission and the player online`() {
        val rollback = { _: Access, permission: String -> permission != "pfauprotect.rollback" }
        assertEquals(
            PfauProtectException.FORBIDDEN,
            api(ask = rollback, playerOf = { online() }).preview(alice, at("t:1h r:5")).refusal().code,
        )
        assertEquals(PfauProtectException.OFFLINE, api().preview(alice, at("t:1h r:5")).refusal().code)
    }

    // What the preview reads comes back as counts, and stays the status only while it waits for apply.
    @Test
    fun `a preview answers its counts and its status lapses with it`() {
        var pending: Long? = 1_000
        val ready = PreviewResult("ready", null, PreviewBlocks(4, 1, 2), 3, PreviewEntities(0, 0, 0, 0), 1_000 + 300_000)
        var asked: LookupQuery? = null
        val api = api(
            playerOf = { online() },
            preview = { _, target, query, done ->
                asked = query
                assertEquals(world, target.world)
                done(ready)
            },
            pendingSince = { pending },
        )

        assertEquals(ready, api.preview(alice, at("r:5", since = T0)).answer())
        assertEquals(T0, asked?.fromMillis)
        assertEquals(ready, api.previewStatus(alice))
        pending = null
        assertEquals("none", api.previewStatus(alice).status)
        assertEquals("none", api.previewStatus(bob).status)
    }

    // Four wide reads hold every thread there is, and the preview waits its turn. One refused leaves the one before.
    @Test
    fun `a preview still waiting its turn is running, not the one before`() {
        val ready = PreviewResult("ready", null, PreviewBlocks(1, 0, 0), 0, PreviewEntities(0, 0, 0, 0), 1_000 + 300_000)
        val hold = CountDownLatch(1)
        val api = api(
            ask = { access, _ -> access.player == alice || hold.await(30, TimeUnit.SECONDS) },
            playerOf = { online() },
            preview = { _, _, _, done -> done(ready) },
            pendingSince = { 1_000 },
        )
        assertEquals(ready, api.preview(alice, at("r:5", since = T0)).answer())
        assertEquals(PfauProtectException.REFUSED, api.preview(alice, at("r:nowhere", since = T0)).refusal().code)
        assertEquals(ready, api.previewStatus(alice))

        val wide = List(4) { api.lookup(at(), bob) }
        val asked = api.preview(alice, at("r:5", since = T0))
        assertEquals("running", api.previewStatus(alice).status)
        hold.countDown()
        assertEquals(ready, asked.answer())
        wide.forEach { it.answer() }
    }

    // The status is the newest preview's, even when an older one asked just before finishes after it.
    @Test
    fun `an older preview finishing late leaves the newer one's status`() {
        val ready = PreviewResult("ready", null, PreviewBlocks(1, 0, 0), 0, PreviewEntities(0, 0, 0, 0), 1_000 + 300_000)
        val started = LinkedBlockingQueue<(PreviewResult) -> Unit>()
        val api = api(playerOf = { online() }, preview = { _, _, _, done -> started.put(done) }, pendingSince = { 1_000 })

        val older = api.preview(alice, at("r:5", since = T0))
        val finishOlder = started.poll(30, TimeUnit.SECONDS)!!
        val newer = api.preview(alice, at("r:5", since = T0))
        started.poll(30, TimeUnit.SECONDS)!!(ready)
        finishOlder(PreviewResult("refused", "late"))

        assertEquals("refused", older.answer().status)
        assertEquals(ready, newer.answer())
        assertEquals(ready, api.previewStatus(alice))
    }

    @Test
    fun `a chat line and a death carry a place token, not coordinates, for a caller who may not read them`() {
        said(ChatLine(T0 + 1, ChatKind.HIT, alice, "", "world", 1, 64, 1, Hit(bob, 6f, Confidence.FACT)))
        log.submit(
            listOf(EntityChange(2, 64, 2, EntityKind.PLAYER_DIED, Cause.PLAYER_KILLED, "minecraft:player", bob, T0 + 4, actor = alice)),
        )
        log.drain()
        val before = Settings.hideCoordinates
        Places.useKey(ByteArray(32) { it.toByte() })
        Settings.hideCoordinates = true
        try {
            val blind = api(ask = { _, permission -> permission != "pfauprotect.coordinates" }).apply { worldIdOf = { world } }
            val (death, hit) = blind.chatAs(ChatRequest(words = "u:Alice&Bob #all"), Access(alice)).answer().lines
            assertEquals(Places.encode(world, 2, 64, 2), death.place)
            assertEquals(Places.encode(world, 1, 64, 1), hit.place)
            assertTrue(listOf(death, hit).all { it.world == null && it.x == null && it.y == null && it.z == null })
        } finally {
            Settings.hideCoordinates = before
        }
    }

    @Test
    fun `a teleport typed in a command keeps its numbers from a caller who may not read coordinates`() {
        said(ChatLine(T0 + 1, ChatKind.COMMAND, alice, "/pp tp 11 64 12 world", "world", 1, 64, 1))
        val before = Settings.hideCoordinates
        Settings.hideCoordinates = true
        try {
            val blind = api(ask = { _, permission -> permission != "pfauprotect.coordinates" }).apply { worldIdOf = { world } }
            val told = blind.chatAs(ChatRequest(words = "u:Alice #all"), Access(alice)).answer().lines.single().text
            assertFalse("11" in told, told)
            val seen = api(ask = { _, _ -> true }).chatAs(ChatRequest(words = "u:Alice #all"), Access(alice)).answer()
            assertEquals("/pp tp 11 64 12 world", seen.lines.single().text)
        } finally {
            Settings.hideCoordinates = before
        }
    }

    // An online player whose own thread runs what is given to it at once.
    private fun online(): Player {
        val task = stub(ScheduledTask::class.java)
        val scheduler = stub(
            EntityScheduler::class.java,
            mapOf(
                "run" to { args: Array<out Any?> ->
                    @Suppress("UNCHECKED_CAST")
                    (args[1] as Consumer<ScheduledTask>).accept(task)
                    task
                },
            ),
        )
        return stub(Player::class.java, mapOf("getScheduler" to scheduler))
    }
}
