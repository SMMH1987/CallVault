/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import java.time.DayOfWeek
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretaryPolicyTest {
    private val work = CallContext("09120000000", 1, 0, DayOfWeek.SUNDAY, LocalTime.of(10, 0), isKnownContact = true, lineBusy = false)
    private fun cfg(vararg m: ActivationMode) = SecretaryConfig(enabled = true, modes = m.toSet())
    private fun answers(c: SecretaryConfig, x: CallContext) = SecretaryPolicy.decide(c, x) is Decision.Answer

    @Test fun disabled_never_answers() = assertFalse(answers(SecretaryConfig(false, setOf(ActivationMode.ALWAYS)), work))
    @Test fun always_answers() = assertEquals(Decision.Answer(ActivationMode.ALWAYS), SecretaryPolicy.decide(cfg(ActivationMode.ALWAYS), work))
    @Test fun after_rings_waits_then_answers() {
        assertFalse(answers(cfg(ActivationMode.AFTER_RINGS), work.copy(ringCount = 3)))
        assertTrue(answers(cfg(ActivationMode.AFTER_RINGS), work.copy(ringCount = 4)))
    }
    @Test fun after_five_unanswered() {
        assertFalse(answers(cfg(ActivationMode.AFTER_UNANSWERED), work.copy(unansweredInARow = 4)))
        assertTrue(answers(cfg(ActivationMode.AFTER_UNANSWERED), work.copy(unansweredInARow = 5)))
    }
    @Test fun off_hours_by_time_and_day() {
        assertFalse(answers(cfg(ActivationMode.OFF_HOURS), work))
        assertTrue(answers(cfg(ActivationMode.OFF_HOURS), work.copy(time = LocalTime.of(20, 0))))
        assertTrue(answers(cfg(ActivationMode.OFF_HOURS), work.copy(day = DayOfWeek.FRIDAY)))
    }
    @Test fun overflow_when_busy() = assertTrue(answers(cfg(ActivationMode.OVERFLOW), work.copy(lineBusy = true)))
    @Test fun unknown_numbers_only() {
        assertFalse(answers(cfg(ActivationMode.UNKNOWN_NUMBERS), work))
        assertTrue(answers(cfg(ActivationMode.UNKNOWN_NUMBERS), work.copy(isKnownContact = false)))
    }
    @Test fun manual_needs_request() {
        assertFalse(answers(cfg(ActivationMode.MANUAL), work))
        assertTrue(answers(cfg(ActivationMode.MANUAL), work.copy(manualRequest = true)))
    }
    @Test fun never_answer_list_wins_with_plus98_format() {
        val c = cfg(ActivationMode.ALWAYS).copy(neverAnswer = setOf("09120000000"))
        assertFalse(answers(c, work.copy(number = "+98 912 000 0000")))
    }
    @Test fun overnight_work_hours() {
        val h = WorkHours(setOf(DayOfWeek.SUNDAY), LocalTime.of(22, 0), LocalTime.of(6, 0))
        assertTrue(h.contains(DayOfWeek.SUNDAY, LocalTime.of(23, 0)))
        assertFalse(h.contains(DayOfWeek.SUNDAY, LocalTime.of(12, 0)))
    }
    @Test fun mode_keys_round_trip() = ActivationMode.entries.forEach { assertEquals(it, ActivationMode.fromKey(it.key)) }
    @Test fun takeover_flow() {
        val s = TakeoverState()
        assertTrue(s.secretaryMayTalk)
        assertTrue(s.requestTakeover())
        assertFalse(s.secretaryMayTalk)
        assertFalse(s.requestTakeover())
        s.handoverSpoken()
        assertEquals(TakeoverState.Owner.EMPLOYEE, s.owner)
    }

    @Test fun reads_flat_profile_keys() {
        val m = mapOf<String, Any?>("secretary_enabled" to true, "activate_after_unanswered" to "true", "after_unanswered" to 3.0,
            "activate_off_hours" to true, "work_start" to "08:30", "work_end" to "17:00", "never_answer" to listOf("0912 000 0000", ""))
        val c = SecretaryConfig.fromFlat { m[it] }
        assertTrue(c.enabled)
        assertEquals(setOf(ActivationMode.AFTER_UNANSWERED, ActivationMode.OFF_HOURS), c.modes)
        assertEquals(3, c.afterUnanswered)
        assertEquals(LocalTime.of(8, 30), c.workHours.start)
        assertEquals(setOf("0912 000 0000"), c.neverAnswer)
    }
    @Test fun empty_profile_is_off() {
        val c = SecretaryConfig.fromFlat { null }
        assertFalse(c.enabled)
        assertTrue(c.modes.isEmpty())
    }

    /** The flat keys the hub sends in GET /v1/device/setup "secretary" (one QR scan sets a new phone up). */
    @Test fun hub_setup_keys_are_read() {
        val hub = mapOf<String, Any?>("secretary_enabled" to true, "activate_after_rings" to true, "activate_off_hours" to true,
            "activate_always" to false, "after_rings" to 3, "work_days" to listOf(6, 7), "work_start" to "10:00",
            "work_end" to "18:00", "never_answer" to listOf("09121111111"))
        val c = SecretaryConfig.fromFlat { hub[it] }
        assertTrue(c.enabled)
        assertEquals(setOf(ActivationMode.AFTER_RINGS, ActivationMode.OFF_HOURS), c.modes)
        assertEquals(3, c.afterRings)
        assertEquals(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), c.workHours.days)
        assertEquals(LocalTime.of(10, 0), c.workHours.start)
        assertEquals(setOf("09121111111"), c.neverAnswer)
    }
}
