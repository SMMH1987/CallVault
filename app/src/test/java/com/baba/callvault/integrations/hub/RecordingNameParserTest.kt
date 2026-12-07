/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.integrations.hub

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class RecordingNameParserTest {
    private val tehran = TimeZone.getTimeZone("Asia/Tehran")
    private val now = 1_800_000_000_000L // 2027

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int) =
        Calendar.getInstance(tehran).apply { clear(); set(y, mo - 1, d, h, mi, s) }.timeInMillis

    @Test fun samsungNumber() {
        val p = RecordingNameParser.parse("Call recording 09121234567_241205_143012.m4a", tehran, now)!!
        assertEquals(at(2024, 12, 5, 14, 30, 12), p.startMs)
        assertEquals("09121234567", p.phone)
        assertNull(p.contactName)
    }

    @Test fun samsungContactName() {
        val p = RecordingNameParser.parse("Call recording Ali Rezaei_241205_143012.m4a", tehran, now)!!
        assertEquals("Ali Rezaei", p.contactName)
        assertNull(p.phone)
    }

    @Test fun persianNameAndFullYear() {
        val p = RecordingNameParser.parse("آقای رضایی 2025-01-31 09-05-00.mp3", tehran, now)!!
        assertEquals(at(2025, 1, 31, 9, 5, 0), p.startMs)
        assertEquals("آقای رضایی", p.contactName)
    }

    @Test fun internationalNumberCompact() {
        val p = RecordingNameParser.parse("+98 912 123 4567_20241205143012.amr", tehran, now)!!
        assertEquals("+98 912 123 4567", p.phone)
    }

    @Test fun noDateOrImpossibleDate() {
        assertNull(RecordingNameParser.parse("voice note.m4a", tehran, now))
        assertNull(RecordingNameParser.parse("x_241399_143012.m4a", tehran, now))
        assertNull(RecordingNameParser.parse("x_20990101_000000.m4a", tehran, now)) // future
    }

    @Test fun audioOnly() {
        assertTrue(RecordingNameParser.isAudio("a.M4A"))
        assertFalse(RecordingNameParser.isAudio("a.json"))
    }
}
