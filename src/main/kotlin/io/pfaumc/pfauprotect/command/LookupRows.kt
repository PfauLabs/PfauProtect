package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.api.HolderRef
import io.pfaumc.pfauprotect.api.LookupPage
import io.pfaumc.pfauprotect.api.LookupRow
import io.pfaumc.pfauprotect.api.PlayerRef
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Container
import io.pfaumc.pfauprotect.model.CreativeStash
import io.pfaumc.pfauprotect.model.EntitySlot
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.LIGHTNING
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.MenuSlot
import io.pfaumc.pfauprotect.model.Nested
import io.pfaumc.pfauprotect.model.PlayerCursor
import io.pfaumc.pfauprotect.model.PlayerEnder
import io.pfaumc.pfauprotect.model.PlayerEquip
import io.pfaumc.pfauprotect.model.PlayerInv
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockRow
import io.pfaumc.pfauprotect.storage.EntityRow
import io.pfaumc.pfauprotect.storage.RocksItemLog
import java.util.UUID

private const val PLAYER_TYPE = "minecraft:player"

internal class LookupRows(
    private val ledger: RocksItemLog,
    private val names: Names,
    private val rowView: RowView,
    private val knownName: (UUID) -> String?,
    private val entryLines: (List<LedgerEntry>) -> List<Line>,
) {
    /** A page of [found] as the API's rows, folded and cut as a player's page is. */
    fun pageOf(found: Found, query: LookupQuery): LookupPage {
        val page = paged(found.lines, query.copy(reach = found.reach))
        // A caller reads rows, not hovers: what a block line took into its hover follows it as rows again.
        val rows = page.runs.flatMap { run ->
            val twins = entryLines(told(run.twins)).map { Folded(it, 1, it.fold.amount, it.timestamp) }
            (listOf(run) + twins).map { rowOf(it, query.hide) }
        }
        return LookupPage(rows, query.page, page.more, found.complete, listOfNotNull(found.note))
    }

    private fun rowOf(run: Folded, hide: Boolean): LookupRow {
        val row = baseRow(run, hide)
        return when (val source = run.first.anchor.source) {
            is LedgerEntry -> itemRow(row, source, hide)
            is BlockRow -> blockRow(row, source)
            is EntityRow -> entityRow(row, source)
            else -> row
        }
    }

    private fun baseRow(run: Folded, hide: Boolean): LookupRow {
        val line = run.first
        val actorKind = when (line.who) {
            null -> "none"
            LIGHTNING -> "lightning"
            else -> "player"
        }
        val place = line.anchor.places.firstOrNull()
        val shown = place.takeIf { !hide }
        return LookupRow(
            time = line.timestamp,
            actor = line.who?.takeIf { it != LIGHTNING }?.let(::playerRef),
            actorKind = actorKind,
            action = "changed",
            cause = line.cause.name.lowercase(),
            confidence = "fact",
            world = shown?.let { Ui.worldName(it.world) },
            x = shown?.x,
            y = shown?.y,
            z = shown?.z,
            thing = null,
            thingAfter = null,
            name = null,
            amount = run.amount,
            from = null,
            to = null,
            container = null,
            slot = null,
            via = null,
            rolledBack = line.fold.undone,
            repeats = run.rows,
            event = line.anchor.event?.takeIf { run.rows == 1 }?.text(hide),
            place = place?.takeIf { hide }?.let { Places.text(it.world, it.x, it.y, it.z) },
        )
    }

    private fun itemRow(row: LookupRow, source: LedgerEntry, hide: Boolean): LookupRow {
        val (from, to) = if (source.qty > 0) source.counterparty to source.holder else source.holder to source.counterparty
        val container = (from as? Container) ?: (to as? Container)
        val action = when {
            source.kind == Kind.MUTATE -> "changed"
            source.qty > 0 -> "added"
            else -> "removed"
        }
        return row.copy(
            action = action,
            confidence = source.confidence.name.lowercase(),
            thing = itemKey(ledger, source.itemFormId),
            name = names.customName(source.itemFormId),
            from = holderRef(from, hide),
            to = holderRef(to, hide),
            container = container?.let { holderRef(it, hide) },
            slot = container?.slot,
        )
    }

    private fun blockRow(row: LookupRow, source: BlockRow): LookupRow {
        val change = rowView.blockChange(source)
        val pressed = if (source.cause == Cause.BLK_ENTITY_SWITCH) source.payloadAfter?.let(rowView::pressedBy) else null
        return row.copy(
            action = actionOf(change.sign),
            confidence = source.confidence.name.lowercase(),
            thing = change.from,
            thingAfter = change.to,
            via = pressed?.first,
        )
    }

    private fun entityRow(row: LookupRow, source: EntityRow): LookupRow = row.copy(
        action = actionOf(signOf(ledger, source)),
        confidence = source.confidence.name.lowercase(),
        thing = source.type,
        // Only a player's uuid is asked for a name: a mob's is looked up on disk and never found.
        to = HolderRef("entity", if (source.type == PLAYER_TYPE) playerRef(source.uuid) else PlayerRef(source.uuid, null)),
        via = source.via ?: source.death,
    )

    private fun actionOf(sign: String) = when (sign) {
        "+" -> "added"
        "-" -> "removed"
        else -> "changed"
    }

    private fun playerRef(uuid: UUID) = PlayerRef(uuid, knownName(uuid))

    private fun holderRef(holder: Holder, hide: Boolean): HolderRef = when (holder) {
        is PlayerInv -> HolderRef("inventory", playerRef(holder.uuid), slot = holder.slot)
        is PlayerEquip -> HolderRef("equipment", playerRef(holder.uuid), slot = holder.slot)
        is PlayerCursor -> HolderRef("cursor", playerRef(holder.uuid))
        is PlayerEnder -> HolderRef("ender_chest", playerRef(holder.uuid), slot = holder.slot)
        is CreativeStash -> HolderRef("creative_stash", playerRef(holder.uuid), slot = holder.slot)
        is MenuSlot -> HolderRef("menu", slot = holder.slot)
        is Container -> containerRef(holder, hide)
        is WorldBlock -> blockRef(holder, hide)
        is EntitySlot -> HolderRef(if (knownName(holder.uuid) != null) "crafting" else "entity", playerRef(holder.uuid), slot = holder.slot)
        is ItemEntityRef -> HolderRef("ground", PlayerRef(holder.uuid, null))
        is Nested -> HolderRef("nested", slot = holder.index)
        Void -> HolderRef("void")
    }

    private fun containerRef(holder: Container, hide: Boolean): HolderRef = if (hide) {
        HolderRef("container", slot = holder.slot, place = Places.text(holder.world, holder.x, holder.y, holder.z))
    } else {
        HolderRef("container", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z, holder.slot)
    }

    private fun blockRef(holder: WorldBlock, hide: Boolean): HolderRef = if (hide) {
        HolderRef("block", place = Places.text(holder.world, holder.x, holder.y, holder.z))
    } else {
        HolderRef("block", null, Ui.worldName(holder.world), holder.x, holder.y, holder.z)
    }
}
