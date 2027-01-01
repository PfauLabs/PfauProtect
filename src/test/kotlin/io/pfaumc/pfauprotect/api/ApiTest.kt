package io.pfaumc.pfauprotect.api

import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.RegionScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.blockAt
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.command.LookupQuery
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
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.Hit
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.stub
import net.minecraft.core.UUIDUtil
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer

// A wait for another thread that never comes fails the test rather than hangs the run.
@Timeout(120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
internal class ApiTest : ApiFixture() {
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

    // Alice's stone, and another plugin that took it away or put dirt there instead. A sign it hung on the wall is the same sign.
    @Test
    fun `a block a plugin replaced and logged holds no item any more`() {
        val stays = mapOf(12 to (Blocks.STONE to Blocks.STONE), 13 to (Blocks.OAK_SIGN to Blocks.OAK_WALL_SIGN)) +
            mapOf(15 to (Blocks.POTTED_FERN to Blocks.POTTED_CACTUS), 16 to (Blocks.CAKE to Blocks.CANDLE_CAKE))
        // A pot with a plant in it is placed as no item, and is gone all the same.
        val goes = mapOf(10 to (Blocks.STONE to Blocks.AIR), 11 to (Blocks.STONE to Blocks.DIRT), 14 to (Blocks.POTTED_FERN to Blocks.AIR))
        for ((x, change) in goes + stays) {
            val (was, put) = change.toList().map { it.defaultBlockState().asBlockData() }
            val at = WorldBlock(world, x, 64, -3)
            log.submit(listOf(BlockChange(x, 64, -3, AIR, STONE, Cause.BLK_PLAYER_PLACE, longAgo, actor = alice)))
            heldAt(x, 64, -3, form)
            shared.setFormAt(at, form)
            api().logChange(bob, blockAt(world, x, 64, -3), was, put)
            drainBoth()

            val left = shared.holderEntries(at, now - 1, Long.MAX_VALUE).singleOrNull()
            val gone = x !in stays
            assertEquals(gone, shared.formAt(at) == null, "$put")
            assertEquals(if (gone) Triple(Cause.BLK_PLUGIN, -1, bob) else null, left?.let { Triple(it.cause, it.qty, it.actor) }, "$put")
        }
    }

    // Its own capture noted what the chest was put down as before another plugin told of it.
    @Test
    fun `a block put into water and told of by a plugin too keeps its item`() {
        val chest = Blocks.CHEST.defaultBlockState().asBlockData()
        for ((x, over) in listOf(20 to Blocks.WATER, 21 to Blocks.SHORT_GRASS)) {
            shared.setFormAt(WorldBlock(world, x, 64, -3), form)
            api().logChange(bob, blockAt(world, x, 64, -3), over.defaultBlockState().asBlockData(), chest)
            drainBoth()
            assertArrayEquals(form, shared.formAt(WorldBlock(world, x, 64, -3)), "$over")
        }
        // Grass somebody planted is gone with whatever a plugin puts in its place.
        val grass = Blocks.SHORT_GRASS.defaultBlockState().asBlockData()
        val planted = ItemFormCodec(shared.registries, ServerRegistries.access).encode(ItemStack(Items.SHORT_GRASS)).form
        for ((x, put) in listOf(22 to chest, 23 to Blocks.AIR.defaultBlockState().asBlockData())) {
            shared.setFormAt(WorldBlock(world, x, 64, -3), planted)
            api().logChange(bob, blockAt(world, x, 64, -3), grass, put)
            drainBoth()
            assertNull(shared.formAt(WorldBlock(world, x, 64, -3)), "$put")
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

    // Alice's cart and Bob's donkey: what each takes out of their own is no theft. Nobody is known to have put the third down.
    @Test
    fun `a withdrawal from a cart is a theft unless the taker brought it or tamed it`() {
        val cart = UUID.randomUUID()
        val donkey = UUID.randomUUID()
        val found = UUID.randomUUID()
        fun row(kind: EntityKind, uuid: UUID, by: UUID, was: ByteArray? = null, now: ByteArray? = null) = log.submit(
            listOf(
                EntityChange(
                    1, 64, 1, kind, Cause.ENTITY_CHANGED, "minecraft:chest_minecart", uuid, T0,
                    actor = by, before = was, after = now,
                ),
            ),
        )
        row(EntityKind.CREATED, cart, alice)
        val his = bytesOf(CompoundTag().apply { store("Owner", UUIDUtil.CODEC, bob) })
        row(EntityKind.CHANGED, donkey, bob, bytesOf(CompoundTag()), his)
        // He closed it since: his before and after.
        row(EntityKind.CHANGED, donkey, bob, his, his)
        log.drain()
        fun taken(from: UUID, by: UUID, qty: Int) = shared.submit(
            Transfer(
                Cause.CONTAINER_REMOVE, EntitySlot(from, 3), PlayerInv(by, 0), form, null, qty, T0 + 1_000,
                actor = by, spot = WorldBlock(world, 1, 64, 1),
            ),
        )
        // Before he tamed it, it was not his.
        shared.submit(Transfer(Cause.CONTAINER_REMOVE, EntitySlot(donkey, 3), PlayerInv(bob, 0), form, null, 30, T0 - 1_000, actor = bob))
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
        // Out of a dispenser it is hers who powered it, and his who had put that there.
        val dispensed = UUID.randomUUID()
        log.submit(listOf(BlockChange(3, 64, 3, AIR, "minecraft:dispenser", Cause.BLK_PLAYER_PLACE, T0 - 1, actor = bob)))
        log.drain()
        fun out(by: UUID, cart: UUID, x: Int) = shared.submit(
            Transfer(Cause.DISPENSER_EJECT, Container(world, x, 64, 3, 0), EntitySlot(cart, 16), form, null, 1, T0, actor = by),
        )
        out(alice, dispensed, x = 3)
        taken(dispensed, alice, 20)
        taken(dispensed, bob, 21)
        val hers = UUID.randomUUID()
        out(alice, hers, x = 4)
        taken(hers, bob, 22)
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
        assertEquals(setOf(2, 4, 5, 8, 22, 30), stolen.toSet())

        // Asked for around the place: a window's click names no place, and the cart that was opened there does.
        shared.submit(Transfer(Cause.QUICK_MOVE, EntitySlot(cart, 4), PlayerInv(bob, 0), form, null, 12, T0 + 1_000))
        // Thrown out of its window with Q, the item is in nobody's hands: whoever threw it took it.
        for ((by, qty) in listOf(bob to 13, alice to 14)) {
            val onGround = ItemEntityRef(UUID.randomUUID())
            shared.submit(Transfer(Cause.CONTAINER_THROW, EntitySlot(cart, 5), onGround, form, null, qty, T0 + 1_000, actor = by))
        }
        shared.drain()
        row(EntityKind.CHANGED, cart, bob)
        log.drain()
        val around = api().lookup(LookupRequest(world, 1, 64, 1, "a:steal r:3 #all"), null).answer().rows.map { it.amount }
        assertTrue(around.containsAll(listOf(12, 13)), "$around")
        assertTrue(around.none { it == 1 || it == 14 }, "$around")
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
        // Somebody's rollback close by, in the same second.
        log.submit(listOf(BlockChange(12, 64, -3, AIR, STONE, Cause.ROLLBACK, T0 + 20, actor = bob)))
        log.drain()
        moved(12, 4, T0 + 10)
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
        val told = both.refusal().message.orEmpty()
        assertTrue("player:" in told && "10,64" !in told, "a token must not come back as coordinates: $told")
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

    // The newer one never began: what is told of is again the older, as it ended in the meantime.
    @Test
    fun `a preview refused gives the status back to the one before as that one is by now`() {
        val ready = PreviewResult("ready", null, PreviewBlocks(1, 0, 0), 0, PreviewEntities(0, 0, 0, 0), 1_000 + 300_000)
        val hold = CountDownLatch(1)
        val started = LinkedBlockingQueue<(PreviewResult) -> Unit>()
        val api = api(
            ask = { _, _ -> started.isEmpty() || hold.await(30, TimeUnit.SECONDS) },
            playerOf = { online() },
            preview = { _, _, _, done -> started.put(done) },
            pendingSince = { 1_000 },
        )
        val older = api.preview(alice, at("r:5", since = T0))
        while (started.isEmpty()) Thread.onSpinWait()
        val newer = api.preview(alice, at("r:nowhere", since = T0))
        started.peek()(ready)
        assertEquals(ready, older.answer())
        assertEquals("running", api.previewStatus(alice).status)
        hold.countDown()
        assertEquals(PfauProtectException.REFUSED, newer.refusal().code)
        assertEquals(ready, api.previewStatus(alice))
    }

    // The second of three was refused while the first still read, and the third fell back to it.
    @Test
    fun `two previews refused one after the other give the status back to the one that is left`() {
        val ready = PreviewResult("ready", null, PreviewBlocks(1, 0, 0), 0, PreviewEntities(0, 0, 0, 0), 1_000 + 300_000)
        val gates = List(3) { CountDownLatch(1) }
        val asked = AtomicInteger()
        val started = LinkedBlockingQueue<(PreviewResult) -> Unit>()
        val api = api(
            ask = { _, _ -> gates.getOrNull(asked.getAndIncrement())?.await(30, TimeUnit.SECONDS) != false },
            playerOf = { online() },
            preview = { _, _, _, done -> started.put(done) },
            pendingSince = { 1_000 },
        )
        gates[0].countDown()
        val first = api.preview(alice, at("r:5", since = T0))
        val finish = started.poll(30, TimeUnit.SECONDS)!!
        val (second, third) = List(2) { i ->
            api.preview(alice, at("r:nowhere", since = T0)).also { while (asked.get() < i + 2) Thread.onSpinWait() }
        }
        gates[1].countDown()
        assertEquals(PfauProtectException.REFUSED, second.refusal().code)
        gates[2].countDown()
        assertEquals(PfauProtectException.REFUSED, third.refusal().code)
        assertEquals("running", api.previewStatus(alice).status)
        finish(ready)
        assertEquals(ready, first.answer())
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
            assertTrue(listOf("11", "64", "12").none { it in told }, told)
            val seen = api(ask = { _, _ -> true }).chatAs(ChatRequest(words = "u:Alice #all"), Access(alice)).answer()
            assertEquals("/pp tp 11 64 12 world", seen.lines.single().text)
        } finally {
            Settings.hideCoordinates = before
        }
    }

    // A plugin built against the jar before these got their last field makes them without it.
    @Test
    fun `what the api hands out can be made as before its newest fields`() {
        val int = Int::class.java
        val yes = Boolean::class.java
        val list = List::class.java
        LookupPage::class.java.getConstructor(list, int, yes, yes, list)
        ChatPage::class.java.getConstructor(list, int, yes)
        PreviewBlocks::class.java.getConstructor(int, int, int)
        PreviewEntities::class.java.getConstructor(int, int, int, int)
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
