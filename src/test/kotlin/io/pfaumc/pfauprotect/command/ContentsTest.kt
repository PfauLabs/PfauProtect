package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.ServerRegistries
import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.capture.block.payloadOf
import io.pfaumc.pfauprotect.capture.entity.bytesOf
import io.pfaumc.pfauprotect.contentsLink
import io.pfaumc.pfauprotect.linkedPayload
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.ItemStackTemplate
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity
import net.minecraft.world.level.block.entity.PotDecorations
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.Optional

@ExtendWith(Vanilla::class)
class ContentsTest {

    private fun payload(id: String, vararg slots: Pair<Int, String>): ByteArray {
        val items = ListTag()
        for ((slot, item) in slots) {
            items.add(
                CompoundTag().apply {
                    putByte("Slot", slot.toByte())
                    putString("id", item)
                    putInt("count", 5)
                },
            )
        }
        return bytesOf(
            CompoundTag().apply {
                putString("id", id)
                if (slots.isNotEmpty()) put("Items", items)
            },
        )
    }

    // Who may only click blocks with the inspector would else read every chest there ever was by counting up.
    @Test
    fun `contents open by a number for who may look up and by the link for who was shown it`() {
        Places.useKey(ByteArray(32) { it.toByte() })
        val link = contentsLink(41).substringAfterLast(' ')
        assertEquals(listOf(41L, 41L), listOf(link, "41").map { linkedPayload(it, mayRead = true) })
        assertEquals(41L, linkedPayload(link, mayRead = false))
        val made = listOf("41", "41.", "41.null", link.replace("41.", "42."), "x")
        assertEquals(List(made.size) { null }, made.map { linkedPayload(it, mayRead = false) })
    }

    @Test
    fun `a chest is three rows of nine with its items in their slots`() {
        val contents = contentsOf(payload("minecraft:chest", 3 to "minecraft:diamond", 20 to "minecraft:stone"), ServerRegistries.access)!!
        assertEquals(9, contents.columns)
        assertEquals(27, contents.cells)
        assertEquals(setOf(3, 20), contents.items.keys)
        assertEquals(Items.DIAMOND, contents.items.getValue(3).item)
        assertEquals(5, contents.items.getValue(3).count)
    }

    @Test
    fun `a hopper is a row of five, a chest boat a chest, and an unknown container as long as its last slot`() {
        val hopper = contentsOf(payload("minecraft:hopper", 2 to "minecraft:diamond"), ServerRegistries.access)!!
        assertEquals(5 to 5, hopper.columns to hopper.cells)
        val boat = contentsOf(payload("minecraft:oak_chest_boat", 2 to "minecraft:diamond"), ServerRegistries.access)!!
        assertEquals(9 to 27, boat.columns to boat.cells)
        val sparse = contentsOf(payload("minecraft:donkey", 2 to "minecraft:diamond"), ServerRegistries.access)!!
        assertEquals(9 to 9, sparse.columns to sparse.cells)
        val full = contentsOf(payload("minecraft:donkey", 14 to "minecraft:diamond"), ServerRegistries.access)!!
        assertEquals(9 to 18, full.columns to full.cells)
    }

    @Test
    fun `an empty container has no window to open`() {
        val empty = payload("minecraft:chest")
        assertFalse(holdsItems(empty))
        assertNull(contentsOf(empty, ServerRegistries.access))
        assertTrue(holdsItems(payload("minecraft:chest", 0 to "minecraft:diamond")))
    }

    @Test
    fun `sprites come from the item's own atlas, and an item that would pass for its material has none`() {
        assertEquals("items" to "item/diamond", ItemSprites.of("minecraft:diamond"))
        assertEquals("blocks" to "block/stone", ItemSprites.of("minecraft:stone"))
        // Drawn by code, its particles are planks; a stair's faces are planks too.
        assertNull(ItemSprites.of("minecraft:chest"))
        assertNull(ItemSprites.of("minecraft:oak_stairs"))
    }

    // As the game saves a pot: patterns on three faces, a plain brick back, and one stack inside.
    private fun pot(): ByteArray {
        fun face(item: Item) = Optional.of(ItemStackTemplate(item))
        val pot = DecoratedPotBlockEntity(BlockPos.ZERO, Blocks.DECORATED_POT.defaultBlockState())
        // Back, left, right, front.
        pot.decorations = PotDecorations(
            face(Items.BRICK),
            face(Items.ARMS_UP_POTTERY_SHERD),
            face(Items.SKULL_POTTERY_SHERD),
            face(Items.HEART_POTTERY_SHERD),
        )
        pot.setTheItem(ItemStack(Items.DIAMOND, 7))
        return payloadOf(pot, ServerRegistries.access)!!
    }

    @Test
    fun `a pot shows its patterned faces by side and its one stack as a window of one slot`() {
        val payload = pot()
        assertEquals(
            listOf(0 to "minecraft:heart_pottery_sherd", 1 to "minecraft:arms_up_pottery_sherd", 2 to "minecraft:skull_pottery_sherd"),
            potFaces(payload) { ServerRegistries.access },
        )
        assertTrue(holdsItems(payload))
        val contents = contentsOf(payload, ServerRegistries.access)!!
        assertEquals(1 to 1, contents.columns to contents.cells)
        assertEquals(Items.DIAMOND, contents.items.getValue(0).item)
        assertEquals(7, contents.items.getValue(0).count)
        assertNull(potFaces(payload("minecraft:chest", 0 to "minecraft:diamond")) { ServerRegistries.access })
    }

    @Test
    fun `suspicious sand keeps its loot under the pot's key and is no container`() {
        val sand = bytesOf(
            CompoundTag().apply {
                putString("id", "minecraft:brushable_block")
                put("item", CompoundTag().apply { putString("id", "minecraft:diamond") })
            },
        )
        assertFalse(holdsItems(sand))
        assertNull(contentsOf(sand, ServerRegistries.access))
    }
}
