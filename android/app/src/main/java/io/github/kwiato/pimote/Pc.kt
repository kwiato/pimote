package io.github.kwiato.pimote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.kwiato.pimote.widget.Widgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one place the app, the tile and the widgets go through to read or change
 * the PC. One command at a time: [start] refuses a new one until the last is
 * done, and the Pi does the same for everyone who talks to it.
 */
object Pc {
    /** How long a tap on a widget or the tile, which ask nothing, can still be cancelled in the app. */
    const val UNDO_S = 10

    /** Busy.action while [toggle] asks for the state; never sent to the Pi. */
    const val CHECK = "check"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _changes = MutableStateFlow(0)

    /** Ticks on every change in Store that is worth a redraw. */
    val changes: StateFlow<Int> = _changes

    /**
     * Shows the action as in progress at once, then sends it. Returns false and
     * does nothing when a command is already in progress.
     */
    fun start(context: Context, action: String, delayS: Int = 0): Boolean {
        val app = context.applicationContext
        if (!claim(Store(app), action, delayS)) return false
        publish(app)
        scope.launch { send(app, action, delayS) }
        FollowJob.schedule(app)
        return true
    }

    /**
     * The one-button tile and widget: on or sleep, whichever the PC needs now.
     * Asks the Pi first, because the state in Store can be half an hour old. With
     * no answer nothing is sent. Returns false when a command is already in progress.
     */
    fun toggle(context: Context): Boolean {
        val app = context.applicationContext
        if (!claim(Store(app), CHECK, 0)) return false
        publish(app)
        scope.launch { checkAndSend(app) }
        FollowJob.schedule(app)
        return true
    }

    private suspend fun checkAndSend(context: Context) {
        val store = Store(context)
        val status = status(context).getOrElse {
            store.busy = null
            store.lastError = (it as? ApiException)?.code ?: "other"
            publish(context)
            return
        }
        // Someone else's command is in progress on the Pi, and shown by now: the tap is dropped.
        if (status.job != null) return
        val action = toggleAction(status.state)
        val delayS = if (action == "sleep") UNDO_S else 0
        store.lastError = null
        store.busy = sending(action, delayS)
        publish(context)
        send(context, action, delayS)
    }

    @Synchronized
    private fun claim(store: Store, action: String, delayS: Int): Boolean {
        if (store.busy != null) return false
        store.lastError = null
        store.busy = sending(action, delayS)
        return true
    }

    private fun sending(action: String, delayS: Int) =
        Busy(action, if (delayS > 0) "waiting" else "sent", System.currentTimeMillis() + SEND_MS, local = true)

    private suspend fun send(context: Context, action: String, delayS: Int) {
        val store = Store(context)
        val e = runCatching { store.api().action(action, delayS) }
            .onSuccess { if (it != null) store.busy = it.toBusy() }
            .exceptionOrNull()
        if (e != null) {
            val job = (e as? ApiException)?.job
            store.busy = job?.toBusy()
            // The Pi answered, so the state shown here was wrong: get the right one.
            if (job == null && (e as? ApiException)?.code != "unreachable") status(context)
            // Someone else already told the PC to do the same: not an error.
            if (job?.action != action) store.lastError = (e as? ApiException)?.code ?: "other"
        }
        publish(context)
    }

    suspend fun status(context: Context): Result<PcStatus> = withContext(Dispatchers.IO) {
        val store = Store(context)
        val before = store.busy
        runCatching { store.api().status() }.onSuccess {
            store.lastStatus = it
            store.lastStatusAt = System.currentTimeMillis()
            store.lastError = it.failure?.error
            // No job on the Pi: ours is done, unless it was only being sent when this was asked.
            if (it.job != null) store.busy = it.job.toBusy()
            else if (before?.local == false && store.busy?.local == false) store.busy = null
        }.also { publish(context) }
    }

    /** Stops the command in progress; true when it had already gone out to the PC. */
    suspend fun cancel(context: Context): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching { Store(context).api().cancel() }.onSuccess {
            Store(context).busy = null
            status(context)
        }
    }

    /** Keeps the state fresh until the command in progress is done. */
    suspend fun follow(context: Context) {
        val store = Store(context)
        while (store.busy != null) {
            delay(2000)
            if (store.busy != null) status(context)
        }
        // Also redraws when the command only ran out of time.
        if (store.lastError == null) status(context)
    }

    private fun PcJob.toBusy() = Busy(action, phase, System.currentTimeMillis() + leftMs)

    /** What a one-button tile or widget does to a PC in this state. */
    fun toggleAction(state: String): String = if (state == "on") "sleep" else "wake"

    /** Whether the tile and the one-button widget show the PC as on; a check in progress keeps the last look. */
    fun looksOn(store: Store): Boolean = when (shownState(store)) {
        "on", "waking" -> true
        "checking" -> store.lastStatus?.state == "on"
        else -> false
    }

    /** The state to show: the command in progress, otherwise the last known one. */
    fun shownState(store: Store): String = store.busy?.let {
        when (it.action) {
            CHECK -> "checking"
            "wake" -> "waking"
            "sleep" -> if (it.waiting) "sleep_soon" else "sleeping"
            else -> if (it.waiting) "stop_soon" else "stopping"
        }
    } ?: store.lastStatus?.state ?: "unknown"

    /** Everything on screen redraws from Store. */
    fun publish(context: Context) {
        _changes.update { it + 1 }
        Widgets.updateAll(context)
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

    // Connect and read timeout of a request, together.
    private const val SEND_MS = 16_000L
}
