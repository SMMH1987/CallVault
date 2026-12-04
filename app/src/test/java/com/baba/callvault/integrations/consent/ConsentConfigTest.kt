/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.consent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentConfigTest {
    @Test fun noticeOnByDefault() = assertEquals(ConsentConfig.DEFAULT_NOTICE_FA, ConsentConfig().noticeBeforeRecording())
    @Test fun noticeCanBeSwitchedOff() = assertNull(ConsentConfig(recordingNoticeEnabled = false).noticeBeforeRecording())
    @Test fun persianDigitsKeyword() = assertTrue(ConsentConfig().isOptOut(" ۱۱ "))
    @Test fun persianWordKeyword() = assertTrue(ConsentConfig().isOptOut("لغو"))
    @Test fun normalTextIsNotOptOut() = assertFalse(ConsentConfig().isOptOut("سلام لغو سفارش"))
    @Test fun optOutSwitchOff() = assertFalse(ConsentConfig(smsOptOutEnabled = false).isOptOut("لغو"))
    @Test fun footerAddedOnce() {
        val c = ConsentConfig()
        val once = c.withFooter("سفارش ثبت شد", otp = false)
        assertEquals(once, c.withFooter(once, otp = false))
        assertTrue(once.endsWith("لغو۱۱"))
    }
    @Test fun noFooterOnOtp() = assertEquals("123", ConsentConfig().withFooter("123", otp = true))
    @Test fun blocklist() {
        val c = ConsentConfig()
        assertFalse(c.maySend(phoneOptedOut = true, otp = false))
        assertTrue(c.maySend(phoneOptedOut = true, otp = true))
        assertTrue(ConsentConfig(blocklistEnabled = false).maySend(phoneOptedOut = true, otp = false))
    }
    @Test fun flatKeys() {
        val m = mapOf("consent_recording_notice" to "false", "consent_blocklist" to "false")
        val c = ConsentConfig.fromFlat { m[it] }
        assertFalse(c.recordingNoticeEnabled); assertFalse(c.blocklistEnabled); assertTrue(c.smsOptOutEnabled)
    }
    @Test fun usageLines() {
        assertNull(UsageCounter.forCall("a", 0))
        assertEquals(UsageLine("call_minutes", 1.5, "call:a"), UsageCounter.forCall("a", 90))
        assertEquals("sms:x", UsageCounter.forSms("x").ref)
    }
}
