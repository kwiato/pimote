package io.github.kwiato.pimote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A command in progress, as the phone knows it. [local]: the Pi has not
 * confirmed it yet. [until] (epoch ms): when it is sent ("waiting") or given up
 * on ("sent").
 */
@Serializable
data class Busy(val action: String, val phase: String, val until: Long, val local: Boolean = false) {
    val waiting: Boolean get() = phase == "waiting"
}

/**
 * Server address, device token and the last known status. The token is
 * encrypted with an AES key that lives in the Android Keystore and never
 * leaves it, so a copy of the app's files is not a working token.
 */
class Store(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("pimote", Context.MODE_PRIVATE)

    var server: String
        get() = prefs.getString("server", "") ?: ""
        set(v) = prefs.edit().putString("server", v).apply()

    var token: String?
        get() = prefs.getString("token", null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(v) = prefs.edit().apply { if (v == null) remove("token") else putString("token", encrypt(v)) }.apply()

    val loggedIn: Boolean get() = server.isNotEmpty() && prefs.contains("token")

    /** Last status seen by anyone (app, tile, widget), for instant display. */
    var lastStatus: PcStatus?
        get() = prefs.getString("last_status", null)?.let { runCatching { json.decodeFromString<PcStatus>(it) }.getOrNull() }
        set(v) = prefs.edit().apply {
            if (v == null) remove("last_status") else putString("last_status", json.encodeToString(PcStatus.serializer(), v))
        }.apply()

    var lastStatusAt: Long
        get() = prefs.getLong("last_status_at", 0)
        set(v) = prefs.edit().putLong("last_status_at", v).apply()

    /** The command in progress, null = none. One whose time is up counts as none. */
    var busy: Busy?
        get() = prefs.getString("busy", null)
            ?.let { runCatching { json.decodeFromString<Busy>(it) }.getOrNull() }
            ?.takeIf { System.currentTimeMillis() < it.until + BUSY_GRACE_MS }
        set(v) = prefs.edit().apply {
            if (v == null) remove("busy") else putString("busy", json.encodeToString(Busy.serializer(), v))
        }.apply()

    /** Error code of the last command, until the next one or the next good status. */
    var lastError: String?
        get() = prefs.getString("last_error", null)
        set(v) = prefs.edit().apply { if (v == null) remove("last_error") else putString("last_error", v) }.apply()

    /** Ask for a fingerprint (or the screen lock) when the app opens. */
    var appLock: Boolean
        get() = prefs.getBoolean("app_lock", true)
        set(v) = prefs.edit().putBoolean("app_lock", v).apply()

    fun api() = Api(server, token)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(s: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = c.iv + c.doFinal(s.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(s: String): String {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        }
        return String(c.doFinal(b, 12, b.size - 12))
    }

    companion object {
        private const val ALIAS = "pimote-token"
        private const val BUSY_GRACE_MS = 10_000L
    }
}
