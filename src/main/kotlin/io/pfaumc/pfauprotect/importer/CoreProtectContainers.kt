package io.pfaumc.pfauprotect.importer

import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.model.Void
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import java.util.UUID

private const val CONTAINER_TAG = 2

/** What a player put into a container and took out of it, from `co_container`. */
internal class CoreProtectContainers(private val run: CoreProtectRun) {
    private val counts = run.counts

    fun write(rows: List<CpItem>) {
        val transfers = ArrayList<Pair<Long, Transfer>>()
        for (row in rows) {
            transferOf(row)?.let { transfers += CoreProtectImport.idOf(CONTAINER_TAG, row.time, row.rowid) to it }
        }
        val dropped = run.journals.ledger.importTransfers(transfers).toLong()
        counts.add("co_container not written", dropped)
        counts.add("co_container rows", transfers.size - dropped)
    }

    private fun transferOf(row: CpItem): Transfer? {
        // A hopper's or a dropper's: CoreProtect never knew whose machine it was.
        val player = run.player(row.user)
        if (player == null) counts.add("co_container not a player")
        return player?.let { stackedTransfer(row, it) }
    }

    private fun stackedTransfer(row: CpItem, player: UUID): Transfer? {
        val world = run.worldAt(row.wid)
        val item = run.maps.materials[row.type]?.let(Identifier::tryParse)?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) }
        val bare = if (world == null || item == null || row.amount <= 0) null else bareStack(row, item)
        if (bare == null) counts.add("co_container unknown world or item")
        return if (world == null || bare == null) null else transfer(row, player, Container(world, row.x, row.y, row.z, 0), bare)
    }

    private fun bareStack(row: CpItem, item: Item): ItemStack? {
        if (row.rolledBack != 0) counts.add("co_container rolled back in CoreProtect")
        return ItemStack(item, row.amount).takeUnless { it.isEmpty }
    }

    private fun transfer(row: CpItem, player: UUID, box: Container, bare: ItemStack): Transfer {
        val encoded = run.game.codec.encode(withMeta(row, bare))
        val added = row.action == CpItem.ADD
        val cause = if (added) Cause.CP_CONTAINER_ADD else Cause.CP_CONTAINER_REMOVE
        val from = if (added) Void else box
        val to = if (added) box else Void
        return Transfer(cause, from, to, encoded.form, encoded.damage, row.amount, row.millis, actor = player)
    }

    /** What the row's metadata adds to the bare item; a meta that does not read costs the meta, not the row. */
    private fun withMeta(row: CpItem, bare: ItemStack): ItemStack {
        val metadata = row.metadata ?: return bare
        val stack = runCatching { run.game.meta(metadata, bare) }.getOrNull() ?: bare.also { counts.add("item meta lost") }
        if (stack !== bare && !ItemStack.isSameItemSameComponents(stack, bare)) counts.add("items with meta")
        return stack
    }
}
