package io.pfaumc.pfauprotect.attribution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StatesTest {
    @Test
    fun `two blocks are compared with no signal in them`() {
        assertEquals(
            "minecraft:comparator[facing=west,mode=subtract,powered=false]",
            quiet("minecraft:comparator[facing=west,mode=subtract,powered=true]"),
        )
        assertEquals(
            "minecraft:redstone_wire[east=side,north=none,power=0,south=side,west=none]",
            quiet("minecraft:redstone_wire[east=side,north=none,power=15,south=side,west=none]"),
        )
        assertEquals("minecraft:observer[facing=north,powered=false]", quiet("minecraft:observer[facing=north,powered=true]"))
        assertEquals("minecraft:redstone_torch[lit=true]", quiet("minecraft:redstone_torch[lit=false]"))
        // A leaf's distance is its neighbours'; one a player placed keeps it, never decaying anyway.
        assertEquals(
            "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]",
            quiet("minecraft:oak_leaves[distance=7,persistent=false,waterlogged=false]"),
        )
        for (kept in listOf(
            "minecraft:lever[face=floor,facing=east,powered=true]",
            "minecraft:light_weighted_pressure_plate[power=4]",
            "minecraft:dispenser[facing=east,triggered=true]",
            "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]",
            "minecraft:stone",
        )) assertEquals(kept, quiet(kept))
    }

    // Broken at work, a block goes back at rest: what would end it, a tick or who lay in it, is not coming.
    @Test
    fun `a block goes back at rest, with what its neighbours would tell it too late`() {
        val back = mapOf(
            "minecraft:repeater[delay=1,facing=north,locked=false,powered=true]" to
                "minecraft:repeater[delay=1,facing=north,locked=false,powered=false]",
            "minecraft:sculk_sensor[power=7,sculk_sensor_phase=active,waterlogged=false]" to
                "minecraft:sculk_sensor[power=0,sculk_sensor_phase=inactive,waterlogged=false]",
            "minecraft:sculk_shrieker[can_summon=true,shrieking=true,waterlogged=false]" to
                "minecraft:sculk_shrieker[can_summon=true,shrieking=false,waterlogged=false]",
            "minecraft:red_bed[facing=north,occupied=true,part=head]" to "minecraft:red_bed[facing=north,occupied=false,part=head]",
            "minecraft:big_dripleaf[facing=north,tilt=full,waterlogged=false]" to
                "minecraft:big_dripleaf[facing=north,tilt=none,waterlogged=false]",
            "minecraft:oak_button[face=floor,facing=north,powered=true]" to "minecraft:oak_button[face=floor,facing=north,powered=false]",
            "minecraft:light_weighted_pressure_plate[power=4]" to "minecraft:light_weighted_pressure_plate[power=0]",
        )
        assertEquals(back.values.toList(), back.keys.map(::atRest))
        for (kept in listOf(
            "minecraft:redstone_torch[lit=false]",
            "minecraft:repeater[delay=1,facing=north,locked=true,powered=true]",
            "minecraft:lever[face=floor,facing=east,powered=true]",
            "minecraft:chiseled_bookshelf[facing=north,slot_0_occupied=true]",
        )) assertEquals(kept, atRest(kept))
    }
}
