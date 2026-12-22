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

/** The one command the Pi is working on. waiting = not sent yet, sent = the PC has it. */
@Serializable
data class PcJob(
    val action: String,
    val phase: String = "sent",
    @SerialName("left_ms") val leftMs: Long = 0,
)

/** The last command failed after the Pi had accepted it. */
@Serializable
data class PcFailure(val action: String, val error: String)

@Serializable
data class PcStatus(
    val state: String = "unknown", // on | sleep | off | unknown
    val ping: Boolean? = null,
    val usb: String = "",
    val hid: Boolean = false,
    @SerialName("has_mac") val hasMac: Boolean = false,
    val version: String = "",
    val job: PcJob? = null,
    val failure: PcFailure? = null,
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

/** pimote on the Pi: its version, the latest release and how an update is going. */
@Serializable
data class PiUpdate(
    val version: String = "",
    val latest: String = "", // "" = the Pi could not check
    val available: Boolean = false,
    val supported: Boolean = false,
    val state: String = "idle", // idle | running | done | failed
    val error: String = "",
)

@Serializable private data class ActionResp(val job: PcJob? = null, val sent: Boolean = false)
@Serializable private data class LoginReq(val password: String, val device: String)
@Serializable private data class LoginResp(val token: String, val id: String)
@Serializable private data class ScheduleBody(val entries: List<ScheduleEntry>)
@Serializable private data class ScheduleResp(val entries: List<ScheduleEntry>, val tz: String = "")
@Serializable private data class DevicesResp(val devices: List<Device>, val current: String = "")

data class Schedule(val entries: List<ScheduleEntry>, val tz: String)
data class Devices(val devices: List<Device>, val current: String)

/** An API error: [code] is the server's error string (wrong_password, no_mac…) or a local one. */
class ApiException(val code: String, val http: Int = 0, val job: PcJob? = null) : IOException(code)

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
                val job = runCatching { json.decodeFromString<ActionResp>(text).job }.getOrNull()
                throw ApiException(err ?: "http_$code", code, job)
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

    /** Sends the action, after [delayS] seconds if given; null from a Pi older than 2.1, which has no jobs. */
    fun action(action: String, delayS: Int = 0): PcJob? {
        val q = if (delayS > 0) "?delay=$delayS" else ""
        return json.decodeFromString<ActionResp>(call("POST", "/api/action/$action$q")).job
    }

    /** Stops the command in progress; true when it had already gone out to the PC. */
    fun cancel(): Boolean = json.decodeFromString<ActionResp>(call("POST", "/api/cancel")).sent

    fun schedule(): Schedule = json.decodeFromString<ScheduleResp>(call("GET", "/api/schedule")).let { Schedule(it.entries, it.tz) }

    fun saveSchedule(entries: List<ScheduleEntry>): List<ScheduleEntry> =
        json.decodeFromString<ScheduleResp>(call("PUT", "/api/schedule", json.encodeToString(ScheduleBody(entries)))).entries

    fun update(): PiUpdate = json.decodeFromString(call("GET", "/api/update"))

    /** Asks the Pi to update itself to the latest release; it restarts pimote on the way. */
    fun startUpdate() {
        call("POST", "/api/update")
    }

    fun devices(): Devices = json.decodeFromString<DevicesResp>(call("GET", "/api/devices")).let { Devices(it.devices, it.current) }

    fun revoke(id: String) {
        call("DELETE", "/api/devices/$id")
    }

    fun logout() {
        call("POST", "/api/logout")
    }
}
