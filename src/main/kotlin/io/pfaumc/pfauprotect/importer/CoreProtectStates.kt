package io.pfaumc.pfauprotect.importer

import net.minecraft.commands.arguments.blocks.BlockStateParser

/** Block states as CoreProtect's ids name them, in the form this journal writes them. */
internal class CoreProtectStates(private val maps: CpMaps, private val counts: ImportCounts) {
    // Keyed by the material and its property ids as CoreProtect wrote them; a few tens of thousands at most.
    private val states = HashMap<Pair<Int, String?>, String?>()
    private val afterBreak = HashMap<String, String>()

    fun stateOf(type: Int, blockdata: String?): String? {
        val key = type to blockdata
        return if (key in states) states[key] else read(type, blockdata).also { states[key] = it }
    }

    private fun read(type: Int, blockdata: String?): String? {
        val named = blockdata?.split(',').orEmpty().mapNotNull { it.trim().toIntOrNull()?.let(maps.properties::get) }
        val properties = named.filter { '=' in it }
        return maps.materials[type]?.let { CoreProtectImport.blockStateOf(it, properties) { counts.add("block states approximated") } }
    }

    // What a break leaves: water for a waterlogged block, air for a dry one, as `BlockCapture.leftBehind` has it.
    fun leftBehind(state: String): String = afterBreak.getOrPut(state) {
        CoreProtectImport.parsed(state)?.fluidState?.createLegacyBlock()?.let(BlockStateParser::serialize) ?: AIR
    }

    companion object {
        const val AIR = "minecraft:air"

        fun isSign(state: String) = state.substringBefore('[').endsWith("sign")
    }
}
