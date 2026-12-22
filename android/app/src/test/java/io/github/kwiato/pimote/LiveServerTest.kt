package io.github.kwiato.pimote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Runs against a real `pimote serve` when PIMOTE_TEST_URL is set (see the repo Makefile). */
class LiveServerTest {
    private val url = System.getenv("PIMOTE_TEST_URL") ?: ""
    private val pw = System.getenv("PIMOTE_TEST_PASSWORD") ?: ""

    @Test fun roundTrip() {
        assumeTrue(url.isNotEmpty())
        val bad = runCatching { Api(url, null).login("wrong password", "test") }.exceptionOrNull() as ApiException
        assertEquals("wrong_password", bad.code)
        val token = Api(url, null).login(pw, "junit")
        val api = Api(url, token)
        assertTrue(api.status().state in setOf("on", "sleep", "off", "unknown"))
        val saved = api.saveSchedule(listOf(ScheduleEntry(action = "wake", time = "02:00", days = listOf(1, 2, 3, 4, 5))))
        assertEquals(1, saved.size)
        assertTrue(saved[0].id.isNotEmpty())
        assertEquals(saved, api.schedule().entries)
        val bad2 = runCatching { api.saveSchedule(listOf(ScheduleEntry(time = "25:00"))) }.exceptionOrNull() as ApiException
        assertTrue(bad2.code.startsWith("entry 1"))
        // One command at a time, against a fake PC that answers ping.
        if (System.getenv("PIMOTE_TEST_PC") != null) {
            val job = api.action("sleep", 30)
            assertEquals("waiting", job?.phase)
            assertTrue(job!!.leftMs in 25_000..30_000)
            val busy = runCatching { api.action("wake") }.exceptionOrNull() as ApiException
            assertEquals("busy", busy.code)
            assertEquals("sleep", busy.job?.action)
            assertEquals("sleep", api.status().job?.action)
            assertEquals(false, api.cancel())
            assertEquals(null, api.status().job)
            assertEquals("sent", api.action("sleep")?.phase)
            assertEquals(true, api.cancel())
        }
        assertEquals(false, api.update().supported)
        assertEquals("no_updater", (runCatching { api.startUpdate() }.exceptionOrNull() as ApiException).code)
        val d = api.devices()
        assertTrue(d.devices.any { it.id == d.current && it.name == "junit" })
        api.logout()
        val gone = runCatching { api.status() }.exceptionOrNull() as ApiException
        assertEquals("unauthorized", gone.code)
        assertEquals("unreachable", (runCatching { Api("http://127.0.0.1:1", null).status() }.exceptionOrNull() as ApiException).code)
    }
}
