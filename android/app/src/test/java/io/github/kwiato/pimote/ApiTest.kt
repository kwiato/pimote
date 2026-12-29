package io.github.kwiato.pimote

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class ApiTest {
    @Test fun normalizesServer() {
        assertEquals("http://100.64.1.2:5000", normalizeServer("100.64.1.2"))
        assertEquals("http://pimote:8080", normalizeServer(" pimote:8080/ "))
        assertEquals("http://pimote.tail1234.ts.net:5000", normalizeServer("http://pimote.tail1234.ts.net/"))
        assertEquals("https://pi:443", normalizeServer("https://pi:443"))
        assertEquals("http://[fd7a:115c:a1e0::1]:5000", normalizeServer("[fd7a:115c:a1e0::1]"))
        assertEquals("", normalizeServer("  "))
    }

    @Test fun parsesStatus() {
        val s = json.decodeFromString<PcStatus>("""{"state":"sleep","ping":false,"usb":"configured","hid":true,"has_mac":true,"version":"v2.0.0","extra":1}""")
        assertEquals("sleep", s.state)
        assertEquals(false, s.ping)
        assertEquals(true, s.hasMac)
    }

    @Test fun togglePicksActionFromState() {
        assertEquals("sleep", Pc.toggleAction("on"))
        for (s in listOf("sleep", "off", "unknown")) assertEquals("wake", Pc.toggleAction(s))
    }

    @Test fun parsesJob() {
        val s = json.decodeFromString<PcStatus>("""{"state":"on","job":{"id":"x","action":"sleep","origin":"phone","phase":"waiting","left_ms":8200},"failure":null}""")
        assertEquals(PcJob("sleep", "waiting", 8200), s.job)
        assertEquals(null, s.failure)
        // a Pi from before jobs
        assertEquals(null, json.decodeFromString<PcStatus>("""{"state":"on"}""").job)
        val f = json.decodeFromString<PcStatus>("""{"state":"off","job":null,"failure":{"action":"wake","error":"pc_did_not_react"}}""")
        assertEquals("pc_did_not_react", f.failure?.error)
    }

    @Test fun weekOrder() {
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 0), localeWeek(Locale.forLanguageTag("pl-PL")))
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), localeWeek(Locale.US))
        assertEquals("every day", daysText(emptyList(), "every day", Locale.US))
        assertEquals("Sun Sat", daysText(listOf(6, 0), "every day", Locale.US))
    }
}
