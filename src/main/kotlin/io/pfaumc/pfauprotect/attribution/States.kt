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

// What a block is while something is at it, a signal, a tick to come or whoever lies in it, and what it is at rest. Put back
// at work it stays so for good: a sculk sensor put back ringing hears nothing more.
private val AT_REST = mapOf(
    "powered" to "false",
    "power" to "0",
    "sculk_sensor_phase" to "inactive",
    "shrieking" to "false",
    "occupied" to "false",
    "tilt" to "none",
    "crafting" to "false",
)
private val AT_WORK = Regex("(?<=[\\[,])(${AT_REST.keys.joinToString("|")})=\\w+")

private val LEAF_DISTANCE = Regex("(?<=[\\[,])distance=\\d+")

private fun rested(state: String) = state.replace(AT_WORK) { "${it.groupValues[1]}=${AT_REST[it.groupValues[1]]}" }

private val TORCHES = setOf("minecraft:redstone_torch", "minecraft:redstone_wall_torch")

// Both let go by themselves.
private fun isPressed(name: String) = name.endsWith("_button") || name.endsWith("_pressure_plate")

/**
 * A block with no signal in it, for two of them to be compared by: the signal is the neighbours' to set. A lever, a button
 * and a plate are on or off by themselves, and their own rows put that back; a dispenser's trigger is left too, or one
 * beside a lever an owner left on would fire.
 */
internal fun quiet(state: String): String {
    val name = blockNameOf(state)
    return when {
        name == "minecraft:lever" || isPressed(name) -> state
        // A leaf's distance is its neighbours' to count, as a signal is: a leaf that decayed is written down at
        // distance 7, and put back so it decayed again. Put back at 1, it counts anew on its next tick.
        name.endsWith("_leaves") && "persistent=false" in state -> state.replace(LEAF_DISTANCE, "distance=1")
        name in TORCHES -> state.replace("lit=false", "lit=true")
        else -> rested(state)
    }
}

/**
 * The state a block goes back in: put back lit, a comparator, a wire or an observer fired whatever stood beside it before
 * it settled, and a machine the rollback put together set off again. The neighbours' pass after the blocks powers what is
 * really powered. But a torch that was out stays out, or the charge beside it goes off before it is told of its signal, and
 * a locked repeater keeps what it was locked at. A button or a plate broken under a foot goes back let go.
 */
internal fun atRest(state: String): String {
    val name = blockNameOf(state)
    return if (name in TORCHES || "locked=true" in state) state else if (isPressed(name)) rested(state) else quiet(state)
}
