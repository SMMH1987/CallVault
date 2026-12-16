/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The SIM gateway's safety rules: they must hold whatever the hub sends. */
class SmsPolicyTest {

    private val live = SmsConfig.parse(
        """{"enabled":true,"dry_run":false,"daily_cap":40,"min_gap_seconds":20,"inbound_senders":["Bank Mellat","+98 21 1234 5678"]}"""
    )!!
    private fun item(to: String = "09121234567", kind: String = "transactional") = OutboxItem("m1", to, "سلام", null, kind)
    private val now = 1_000_000_000L

    @Test
    fun missingDryRunMeansTestModeAndLimitsCannotBeLoosened() {
        val c = SmsConfig.parse("""{"enabled":true,"daily_cap":5000,"min_gap_seconds":1}""")!!
        assertTrue(c.dryRun)
        assertEquals(500, c.dailyCap)   // hard ceiling; 41-500 is allowed with a hub-side warning
        assertEquals(100, SmsConfig.parse("""{"daily_cap":100}""")!!.dailyCap)
        assertEquals(40, SmsConfig.parse("""{"enabled":true}""")!!.dailyCap)   // no cap from the hub = safe 40
        assertEquals(5, c.minGapSeconds)
        assertEquals(5, SmsConfig.parse("""{"enabled":true}""")!!.minGapSeconds)
        assertNull(SmsConfig.parse("not json"))
    }

    @Test
    fun dryRunSendsOnlyToTestPhones() {
        val c = SmsConfig.parse("""{"enabled":true,"dry_run":true,"test_phones":["+98 912 123 4567"]}""")!!
        assertEquals(SendDecision.Send, SmsRules.decide(item("۰۹۱۲۱۲۳۴۵۶۷"), c, emptyList(), now))
        assertEquals(SendDecision.Refuse("dry_run_blocked"), SmsRules.decide(item("09350000000"), c, emptyList(), now))
    }

    @Test
    fun marketingAndHubOffAreRefused() {
        assertEquals(SendDecision.Refuse("marketing_not_from_sim"), SmsRules.decide(item(kind = "marketing"), live, emptyList(), now))
        assertEquals(SendDecision.Refuse("sms_disabled"), SmsRules.decide(item(), live.copy(enabled = false), emptyList(), now))
        assertEquals(SendDecision.Refuse("bad_number"), SmsRules.decide(item("123"), live, emptyList(), now))
    }

    @Test
    fun gapAndDailyCap() {
        assertEquals(SendDecision.Wait(15_000), SmsRules.decide(item(), live, listOf(now - 5_000), now))
        assertEquals(SendDecision.Send, SmsRules.decide(item(), live, listOf(now - 21_000), now))
        val full = (1..40).map { now - it * 60_000L }
        assertEquals(SendDecision.CapReached, SmsRules.decide(item(), live, full, now))
        // Sends older than a day no longer count.
        val old = (1..40).map { now - SmsRules.DAY_MS - it }
        assertEquals(SendDecision.Send, SmsRules.decide(item(), live, old, now))
    }

    @Test
    fun onlyAllowedSendersAreForwarded() {
        assertTrue(SmsRules.isAllowedSender("BANK MELLAT", live.inboundSenders))
        assertTrue(SmsRules.isAllowedSender("+982112345678", live.inboundSenders))
        assertFalse(SmsRules.isAllowedSender("09121234567", live.inboundSenders))
        assertFalse(SmsRules.isAllowedSender("Bank", live.inboundSenders))
        assertFalse(SmsRules.isAllowedSender(null, live.inboundSenders))
    }

    @Test
    fun outboxParsesWrappedOrBareAndDropsIncompleteRows() {
        val a = OutboxItem.parseList("""{"messages":[{"id":"a","to":"0912","text":"x","sim_slot":1,"kind":"otp"},{"id":"b","to":""}]}""")
        assertEquals(listOf("a"), a.map { it.id })
        assertEquals(1, a.single().simSlot)
        assertEquals("otp", a.single().kind)
        assertEquals(1, OutboxItem.parseList("""[{"id":"c","to":"0912","text":"y"}]""").size)
    }

    @Test
    fun eachSimHasItsOwnLimitsAndAnOlderHubKeepsTheGeneralOnes() {
        val c = SmsConfig.parse("""{"enabled":true,"dry_run":false,"daily_cap":40,"min_gap_seconds":20,
            "sim_limits":[{"slot":0,"daily_cap":1,"min_gap_seconds":5},{"slot":1,"daily_cap":9000,"min_gap_seconds":1}]}""")!!
        assertEquals(SendDecision.CapReached, SmsRules.decide(item(), c.forSlot(0), listOf(now - 60_000), now))
        assertEquals(SendDecision.Wait(4_000), SmsRules.decide(item(), c.forSlot(1), listOf(now - 1_000), now))
        assertEquals(500, c.forSlot(1).dailyCap)
        assertEquals(501, c.totalDailyCap)
        assertEquals(20, live.forSlot(1).minGapSeconds)
    }

    @Test
    fun androidsOwnThirtyPartsPerMinuteIsNeverExceeded() {
        val sent = List(28) { now - 50_000L } + now
        assertEquals(0L, SmsRules.androidWaitMs(sent, 1, now))
        assertEquals(10_001L, SmsRules.androidWaitMs(sent, 2, now))
        assertEquals(0L, SmsRules.androidWaitMs(sent, 2, now + 10_001))
        assertEquals(0L, SmsRules.androidWaitMs(emptyList(), 31, now))
    }

    @Test
    fun capWaitStopsLeasingUntilTheOldestSendIsADayOld() {
        val now = 10L * SmsRules.DAY_MS
        assertEquals(0L, SmsRules.capWaitMs(listOf(now - 1000), 2, now))
        val sent = listOf(now - 5 * 3_600_000L, now - 60_000L)
        assertEquals(SmsRules.DAY_MS - 5 * 3_600_000L, SmsRules.capWaitMs(sent, 2, now))
    }
}
