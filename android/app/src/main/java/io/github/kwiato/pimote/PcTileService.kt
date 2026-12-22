package io.github.kwiato.pimote

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Quick Settings tile: shows whether the PC is on; a tap wakes it or puts it to sleep. */
class PcTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var watch: Job? = null

    override fun onStartListening() {
        watch?.cancel()
        watch = scope.launch { Pc.changes.collect { draw() } }
        if (Store(this).loggedIn) scope.launch { Pc.status(this@PcTileService) }
    }

    override fun onStopListening() {
        watch?.cancel()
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
        val action = Pc.toggleAction(store)
        Pc.start(this, action, if (action == "sleep") Pc.UNDO_S else 0)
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

    private fun draw() {
        val tile = qsTile ?: return
        val store = Store(this)
        val state = Pc.shownState(store)
        val on = state == "on" || state == "waking"
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, if (on) R.drawable.ic_power else R.drawable.ic_bedtime)
        tile.state = when {
            !store.loggedIn -> Tile.STATE_UNAVAILABLE
            on -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = shortText(this, store)
        }
        tile.updateTile()
    }
}
