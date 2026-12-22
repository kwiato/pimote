package io.github.kwiato.pimote

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Quick Settings tile: shows whether the PC is on; a tap wakes it or puts it to sleep. */
class PcTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onStartListening() {
        draw()
        if (!Store(this).loggedIn) return
        scope.launch { Pc.status(this@PcTileService); draw() }
    }

    override fun onClick() {
        val store = Store(this)
        if (!store.loggedIn) {
            openApp()
            return
        }
        // From the lock screen, the phone has to be unlocked first.
        if (isLocked) {
            unlockAndRun { onClick() }
            return
        }
        val action = if (store.lastStatus?.state in ON_STATES) "sleep" else "wake"
        scope.launch {
            val r = Pc.act(this@PcTileService, action)
            draw(r.exceptionOrNull())
            // Follow the PC until it settles: sleep takes seconds, waking up to a minute.
            repeat(if (action == "wake") 8 else 4) {
                delay(5000)
                Pc.status(this@PcTileService)
                draw()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun openApp() {
        val i = packageManager.getLaunchIntentForPackage(packageName) ?: return
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                android.app.PendingIntent.getActivity(this, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(i)
        }
    }

    private fun draw(error: Throwable? = null) {
        val tile = qsTile ?: return
        val store = Store(this)
        val state = store.lastStatus?.state ?: "unknown"
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, if (state in ON_STATES) R.drawable.ic_power else R.drawable.ic_bedtime)
        tile.state = when {
            !store.loggedIn -> Tile.STATE_UNAVAILABLE
            state in ON_STATES -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (error != null) errorText(this, error) else stateText(this, state)
        }
        tile.updateTile()
    }

    companion object {
        /** States where a tap means "sleep". "waking" counts: a second tap undoes it. */
        val ON_STATES = setOf("on", "waking")
    }
}
