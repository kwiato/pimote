package io.github.kwiato.pimote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import io.github.kwiato.pimote.MainActivity
import io.github.kwiato.pimote.Pc
import io.github.kwiato.pimote.R
import io.github.kwiato.pimote.Store
import io.github.kwiato.pimote.errorText
import io.github.kwiato.pimote.shortText
import io.github.kwiato.pimote.stateText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Two home-screen widgets, both drawn from Store:
 *  - large: state + "Turn on" and "Sleep" buttons; tapping the state refreshes it
 *  - toggle: one round button like the Quick Settings tile (tap = on / sleep)
 * While a command is in progress both show a spinner and ignore taps on the
 * buttons; the large one opens the app, where the command can be cancelled.
 */
object Widgets {
    fun updateAll(context: Context) {
        val m = AppWidgetManager.getInstance(context)
        m.getAppWidgetIds(ComponentName(context, PcWidgetLarge::class.java)).forEach { m.updateAppWidget(it, large(context)) }
        m.getAppWidgetIds(ComponentName(context, PcWidgetToggle::class.java)).forEach { m.updateAppWidget(it, toggle(context)) }
    }

    fun large(context: Context): RemoteViews {
        val store = Store(context)
        val state = Pc.shownState(store)
        val busy = store.busy
        val detail = when {
            busy != null -> if (busy.waiting) context.getString(R.string.widget_tap_to_cancel) else ""
            else -> store.lastError?.let { errorText(context, it) } ?: ""
        }
        return RemoteViews(context.packageName, R.layout.widget_large).apply {
            setTextViewText(R.id.w_state, if (store.loggedIn) stateText(context, state) else context.getString(R.string.widget_log_in))
            setTextViewText(R.id.w_detail, detail)
            setInt(R.id.w_dot, "setColorFilter", dotColor(state))
            setViewVisibility(R.id.w_dot, if (busy == null) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.w_progress, if (busy == null) View.GONE else View.VISIBLE)
            // Dimmed, not disabled: if nothing redraws the widget, a disabled button would stay dead.
            val text = context.getColor(if (busy == null) R.color.widget_text else R.color.widget_text_off)
            setTextColor(R.id.w_wake, text)
            setTextColor(R.id.w_sleep, text)
            setOnClickPendingIntent(R.id.w_state_box, if (store.loggedIn && busy == null) action(context, ACTION_REFRESH, 1) else openApp(context))
            setOnClickPendingIntent(R.id.w_wake, if (store.loggedIn) action(context, ACTION_WAKE, 2) else openApp(context))
            setOnClickPendingIntent(R.id.w_sleep, if (store.loggedIn) action(context, ACTION_SLEEP, 3) else openApp(context))
        }
    }

    fun toggle(context: Context): RemoteViews {
        val store = Store(context)
        val state = Pc.shownState(store)
        val busy = store.busy != null
        val on = state == "on" || state == "waking"
        return RemoteViews(context.packageName, R.layout.widget_toggle).apply {
            setImageViewResource(R.id.t_icon, if (on) R.drawable.ic_power else R.drawable.ic_bedtime)
            setInt(R.id.t_bg, "setColorFilter", dotColor(state))
            setViewVisibility(R.id.t_progress, if (busy) View.VISIBLE else View.GONE)
            setTextViewText(R.id.t_label, if (store.loggedIn) shortText(context, store) else context.getString(R.string.widget_log_in_short))
            setOnClickPendingIntent(R.id.t_root, if (store.loggedIn) action(context, ACTION_TOGGLE, 4) else openApp(context))
        }
    }

    fun dotColor(state: String): Int = when (state) {
        "on", "waking" -> 0xFF2E9E5B.toInt()
        "sleep", "sleeping", "sleep_soon" -> 0xFFD08A1E.toInt()
        "off", "stopping", "stop_soon" -> 0xFF6B7280.toInt()
        else -> 0xFF9CA3AF.toInt()
    }

    private fun action(context: Context, what: String, req: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, req,
            // Foreground: someone is looking at the button, so ahead of the other broadcasts.
            Intent(context, WidgetActionReceiver::class.java).setAction(what).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    const val ACTION_REFRESH = "io.github.kwiato.pimote.REFRESH"
    const val ACTION_WAKE = "io.github.kwiato.pimote.WAKE"
    const val ACTION_SLEEP = "io.github.kwiato.pimote.SLEEP"
    const val ACTION_TOGGLE = "io.github.kwiato.pimote.TOGGLE"
}

class PcWidgetLarge : AppWidgetProvider() {
    override fun onUpdate(context: Context, m: AppWidgetManager, ids: IntArray) {
        ids.forEach { m.updateAppWidget(it, Widgets.large(context)) }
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

/**
 * Taps on widget buttons. Must return at once: Android delivers broadcasts one
 * by one, so taps made while one is still being handled would pile up and run
 * later. Taps during a command are dropped by Pc.start.
 */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = Store(context)
        if (!store.loggedIn) {
            Widgets.updateAll(context)
            return
        }
        val action = when (intent.action) {
            Widgets.ACTION_WAKE -> "wake"
            Widgets.ACTION_SLEEP -> "sleep"
            Widgets.ACTION_TOGGLE -> Pc.toggleAction(store)
            else -> return refreshInBackground(this, context)
        }
        Pc.start(context, action, if (action == "sleep") Pc.UNDO_S else 0)
    }
}
