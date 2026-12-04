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
}
