package com.baba.callvault.integrations.secretary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretaryAutoAnswerTest {
    @Test fun ringsAreCountedFromTheStartOfRinging() {
        assertEquals(1, SecretaryAutoAnswer.ringsAfter(0))
        assertEquals(1, SecretaryAutoAnswer.ringsAfter(4_999))
        assertEquals(4, SecretaryAutoAnswer.ringsAfter(15_000))   // "after 4 rings" = 15 s of ringing
        assertEquals(1, SecretaryAutoAnswer.ringsAfter(-50))
    }

    @Test fun unansweredStreak() {
        assertEquals(3, SecretaryAutoAnswer.nextUnanswered(2, answered = false))
        assertEquals(0, SecretaryAutoAnswer.nextUnanswered(7, answered = true))
    }

    @Test fun cachedProfileBecomesConfig() {
        val cfg = SecretaryAutoAnswer.config(
            """{"secretary_enabled":true,"activate_after_rings":true,"after_rings":3,"never_answer":"0912 000 0000"}""")!!
        assertTrue(cfg.enabled && cfg.modes == setOf(ActivationMode.AFTER_RINGS) && cfg.afterRings == 3)
        assertNull(SecretaryAutoAnswer.config("not json"))
        assertNull(SecretaryAutoAnswer.config(null))
    }

    @Test fun numberFromTheSecondRingBroadcastIsKept() {
        // A56, 7 Dec 2026 20:14: RINGING number=null, then 70 ms later RINGING with the number.
        assertEquals("09121234567", SecretaryAutoAnswer.laterNumber(null, "09121234567"))
        assertEquals("09121234567", SecretaryAutoAnswer.laterNumber("09121234567", null))
        assertEquals("09121234567", SecretaryAutoAnswer.laterNumber("09121234567", "0999"))
    }

    @Test fun offHoursAlertComesFromTheHubOrTheOldSwitch() {
        assertEquals("buzz", SecretaryAutoAnswer.config("""{"secretary_enabled":true}""")!!.offHoursAlert)
        assertEquals("panel", SecretaryAutoAnswer.config("""{"off_hours_staff_alert":"panel"}""")!!.offHoursAlert)
        assertEquals("ring", SecretaryAutoAnswer.config("""{"call_staff_off_hours":true}""")!!.offHoursAlert)
    }
}
