package io.github.kwiato.pimote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

// The pimote HTTP API (see the README in the repo root). Plain
// HttpURLConnection: a handful of small JSON calls do not need OkHttp.

@Serializable
data class PcStatus(
    val state: String = "unknown", // on | sleep | off | unknown
    val ping: Boolean? = null,
    val usb: String = "",
    val hid: Boolean = false,
    @SerialName("has_mac") val hasMac: Boolean = false,
    val version: String = "",
)

@Serializable
data class ScheduleEntry(
    val id: String = "",
    val action: String = "wake",
    val time: String = "02:00",
    val days: List<Int> = emptyList(),
    val enabled: Boolean = true,
    val label: String = "",
)

@Serializable
data class Device(
    val id: String,
    val name: String,
    val created: String,
    @SerialName("last_used") val lastUsed: String = "",
)

@Serializable private data class LoginReq(val password: String, val device: String)
@Serializable private data class LoginResp(val token: String, val id: String)
@Serializable private data class ScheduleBody(val entries: List<ScheduleEntry>)
@Serializable private data class ScheduleResp(val entries: List<ScheduleEntry>, val tz: String = "")
@Serializable private data class DevicesResp(val devices: List<Device>, val current: String = "")

data class Schedule(val entries: List<ScheduleEntry>, val tz: String)
data class Devices(val devices: List<Device>, val current: String)

/** An API error: [code] is the server's error string (wrong_password, no_mac…) or a local one. */
class ApiException(val code: String, val http: Int = 0) : IOException(code)

val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Turns "100.1.2.3", "pimote:5000" or "http://pimote.tail…/" into a base URL. */
fun normalizeServer(input: String): String {
    var s = input.trim().trimEnd('/')
    if (s.isEmpty()) return ""
    if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
    val afterScheme = s.substringAfter("://")
    val hostPort = afterScheme.substringBefore('/')
    val hasPort = if (hostPort.startsWith("[")) hostPort.contains("]:") else hostPort.contains(':')
    if (!hasPort) s = s.substringBefore("://") + "://" + hostPort + ":5000" + afterScheme.removePrefix(hostPort)
    return s
}

class Api(private val base: String, private val token: String?) {

    private fun call(method: String, path: String, body: String? = null, timeoutMs: Int = 8000): String {
        if (base.isEmpty()) throw ApiException("no_server")
        val c = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            setRequestProperty("Accept", "application/json")
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            body?.let { c.outputStream.use { o -> o.write(it.toByteArray()) } }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code >= 400) {
                val err = runCatching {
                    json.parseToJsonElement(text).let { (it as JsonObject)["error"]?.jsonPrimitive?.contentOrNull }
                }.getOrNull()
                throw ApiException(err ?: "http_$code", code)
            }
            return text
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException("unreachable")
        } finally {
            c.disconnect()
        }
    }

    /** Logs in with the password; returns the new device token. */
    fun login(password: String, device: String): String =
        json.decodeFromString<LoginResp>(call("POST", "/api/login", json.encodeToString(LoginReq(password, device)), 20000)).token

    fun status(): PcStatus = json.decodeFromString(call("GET", "/api/status", timeoutMs = 6000))

    fun action(action: String) {
        call("POST", "/api/action/$action")
    }

    fun schedule(): Schedule = json.decodeFromString<ScheduleResp>(call("GET", "/api/schedule")).let { Schedule(it.entries, it.tz) }

    fun saveSchedule(entries: List<ScheduleEntry>): List<ScheduleEntry> =
        json.decodeFromString<ScheduleResp>(call("PUT", "/api/schedule", json.encodeToString(ScheduleBody(entries)))).entries

    fun devices(): Devices = json.decodeFromString<DevicesResp>(call("GET", "/api/devices")).let { Devices(it.devices, it.current) }

    fun revoke(id: String) {
        call("DELETE", "/api/devices/$id")
    }

    fun logout() {
        call("POST", "/api/logout")
    }
}
