package com.baba.callvault.data.cases

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class CasesTest {
    private val day = 24L * 3600 * 1000
    private fun call(key: String, phone: String?, t: Long, incoming: Boolean = true, outcome: String = "answered",
                     hub: String? = null, rec: String? = null) =
        Cases.Call(key, phone, null, t, incoming, outcome, 10, null, hub, rec)

    @Test fun `iranian number forms fold together`() {
        assertEquals("09121234567", Cases.normalizePhone("+98 912 123 4567"))
        assertEquals("09121234567", Cases.normalizePhone("00989121234567"))
        assertEquals("09121234567", Cases.normalizePhone("9121234567"))
        assertNull(Cases.normalizePhone(""))
    }

    @Test fun `groups by number newest first and joins recording to hub call`() {
        val hub = listOf(call("hub:a", "+989121234567", 3 * day, hub = "a"), call("hub:b", "02188", 1 * day, hub = "b"))
        val local = listOf(call("rec:x", "09121234567", 3 * day, rec = "x.m4a"), call("rec:y", "09121234567", 2 * day, rec = "y.m4a"))
        val cases = Cases.build(hub, local) { if (it == "x.m4a") "a" else null }
        assertEquals(2, cases.size)
        val first = cases[0]
        assertEquals(listOf("hub:a", "rec:y"), first.calls.map { it.key })
        assertEquals("x.m4a", first.calls[0].recordingName)
    }

    @Test fun `hub copy without a number stays in the phone's case`() {
        val hub = listOf(call("hub:a", null, 3 * day, hub = "a"))
        val local = listOf(call("rec:x", "09121234567", 3 * day, rec = "x.m4a"), call("rec:y", "09121234567", 2 * day, rec = "y.m4a"))
        val cases = Cases.build(hub, local) { if (it == "x.m4a") "a" else null }
        assertEquals(1, cases.size)
        assertEquals(2, cases[0].calls.size)
    }

    @Test fun `one case per person even when some calls carry no number`() {
        fun named(key: String, phone: String?, t: Long, name: String) = Cases.Call(key, phone, name, t, true, "answered", 10, null, null, "$key.m4a")
        val local = listOf(named("a", "09121234567", 3 * day, "Hamed Salehi"), named("b", null, 2 * day, "Hamed  Salehi"),
            named("c", null, 1 * day, "hamed salehi"), named("d", null, 1 * day, "Jamal"), named("e", null, 0, "Jamal"))
        val cases = Cases.build(emptyList(), local) { null }
        assertEquals(2, cases.size)
        assertEquals(3, cases.first { it.phone != null }.calls.size)
        assertEquals(2, cases.first { it.phone == null }.calls.size)
    }

    @Test fun `two numbers of one contact are one case`() {
        fun named(key: String, phone: String?, t: Long, name: String) = Cases.Call(key, phone, name, t, true, "answered", 10, null, null, "$key.m4a")
        val cases = Cases.build(emptyList(), listOf(named("a", "09121111111", 2 * day, "Mydear Jan"), named("b", "09352222222", day, "Mydear Jan"))) { null }
        assertEquals(1, cases.size)
        assertEquals(2, cases[0].calls.size)
    }

    @Test fun `calls without a number are not lumped together`() {
        val cases = Cases.build(listOf(call("hub:1", null, 1, hub = "1"), call("hub:2", null, 2, hub = "2")), emptyList()) { null }
        assertEquals(2, cases.size)
    }

    @Test fun `pending only while the newest call is a missed incoming one`() {
        val missed = call("m", "0912", 2 * day, outcome = "no_answer")
        assertTrue(Cases.Case("k", "0912", null, listOf(missed)).pending)
        val calledBack = call("o", "0912", 3 * day, incoming = false)
        assertFalse(Cases.Case("k", "0912", null, listOf(calledBack, missed)).pending)
    }

    @Test fun `range filter and neighbours`() {
        val now = 100 * day
        val calls = listOf(call("c", "1", now - day), call("b", "1", now - 10 * day), call("a", "1", now - 60 * day))
        assertEquals(1, Cases.within(calls, Cases.Range.WEEK, now).size)
        assertEquals(2, Cases.within(calls, Cases.Range.MONTH, now).size)
        assertEquals(3, Cases.within(calls, Cases.Range.ALL, now).size)
        val (older, newer) = Cases.neighbours(Cases.Case("k", "1", null, calls), "b")
        assertEquals("a", older?.key); assertEquals("c", newer?.key)
    }

    @Test fun `month bands group by month and place days 0 to 1`() {
        val utc = TimeZone.getTimeZone("UTC")
        // 1 Jan 2026 and 31 Jan 2026 and 1 Feb 2026, UTC
        val jan1 = 1767225600000L
        val bands = Cases.monthBands(listOf(call("x", "1", jan1 + 30 * day), call("y", "1", jan1), call("z", "1", jan1 + 31 * day)),
            Cases.gregorianMonth(utc))
        assertEquals(2, bands.size)
        assertEquals(listOf(0f, 1f), bands[0].dots.map { it.second })
        assertEquals(0f, bands[1].dots.single().second)
    }

    @Test fun `missing summary fields are listed`() {
        assertEquals(listOf("intent", "objections", "tasks"), Cases.missingFields { it == "result" || it == "next_step" })
    }
}
