package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.capture.block.payloadOf
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.WorldChange
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.entity.SignBlockEntity
import net.minecraft.world.level.block.entity.SignText
import net.minecraft.world.level.block.entity.SignTextSlot
import java.util.UUID

private const val SIGN_TAG = 1
private const val RGB_MASK = 0xFFFFFF

// How far before the block's break CoreProtect may file the snapshot of a sign's text (`SignTextLogger`).
private const val SIGN_BREAK_SECONDS = 5L

private const val SIGNS_AT = "SELECT rowid, ${CpSign.COLUMNS} FROM co_sign WHERE wid = ? AND x = ? AND z = ? AND y = ? AND "
private const val PREVIOUS_SIGN = SIGNS_AT + "time <= ? AND rowid < ? ORDER BY time DESC, rowid DESC LIMIT 1"
private const val BROKEN_SIGN = SIGNS_AT + "time BETWEEN ? AND ? AND action = 0 ORDER BY time DESC, rowid DESC LIMIT 1"

private fun textOf(side: CpSignSide): SignText {
    val messages = side.lines.map { Component.literal(it.orEmpty()) }
    // CoreProtect keeps the dye's own colour (Bukkit's DyeColor.color); black is a sign's default.
    // Since 26.4 the game's DyeColor no longer carries an RGB value, the Bukkit enum still does.
    val dye = org.bukkit.DyeColor.entries.firstOrNull { it.color.asRGB() == side.color and RGB_MASK }
        ?.let { DyeColor.byName(it.name.lowercase(), DyeColor.BLACK) } ?: DyeColor.BLACK
    return SignText(messages, messages, dye, side.glowing)
}

/** Sign texts of `co_sign`, and the texts of signs that broke, which go on the block rows. */
internal class CoreProtectSigns(private val run: CoreProtectRun) {
    fun write(rows: List<CpSign>) {
        val byWorld = HashMap<UUID, MutableList<Pair<Long, List<WorldChange>>>>()
        for (row in rows) {
            // A break is the block row's; its text goes on that row as what was there before.
            val filed = if (row.action == CpAction.BREAK) null else changeOf(row)
            if (filed != null) {
                val id = CoreProtectImport.idOf(SIGN_TAG, row.time, row.rowid)
                byWorld.getOrPut(filed.first) { ArrayList() } += id to listOf(filed.second)
            }
        }
        for ((world, events) in byWorld) {
            val dropped = run.logAt(world).importEvents(events).size.toLong()
            run.counts.add("co_sign not written", dropped)
            run.counts.add("signs", events.size - dropped)
        }
    }

    private fun changeOf(row: CpSign): Pair<UUID, BlockChange>? {
        val world = run.worldAt(row.wid)
        if (world == null) run.counts.add("co_sign unknown world")
        return world?.let { w -> standingChange(row)?.let { w to it } }
    }

    private fun standingChange(row: CpSign): BlockChange? {
        val state = standingSign(row)
        val after = state?.let { payload(it, row) }
        if (state == null || after == null) {
            run.counts.add("co_sign no sign block")
            return null
        }
        return BlockChange(
            row.x, row.y, row.z, state, state, Cause.BLK_CP_SIGN, timestamp = row.millis,
            actor = run.player(row.user), payloadBefore = textBefore(row, state), payloadAfter = after,
        )
    }

    /**
     * The sign a text went on, as the newest block row of its position up to then names it: a placement. A break in
     * the same second leaves no way to tell whether the text came first, and a text written after it would stand the
     * sign up again, or land on a sign put there after the break; so within the text's own second a break wins over a
     * placement, and the break keeps the text as what was there before it. In an earlier second the newest row wins.
     */
    private fun standingSign(row: CpSign): String? = run.source.one(
        "SELECT type, blockdata, action FROM co_block WHERE wid = ? AND x = ? AND z = ? AND y = ? AND time <= ? AND action IN (0, 1) " +
            "ORDER BY time DESC, CASE WHEN time = ? THEN action ELSE 0 END, rowid DESC LIMIT 1",
        listOf(row.wid, row.x, row.z, row.y, row.time, row.time),
    ) { placedState(RowReader(it)) }?.takeIf { CoreProtectStates.isSign(it) }

    private fun placedState(row: RowReader): String? {
        val type = row.int()
        val blockdata = row.utf8()
        return if (row.int() == CpAction.PLACE) run.states.stateOf(type, blockdata) else null
    }

    /**
     * The text a sign at a position had at a moment, from the newest sign row before it; null when it had none. A
     * sign's break row is CoreProtect's snapshot of its text as it broke: for an edit it means the sign before was gone.
     */
    private fun textBefore(row: CpSign, state: String): ByteArray? = run.source.one(
        PREVIOUS_SIGN,
        listOf(row.wid, row.x, row.z, row.y, row.time, row.rowid),
    ) { CpSign(RowReader(it)) }?.takeIf { it.action != CpAction.BREAK }?.let { payload(state, it) }

    // What a sign said as it broke: CoreProtect's snapshot of it, filed up to a few seconds before the break and
    // never after it. A text of any other row may be a sign put there since.
    fun brokenText(row: CpBlock, state: String): ByteArray? = run.source.one(
        BROKEN_SIGN,
        listOf(row.wid, row.x, row.z, row.y, row.time - SIGN_BREAK_SECONDS, row.time),
    ) { CpSign(RowReader(it)) }?.let { payload(state, it) }

    private fun payload(state: String, row: CpSign): ByteArray? {
        val blockState = CoreProtectImport.parsed(state) ?: return null
        val pos = BlockPos(row.x, row.y, row.z)
        val sign = (blockState.block as? EntityBlock)?.newBlockEntity(pos, blockState) as? SignBlockEntity ?: return null
        sign.setText(textOf(row.front), SignTextSlot.FRONT)
        sign.setText(textOf(row.back), SignTextSlot.BACK)
        sign.setWaxed(row.waxed)
        return payloadOf(sign, run.game.registries)
    }
}
