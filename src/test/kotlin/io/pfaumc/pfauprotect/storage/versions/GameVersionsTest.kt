package io.pfaumc.pfauprotect.storage.versions

import io.pfaumc.pfauprotect.OneLedger
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.ByteWriter
import io.pfaumc.pfauprotect.storage.FormKey
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.RegistryNamespace
import io.pfaumc.pfauprotect.storage.RocksItemLog
import io.pfaumc.pfauprotect.world
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.Tag
import net.minecraft.nbt.TagParser
import net.minecraft.world.item.ItemStack
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

private const val V26_2 = 4903
private const val V26_3 = 5023
private const val V26_4_1 = 5141

// `minecraft:grass` became `minecraft:short_grass` in data version 3692.
private const val V1_20_2 = 3578

private const val OLD_SHERDS = """["minecraft:angler_pottery_sherd","minecraft:brick","minecraft:brick","minecraft:brick"]"""
private const val SHERDS = """{back:{id:"minecraft:angler_pottery_sherd"},front:{id:"minecraft:brick"},""" +
    """left:{id:"minecraft:brick"},right:{id:"minecraft:brick"}}"""

@ExtendWith(Vanilla::class)
class GameVersionsTest : OneLedger() {
    private val codec get() = ItemFormCodec(log.registries, ServerRegistries.access)
    private val at = WorldBlock(world, 1, 64, 1)

    private fun tag(text: String) = TagParser.parseCompoundFully(text)

    private fun bytes(tag: Tag, named: Boolean) = ByteArrayOutputStream().also {
        if (named) NbtIo.write(tag as CompoundTag, DataOutputStream(it)) else NbtIo.writeAnyTag(tag, DataOutputStream(it))
    }.toByteArray()

    private fun read(payload: Long) = NbtIo.read(DataInputStream(ByteArrayInputStream(log.payload(payload)!!)))

    // The form a 26.2 server interned for a pot with one sherd in it.
    private fun oldPot(ledger: RocksItemLog = log): ByteArray {
        val sherds = bytes(tag("{it:$OLD_SHERDS}").get("it")!!, named = false)
        return ByteWriter().varInt(ledger.registries.idForKey(RegistryNamespace.ITEM_TYPE, "minecraft:decorated_pot")).varInt(1).varInt(0)
            .varInt(ledger.registries.idForKey(RegistryNamespace.DATA_COMPONENT_TYPE, "minecraft:pot_decorations"))
            .varInt(sherds.size).bytes(sherds).toByteArray()
    }

    private fun pot(): ItemStack {
        val stored = tag("""{id:"minecraft:decorated_pot",count:1,components:{"minecraft:pot_decorations":$SHERDS}}""")
        return ItemStack.CODEC.parse(codec.registryOps, stored).getOrThrow()
    }

    private fun interned(payload: ByteArray): Long = log.payloads.idOf(payload).also { log.payloads.filing {} }

    private fun startedOn(version: Int) = reopen().also { log.playedOn(version, codec) }

    @Test
    fun `a pot of an older game is the same item after the update`() {
        log.playedOn(V26_2, codec)
        val old = oldPot()
        log.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(alice, 0), at, old, null, 1, 1L))
        log.setFormAt(at, old)
        log.drain()
        val id = log.forms.lookup(old)!!

        repeat(2) {
            startedOn(V26_4_1)

            val now = codec.encode(pot()).form
            assertEquals(id, log.forms.lookup(now))
            assertArrayEquals(now, log.form(id))
            assertArrayEquals(now, log.formAt(at))
            assertTrue(ItemStack.isSameItemSameComponents(pot(), codec.decode(log.form(id)!!, 1, null)))
        }
        assertArrayEquals(codec.encode(pot()).form, log.takeFormsAt(listOf(at)).getValue(at))
    }

    @Test
    fun `a break after the update gives the older placed form a row of the same item`() {
        log.playedOn(V26_2, codec)
        log.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(alice, 0), at, oldPot(), null, 1, 1L))
        log.setFormAt(at, oldPot())
        log.drain()

        startedOn(V26_4_1)
        log.writeOff(listOf(at)) { from, form -> Transfer(Cause.BLOCK_DROP, from, Void, form, null, 1, 2L) }
        log.drain()

        assertEquals(1, log.holderEntries(at, 0, Long.MAX_VALUE).map { it.itemFormId }.distinct().size)
        assertEquals(0, log.holderEntries(at, 0, Long.MAX_VALUE).sumOf { it.qty })
    }

    // In creative a block is noted with no row of its item, so the ledger never numbered that form.
    @Test
    fun `a pot placed in creative two games ago drops today's pot`() {
        log.playedOn(V26_2, codec)
        log.setFormAt(at, oldPot())
        log.drain()

        startedOn(V26_3)
        startedOn(V26_4_1)

        assertArrayEquals(codec.encode(pot()).form, log.formAt(at))
    }

    @Test
    fun `an item this game cannot read stops neither the start nor the others`() {
        log.playedOn(V26_2, codec)
        val lost = ByteWriter().varInt(log.registries.idForKey(RegistryNamespace.ITEM_TYPE, "gone:with_a_plugin")).varInt(0).varInt(0)
            .toByteArray()
        val ids = listOf(lost, oldPot()).map(log.forms::idOf)

        repeat(2) {
            startedOn(V26_4_1)

            assertArrayEquals(lost, log.form(ids[0]))
            assertArrayEquals(codec.encode(pot()).form, log.form(ids[1]))
        }
    }

    // What the update before the last made of a form is what a block placed between the two is noted with.
    @Test
    fun `the bytes of every earlier update find the item`() {
        val (first, second, third) = listOf("a", "b", "c").map { it.toByteArray() }
        val id = log.forms.idOf(first)

        log.forms.renew(mapOf(id to third), earlier = listOf(id to second))

        assertEquals(listOf(id, id, id), listOf(first, second, third).map(log.forms::lookup))
        for (was in listOf(first, second)) assertArrayEquals(third, log.forms.renewals[FormKey(was)])
    }

    @Test
    fun `two items an update made one are one number in every row`() {
        val (old, other) = listOf("old", "other").map { it.toByteArray() }
        log.submit(Transfer(Cause.BLOCK_PLACE, PlayerInv(alice, 0), at, old, null, 1, 1L))
        log.submit(Transfer(Cause.BLOCK_DROP, at, Void, other, null, 1, 2L))
        log.drain()
        val (was, stays) = listOf(old, other).map { log.forms.lookup(it)!! }

        log.registries.mergedForms = log.forms.renew(mapOf(was to other), emptyList())

        val rows = log.holderEntries(at, 0, Long.MAX_VALUE)
        assertEquals(listOf(stays to 1, stays to -1), rows.map { it.itemFormId to it.qty })
    }

    @Test
    fun `blocks of an older game read in today's layout, and newer ones and plain text as they are`() {
        log.playedOn(V26_2, codec)
        val pot = interned(bytes(tag("""{id:"minecraft:decorated_pot",x:1,y:64,z:1,sherds:$OLD_SHERDS}"""), named = true))
        val sign = interned(bytes(tag("""{id:"minecraft:sign",x:1,y:64,z:1}"""), named = true))
        val page = interned(bytes(tag("{Page:3}"), named = true))
        val button = interned("minecraft:stone_button 3".toByteArray())

        startedOn(V26_4_1)
        val unlike = tag("""{id:"minecraft:sign",x:2,y:64,z:1}""")
        val newer = interned(bytes(unlike, named = true))

        assertEquals(tag(SHERDS), read(pot).get("sherds"))
        assertTrue(read(sign).contains("allow_op_features"))
        assertEquals(tag("{Page:3}"), read(page))
        assertEquals("minecraft:stone_button 3", log.payload(button)!!.toString(Charsets.UTF_8))
        assertEquals(unlike, read(newer))
    }

    @Test
    fun `a ledger with no mark was written on this game`() {
        val id = interned(bytes(tag("""{id:"minecraft:sign",x:1,y:64,z:1}"""), named = true))

        startedOn(V26_4_1)

        assertEquals(tag("""{id:"minecraft:sign",x:1,y:64,z:1}"""), read(id))
    }

    @Test
    fun `a block renamed since keeps its number`() {
        log.playedOn(V1_20_2, codec)
        val states = listOf("minecraft:grass", "minecraft:oak_log[axis=x]", "minecraft:gone_with_a_plugin[a=b]")
        val ids = states.map { log.registries.idForKey(RegistryNamespace.BLOCK_STATE, it) }

        startedOn(V26_4_1)

        val now = listOf("minecraft:short_grass", "minecraft:oak_log[axis=x]", "minecraft:gone_with_a_plugin[a=b]")
        assertEquals(now, ids.map { log.registries.keyOf(RegistryNamespace.BLOCK_STATE, it) })
        assertEquals(ids, now.map { log.registries.lookupKey(RegistryNamespace.BLOCK_STATE, it) })
        assertEquals("minecraft:zombified_piglin", GameFixes(V26_4_1).entityType("minecraft:zombie_pigman", 2500))
        assertEquals(ids.take(1), log.registries.idsWhere(RegistryNamespace.BLOCK_STATE) { it == "minecraft:short_grass" })
    }
}
