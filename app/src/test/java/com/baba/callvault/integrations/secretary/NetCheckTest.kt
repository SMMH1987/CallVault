package com.baba.callvault.integrations.secretary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NetCheckTest {
    private fun r(up: Int?, rtt: Int? = 200, net: String = "wifi") = NetCheck.Result(net, "a1b2", false, up, rtt, 150)

    @Test fun `verdict follows the upload the secretary needs`() {
        assertEquals("bad", r(70).verdict)          // A56 7 Dec Wi-Fi 1: 9-12 KB/s = 72-96 kbit/s
        assertEquals("slow", r(120).verdict)
        assertEquals("good", r(3_600).verdict)      // Wi-Fi 2: 440-550 KB/s
        assertEquals("bad", r(null, net = "none").verdict)
    }

    @Test fun `report has labels and numbers only`() {
        val j = r(88).toJson("manual")
        assertEquals("wifi", j.getString("network"))
        assertEquals(88, j.getInt("up_kbps"))
        assertFalse(j.toString().contains("http"))
    }

    @Test fun `errors lose hosts, addresses and service names`() {
        val s = SecretaryTiming.scrub("stt socket: failed to connect to stt-rt.soniox.com/34.120.1.2:443 (wss://stt-rt.soniox.com/x)")
        assertFalse(s.contains("soniox", ignoreCase = true))
        assertFalse(s.contains("34.120"))
        assertFalse(s.contains("wss://"))
    }
}
