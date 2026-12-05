package com.baba.callvault.integrations.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairLinkTest {
    private val key = "hdv_" + "a".repeat(43)

    @Test fun readsTheHubsLink() {
        val p = PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fhamdabir-staging.co-ir.com%2F&key=$key")!!
        assertEquals("https://hamdabir-staging.co-ir.com", p.url)
        assertEquals(key, p.key)
        assertEquals("hamdabir-staging.co-ir.com", p.host)
    }

    @Test fun readsTheSingleUseCodeLink() {
        val code = "hdp_" + "c".repeat(43)
        val p = PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fhub.example&code=$code")!!
        assertEquals(code, p.code)
        assertNull(p.key)
        assertNull(PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fhub.example&code=$code&key=$key"))  // both
        assertNull(PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fhub.example&code=hdv_${"c".repeat(43)}"))
    }

    @Test fun emulatorLoopbackMayUseHttp() {
        assertEquals("http://10.0.2.2:8000", PairLink.parse("hamdabir://pair?url=http%3A%2F%2F10.0.2.2%3A8000&key=$key")!!.url)
    }

    @Test fun refusesWhatCouldLeakRecordings() {
        assertNull(PairLink.parse("hamdabir://pair?url=http%3A%2F%2Fevil.example&key=$key"))       // plain http
        assertNull(PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fa%40evil.example&key=$key"))  // user info
        assertNull(PairLink.parse("hamdabir://pair?url=https%3A%2F%2Fhub.example&key=hd_live_x"))   // not a device key
        assertNull(PairLink.parse("hamdabir://other?url=https%3A%2F%2Fhub.example&key=$key"))
        assertNull(PairLink.parse("https://pair?url=https%3A%2F%2Fhub.example&key=$key"))
        assertNull(PairLink.parse("hamdabir://pair"))
        assertNull(PairLink.parse(null))
    }
}
