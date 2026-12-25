package io.pfaumc.pfauprotect.capture.item

import io.pfaumc.pfauprotect.Vanilla
import io.pfaumc.pfauprotect.worldStub
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.bukkit.Location
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/** A cart that goes unannounced: its chest is put together again from what fell and what was still in it by then. */
@ExtendWith(Vanilla::class)
class SpillTest {
    private fun cart(vararg slots: Pair<Item, Int>?) = slots.map { it?.let { (item, n) -> ItemStack(item, n) } ?: ItemStack.EMPTY }

    // Falls as the game lets it, slot by slot in piles of at most `pile`; what was left after the first of them is seen.
    private fun assertRestored(held: List<ItemStack>, pile: Int) {
        val slots = held.map { it.copy() }
        val fell = ArrayList<Pair<Int, ItemStack>>()
        var left = emptyList<ItemStack>()
        for ((slot, stack) in slots.withIndex()) {
            while (!stack.isEmpty) {
                fell += slot to stack.split(pile)
                if (fell.size == 1) left = Left(slots, fell[0].second).refilled()
            }
        }
        val piles = fell.map { it.second }
        val again = left
        assertTrue(ItemStack.listMatches(held, again), "$held came back as $again")
        assertEquals(fell.map { it.first }, slotsOf(again, piles))
    }

    @Test
    fun `an unannounced cart is known by its first pile and what was left`() {
        val stone = Items.STONE
        assertRestored(cart(stone to 64, stone to 64, Items.DIAMOND to 3), pile = 20)
        assertRestored(cart(stone to 5, stone to 64, null, Items.DIAMOND_SWORD to 1), pile = 10)
        assertRestored(cart(null, null, Items.DIAMOND to 40, null, stone to 1), pile = 30)
        assertRestored(cart(Items.DIAMOND to 7), pile = 10)
        // Alone and whole in a slot of its own, with one before it that was taken out of earlier.
        assertRestored(cart(null, null, null, Items.DIAMOND to 7, null), pile = 10)
        assertRestored(listOf(ItemStack(Items.DIRT).also { it.shrink(1) }) + cart(null, stone to 64), pile = 30)
        // It went whole, however well it would fit together with the stack beside it.
        assertRestored(cart(stone to 5, stone to 12), pile = 10)
        assertRestored(cart(stone to 10, stone to 20), pile = 10)
    }

    // The game turns every pile it drops its own way: compared whole, no two places are ever the same.
    @Test
    fun `a pile is the cart's by the block it fell in`() {
        val world = worldStub(UUID(0, 1))
        val cart = Location(world, 10.5, -128.4, -7.5, 90f, 0f)
        assertTrue(fellFrom(Location(world, 10.2, -128.9, -7.9, 211f, 0f), cart))
        assertFalse(fellFrom(Location(world, 11.2, -128.9, -7.9, 90f, 0f), cart))
    }

    // A pile another plugin put in between belongs to no slot, and those after it are still told apart.
    @Test
    fun `a pile that was in no slot is out of none`() {
        val held = cart(Items.STONE to 15, Items.DIAMOND to 2)
        val piles = cart(Items.STONE to 10, Items.APPLE to 1, Items.STONE to 5, Items.DIAMOND to 2)
        assertEquals(listOf(0, null, 0, 1), slotsOf(held, piles))
    }
}
