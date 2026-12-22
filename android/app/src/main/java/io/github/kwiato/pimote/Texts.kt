package io.github.kwiato.pimote

import android.content.Context

fun stateText(c: Context, state: String): String = c.getString(
    when (state) {
        "on" -> R.string.pc_state_on
        "sleep" -> R.string.pc_state_sleep
        "off" -> R.string.pc_state_off
        "waking" -> R.string.pc_state_waking
        "sleeping" -> R.string.pc_state_sleeping
        "stopping" -> R.string.pc_state_stopping
        else -> R.string.pc_state_unknown
    }
)

fun errorText(c: Context, e: Throwable): String = c.getString(
    when ((e as? ApiException)?.code) {
        "wrong_password" -> R.string.err_wrong_password
        "too_many_attempts" -> R.string.err_too_many_attempts
        "no_password_set" -> R.string.err_no_password_set
        "no_mac" -> R.string.err_no_mac
        "no_hid" -> R.string.err_no_hid
        "pc_not_listening" -> R.string.err_pc_not_listening
        "unauthorized" -> R.string.err_unauthorized
        "too_many_devices" -> R.string.err_too_many_devices
        "no_server" -> R.string.err_no_server
        "unreachable" -> R.string.err_unreachable
        else -> R.string.err_other
    }
)

fun actionText(c: Context, action: String): String = c.getString(
    when (action) {
        "wake" -> R.string.action_wake
        "sleep" -> R.string.action_sleep
        else -> R.string.action_poweroff
    }
)
