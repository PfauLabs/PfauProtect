package io.pfaumc.pfauprotect.attribution

import io.pfaumc.pfauprotect.capture.block.FIRES

/**
 * The block a state string is of, with the properties dropped and every air read as one. Liquid that
 * ran in is air too: its arrival has no row, and lava that filled a burnt-out house is no later change.
 * So is fire: a plank that burnt to fire and then to nothing goes back all the same.
 */
internal fun blockOf(state: String): String = if (passing(state)) "minecraft:air" else nameOf(state)

// The three airs are one block to a rollback: a cave keeps its own kind of air, and a break inside it
// leaves the plain one behind.
internal fun nameOf(state: String): String = blockNameOf(state).let { if (it in AIRS) "minecraft:air" else it }

/**
 * Fire and running liquid: what a rollback reads as air and puts back as air. A fire lit again would burn
 * down what the rollback has just put back.
 */
internal fun passing(state: String): Boolean = blockNameOf(state) in FIRES || flowing(state)

/**
 * What a rollback puts back as air: what is [passing], and a piston's moving block. Put back without the
 * block entity that carries its cargo, a moving block is an invisible one nothing breaks or builds into;
 * an explosion that caught a piston mid-stroke wrote it down so before the capture learnt to read the
 * cargo. One standing there now is still read as itself: a block in flight is a later change.
 */
internal fun backAsAir(state: String): Boolean = passing(state) || blockNameOf(state) == "minecraft:moving_piston"

// How a block was put: set with it, and changed by nothing but putting it anew.
private val MOUNT = Regex("(?<=[\\[,])(face|facing|axis|half|hinge|rotation|orientation)=[^,\\]]+")

internal fun mountOf(state: String): List<String> {
    val mount = MOUNT.findAll(state).map { it.value }.toList()
    // A gate opened from its other side turns to face the opener.
    return if (blockNameOf(state).endsWith("_fence_gate")) mount.map { it.replace("south", "north").replace("west", "east") } else mount
}

private fun fluidOf(state: String): String? = blockNameOf(state).takeIf { it in LIQUIDS }

/** One block to a rollback: water and lava are at any level. */
internal fun sameBlock(a: String, b: String): Boolean = blockOf(a) == blockOf(b) || fluidOf(a)?.let { it == fluidOf(b) } == true

private val SIGNAL_POWER = Regex("(?<=[\\[,])power=\\d+")

private val LEAF_DISTANCE = Regex("(?<=[\\[,])distance=\\d+")

/**
 * A block as it stands with no signal in it: put back lit, a comparator, a wire or an observer fired whatever
 * stood beside it before it settled, and a machine the rollback put together set off again. The
 * neighbours' pass after the blocks powers what is really powered. A lever, a button and a plate are on or off
 * by themselves, and their own rows put that back; a dispenser's trigger is left too, or one beside a lever an
 * owner left on would fire.
 */
internal fun quiet(state: String): String {
    val name = blockNameOf(state)
    val torch = name == "minecraft:redstone_torch" || name == "minecraft:redstone_wall_torch"
    return when {
        name == "minecraft:lever" || name.endsWith("_button") || name.endsWith("_pressure_plate") -> state
        // A leaf's distance is its neighbours' to count, as a signal is: a leaf that decayed is written down at
        // distance 7, and put back so it decayed again. Put back at 1, it counts anew on its next tick.
        name.endsWith("_leaves") && "persistent=false" in state -> state.replace(LEAF_DISTANCE, "distance=1")
        else -> state.replace("powered=true", "powered=false").replace(SIGNAL_POWER, "power=0")
            .let { if (torch) it.replace("lit=false", "lit=true") else it }
    }
}

/**
 * The state a rollback puts back: with no signal in it, but for a copper bulb. That turns over each time a signal
 * comes: put back lit and without the one it has, it would go out.
 */
internal fun powerless(state: String) = if (blockNameOf(state).endsWith("copper_bulb")) state else quiet(state)
