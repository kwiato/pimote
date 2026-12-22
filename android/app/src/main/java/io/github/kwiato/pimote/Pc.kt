package io.github.kwiato.pimote

import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.service.quicksettings.TileService
import io.github.kwiato.pimote.widget.Widgets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The one place the app, the tile and the widgets go through to read or change the PC. */
object Pc {
    suspend fun status(context: Context): Result<PcStatus> = withContext(Dispatchers.IO) {
        val store = Store(context)
        runCatching { store.api().status() }.onSuccess {
            store.lastStatus = it
            store.lastStatusAt = System.currentTimeMillis()
        }.also { publish(context) }
    }

    suspend fun act(context: Context, action: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { Store(context).api().action(action) }.also {
            // What the PC did shows a few seconds later; mark it as in progress.
            if (it.isSuccess) {
                val store = Store(context)
                store.lastStatus = (store.lastStatus ?: PcStatus()).copy(state = pendingState(action))
                store.lastStatusAt = System.currentTimeMillis()
            }
            publish(context)
        }
    }

    fun pendingState(action: String) = when (action) {
        "wake" -> "waking"
        "sleep" -> "sleeping"
        else -> "stopping"
    }

    /** Tile and widgets redraw from Store.lastStatus. */
    fun publish(context: Context) {
        Widgets.updateAll(context)
        runCatching { TileService.requestListeningState(context, ComponentName(context, PcTileService::class.java)) }
    }

    fun vpnUp(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        // With a VPN up, the VPN is the active network.
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /** Opens the Tailscale app; false when it is not installed. */
    fun openTailscale(context: Context): Boolean {
        val i = context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn") ?: return false
        context.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
