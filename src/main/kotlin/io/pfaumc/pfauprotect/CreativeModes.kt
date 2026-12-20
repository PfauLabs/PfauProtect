package io.pfaumc.pfauprotect

import io.pfaumc.pfauprotect.capture.item.ContainerCaptureListener
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.Plugin

const val UNRESTRICTED_PERMISSION = "pfauprotect.creative.unrestricted"

/** Makes the stash when a player enters creative and gives it back when they leave it, whoever switched the mode. */
class CreativeModes(
    private val plugin: Plugin,
    private val stash: Stash,
    private val capture: ContainerCaptureListener,
) : Listener {
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMode(event: PlayerGameModeChangeEvent) {
        val player = event.player
        val mode = event.newGameMode
        // /gamemode from the console runs on another region than the player, whose slots are not ours to touch there.
        // A switch while the join's reconciliation reads the ledger waits for it, as the join's own sync does.
        if (Bukkit.isOwnedByCurrentRegion(player) && !capture.joinReading(player)) {
            sync(player, mode)
        } else {
            player.scheduler.run(plugin, { capture.afterJoinRead(player) { sync(player, player.gameMode) } }, null)
        }
    }

    // A stash left behind by a crash or a disconnect in creative is given back on the first join out of it.
    // Only once the join's reconciliation has read the ledger: it books the slots up to the join's millisecond, and a
    // swap filed before its read would be counted against the slots as they were before it. A tick later first, so the
    // capture's own join handler has started that read. Until then `stashPending` keeps creative restricted.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        player.scheduler.run(plugin, { capture.afterJoinRead(player) { sync(player, player.gameMode) } }, null)
    }

    // Also for the players already online when the plugin enables: no join event comes for them.
    internal fun sync(player: Player, mode: GameMode = player.gameMode) {
        val stashed = hasStash(player)
        if (mode != GameMode.CREATIVE) {
            if (stashed) stash.leave(player)
        } else if (!stashed && Settings.creativeEnabled && !player.hasPermission(UNRESTRICTED_PERMISSION)) {
            stash.enter(player)
        }
    }
}
