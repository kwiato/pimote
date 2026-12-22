package io.github.kwiato.pimote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import io.github.kwiato.pimote.MainActivity
import io.github.kwiato.pimote.Pc
import io.github.kwiato.pimote.PcTileService
import io.github.kwiato.pimote.R
import io.github.kwiato.pimote.Store
import io.github.kwiato.pimote.errorText
import io.github.kwiato.pimote.stateText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Two home-screen widgets, both drawn from Store.lastStatus:
 *  - large: state + "Turn on" and "Sleep" buttons; tapping the state refreshes it
 *  - toggle: one round button like the Quick Settings tile (tap = on / sleep)
 */
object Widgets {
    fun updateAll(context: Context) {
        val m = AppWidgetManager.getInstance(context)
        m.getAppWidgetIds(ComponentName(context, PcWidgetLarge::class.java)).forEach { m.updateAppWidget(it, large(context, null)) }
        m.getAppWidgetIds(ComponentName(context, PcWidgetToggle::class.java)).forEach { m.updateAppWidget(it, toggle(context)) }
    }

    fun large(context: Context, error: String?): RemoteViews {
        val store = Store(context)
        val state = store.lastStatus?.state ?: "unknown"
        return RemoteViews(context.packageName, R.layout.widget_large).apply {
            setTextViewText(R.id.w_state, if (store.loggedIn) stateText(context, state) else context.getString(R.string.widget_log_in))
            setTextViewText(R.id.w_detail, error ?: "")
            setInt(R.id.w_dot, "setColorFilter", dotColor(state))
            setOnClickPendingIntent(R.id.w_state_box, action(context, if (store.loggedIn) ACTION_REFRESH else ACTION_OPEN, 1))
            setOnClickPendingIntent(R.id.w_wake, action(context, ACTION_WAKE, 2))
            setOnClickPendingIntent(R.id.w_sleep, action(context, ACTION_SLEEP, 3))
        }
    }

    fun toggle(context: Context): RemoteViews {
        val store = Store(context)
        val state = store.lastStatus?.state ?: "unknown"
        val on = state in PcTileService.ON_STATES
        return RemoteViews(context.packageName, R.layout.widget_toggle).apply {
            setImageViewResource(R.id.t_icon, if (on) R.drawable.ic_power else R.drawable.ic_bedtime)
            setInt(R.id.t_bg, "setColorFilter", dotColor(state))
            setTextViewText(R.id.t_label, stateText(context, state))
            setOnClickPendingIntent(R.id.t_root, action(context, if (store.loggedIn) ACTION_TOGGLE else ACTION_OPEN, 4))
        }
    }

    fun dotColor(state: String): Int = when (state) {
        "on", "waking" -> 0xFF2E9E5B.toInt()
        "sleep", "sleeping" -> 0xFFD08A1E.toInt()
        "off", "stopping" -> 0xFF6B7280.toInt()
        else -> 0xFF9CA3AF.toInt()
    }

    private fun action(context: Context, what: String, req: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, req,
            Intent(context, WidgetActionReceiver::class.java).setAction(what),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    const val ACTION_REFRESH = "io.github.kwiato.pimote.REFRESH"
    const val ACTION_WAKE = "io.github.kwiato.pimote.WAKE"
    const val ACTION_SLEEP = "io.github.kwiato.pimote.SLEEP"
    const val ACTION_TOGGLE = "io.github.kwiato.pimote.TOGGLE"
    const val ACTION_OPEN = "io.github.kwiato.pimote.OPEN"
}

class PcWidgetLarge : AppWidgetProvider() {
    override fun onUpdate(context: Context, m: AppWidgetManager, ids: IntArray) {
        ids.forEach { m.updateAppWidget(it, Widgets.large(context, null)) }
        refreshInBackground(this, context)
    }
}

class PcWidgetToggle : AppWidgetProvider() {
    override fun onUpdate(context: Context, m: AppWidgetManager, ids: IntArray) {
        ids.forEach { m.updateAppWidget(it, Widgets.toggle(context)) }
        refreshInBackground(this, context)
    }
}

private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private fun refreshInBackground(r: BroadcastReceiver, context: Context) {
    if (!Store(context).loggedIn) return
    val pending = r.goAsync()
    scope.launch {
        try {
            Pc.status(context)
        } finally {
            pending.finish()
        }
    }
}

class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = Store(context)
        if (intent.action == Widgets.ACTION_OPEN || !store.loggedIn) {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val action = when (intent.action) {
            Widgets.ACTION_WAKE -> "wake"
            Widgets.ACTION_SLEEP -> "sleep"
            Widgets.ACTION_TOGGLE -> if (store.lastStatus?.state in PcTileService.ON_STATES) "sleep" else "wake"
            else -> null
        }
        val pending = goAsync()
        scope.launch {
            try {
                if (action == null) {
                    Pc.status(context)
                } else {
                    val r = Pc.act(context, action)
                    r.exceptionOrNull()?.let { e ->
                        AppWidgetManager.getInstance(context).let { m ->
                            m.getAppWidgetIds(ComponentName(context, PcWidgetLarge::class.java))
                                .forEach { m.updateAppWidget(it, Widgets.large(context, errorText(context, e))) }
                        }
                    }
                    // A broadcast may run ~10 s; check once the PC had time to react.
                    if (r.isSuccess) {
                        delay(7000)
                        Pc.status(context)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
