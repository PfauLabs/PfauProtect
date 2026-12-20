package io.pfaumc.pfauprotect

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
class CreativeModes(private val plugin: Plugin, private val stash: Stash) : Listener {
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMode(event: PlayerGameModeChangeEvent) {
        val player = event.player
        val mode = event.newGameMode
        // /gamemode from the console runs on another region than the player, whose slots are not ours to touch there.
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            sync(player, mode)
        } else {
            player.scheduler.run(plugin, { sync(player, player.gameMode) }, null)
        }
    }

    // A stash left behind by a crash or a disconnect in creative is given back on the first join out of it.
    // A tick later: the join's reconciliation books the slots up to the join's millisecond, and a swap filed in that
    // same millisecond would be read as a change nobody explained. Until then `stashPending` keeps creative restricted.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        player.scheduler.run(plugin, { sync(player, player.gameMode) }, null)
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
