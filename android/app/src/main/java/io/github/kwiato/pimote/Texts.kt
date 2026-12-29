package io.github.kwiato.pimote

import android.content.Context

fun stateText(c: Context, state: String): String = c.getString(
    when (state) {
        "on" -> R.string.pc_state_on
        "sleep" -> R.string.pc_state_sleep
        "off" -> R.string.pc_state_off
        "checking" -> R.string.pc_state_checking
        "waking" -> R.string.pc_state_waking
        "sleeping" -> R.string.pc_state_sleeping
        "stopping" -> R.string.pc_state_stopping
        "sleep_soon" -> R.string.pc_state_sleep_soon
        "stop_soon" -> R.string.pc_state_stop_soon
        else -> R.string.pc_state_unknown
    }
)

fun errorText(c: Context, e: Throwable): String = errorText(c, (e as? ApiException)?.code)

fun errorText(c: Context, code: String?): String = c.getString(
    when (code) {
        "wrong_password" -> R.string.err_wrong_password
        "too_many_attempts" -> R.string.err_too_many_attempts
        "no_password_set" -> R.string.err_no_password_set
        "no_mac" -> R.string.err_no_mac
        "no_hid" -> R.string.err_no_hid
        "pc_not_listening" -> R.string.err_pc_not_listening
        "busy" -> R.string.err_busy
        "pc_did_not_react" -> R.string.err_pc_did_not_react
        "no_updater" -> R.string.update_too_old
        "update_running" -> R.string.update_running
        "no_network" -> R.string.err_update_no_network
        "rolled_back" -> R.string.err_update_rolled_back
        "timeout" -> R.string.err_update_timeout
        "update_failed", "install_failed", "no_release", "not_picked_up" -> R.string.err_update_failed
        "unauthorized" -> R.string.err_unauthorized
        "too_many_devices" -> R.string.err_too_many_devices
        "no_server" -> R.string.err_no_server
        "unreachable" -> R.string.err_unreachable
        else -> R.string.err_other
    }
)

/** State or error in two words, for the tile and the one-button widget. */
fun shortText(c: Context, store: Store): String = when (store.lastError.takeIf { store.busy == null }) {
    // A PC that did not take the key is asleep or off, and the state says so.
    null, "pc_not_listening" -> stateText(c, Pc.shownState(store))
    "unreachable" -> c.getString(R.string.err_short_unreachable)
    "pc_did_not_react" -> c.getString(R.string.err_short_no_reaction)
    else -> c.getString(R.string.err_short)
}

fun actionText(c: Context, action: String): String = c.getString(
    when (action) {
        Pc.CHECK -> R.string.pc_state_checking
        "wake" -> R.string.action_wake
        "sleep" -> R.string.action_sleep
        else -> R.string.action_poweroff
    }
)
