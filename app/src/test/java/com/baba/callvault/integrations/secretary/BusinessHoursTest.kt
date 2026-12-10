/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Mirrors the hub's test of trust.is_working_time() (hub PR 25), case for case. */
class BusinessHoursTest {
    private val utc = ZoneId.of("UTC")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 12, 10, h, m, 0, 0, utc)   // Thursday 10 Dec 2026 (UTC)
    private val officeWeek = mapOf("6" to "08:00-17:00", "7" to "08:00-17:00", "1" to "08:00-17:00", "2" to "08:00-17:00",
        "3" to "08:00-17:00", "4" to "08:00-13:00")
    private val flowerShop = (1..7).associate { it.toString() to "08:00-24:00" }

    private fun cfg(vararg kv: Pair<String, Any?>) = SecretaryConfig.fromFlat(mapOf(*kv)::get)
    private fun open(c: SecretaryConfig, t: ZonedDateTime) = c.inWorkHours(t.withZoneSameInstant(c.zone))

    @Test fun unconfirmedHoursAreNeverOff() =
        assertTrue(open(cfg("hours_confirmed" to false), at(9, 39)))

    @Test fun defaultWeekClosesThursday() =
        assertFalse(open(cfg("hours_confirmed" to true), at(9, 39)))                 // 13:09 Tehran, Sat-Wed week

    @Test fun flowerShopUntilMidnight() {
        val c = cfg("hours_confirmed" to true, "day_hours" to flowerShop)
        assertTrue(open(c, at(9, 39)))
        assertTrue(open(c, at(20, 0)))                                                // 23:30 Tehran
    }

    @Test fun iranOfficeHalfThursday() {
        val c = cfg("hours_confirmed" to true, "day_hours" to officeWeek)
        assertTrue(open(c, at(8, 0)))                                                 // 11:30 Thu Tehran
        assertFalse(open(c, at(10, 0)))                                               // 13:30 Thu Tehran
    }

    @Test fun ownTimeZone() =
        assertTrue(open(cfg("hours_confirmed" to true, "day_hours" to officeWeek, "timezone" to "Europe/Berlin"), at(11, 0)))  // 12:00 Berlin

    @Test fun olderHubWithoutTheKeyKeepsItsWeek() =
        assertFalse(open(cfg(), at(9, 39)))

    @Test fun badZoneFallsBackToTehran() =
        assertTrue(cfg("timezone" to "Mars/Base").zone == SecretaryConfig.TEHRAN)

    @Test fun spans() {
        assertTrue(SecretaryConfig.span("08:00-24:00") == (480 to 1440))
        assertTrue(SecretaryConfig.span("20:00-00:00") == (1200 to 1440))
        assertTrue(SecretaryConfig.span("nonsense") == null)
    }
}
