package io.github.kwiato.pimote

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Fingerprint lock for the app: on open, and again after it was in the
 * background for longer than [GRACE_MS]. The screen lock (PIN, pattern) is the
 * fallback, so a wet finger never locks you out. Framework BiometricPrompt,
 * Android 11+; on older phones the lock is simply not offered.
 */
object AppLock {
    private const val GRACE_MS = 30_000L
    private const val AUTH = BIOMETRIC_STRONG or DEVICE_CREDENTIAL

    var unlocked by mutableStateOf(false)
        private set
    private var backgroundSince = 0L

    fun available(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 30 &&
            context.getSystemService(BiometricManager::class.java)?.canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

    /** Whether the lock screen should show now. */
    fun required(context: Context): Boolean {
        val store = Store(context)
        return store.loggedIn && store.appLock && available(context) && !unlocked
    }

    fun onStop() {
        backgroundSince = SystemClock.elapsedRealtime()
    }

    fun onStart() {
        if (unlocked && backgroundSince > 0 && SystemClock.elapsedRealtime() - backgroundSince > GRACE_MS) unlocked = false
    }

    /** Unlock without a prompt (right after logging in with the password). */
    fun grant() {
        unlocked = true
    }

    fun prompt(activity: Activity, onError: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            unlocked = true
            return
        }
        BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.lock_title))
            .setSubtitle(activity.getString(R.string.lock_subtitle))
            .setAllowedAuthenticators(AUTH)
            .build()
            .authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    unlocked = true
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    ) onError(errString.toString())
                }
            })
    }
}
