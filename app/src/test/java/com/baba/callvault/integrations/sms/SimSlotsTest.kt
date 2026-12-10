/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** SIM slot matching and which incoming SMS may leave the phone. */
class SimSlotsTest {
    private val sims = listOf(SimSlots.Sim(3, "8998011234567890123", 0), SimSlots.Sim(7, "8998020000000000001", 1))

    @Test
    fun subscriptionIdOrIccIdFindTheSlot() {
        assertEquals(0, SimSlots.match("3", sims))
        assertEquals(1, SimSlots.match("7", sims))
        assertEquals(1, SimSlots.match("8998020000000000001", sims))
        assertEquals(0, SimSlots.match("899801123456789012", sims))      // some phones drop the check digit
        assertNull(SimSlots.match("42", sims))
        assertNull(SimSlots.match(null, sims))
        assertNull(SimSlots.match("", sims))
    }

    private val cfg = SmsConfig.parse(
        """{"enabled":true,"dry_run":false,"inbound_senders":["BankMellat"],"customer_sms":true,
           "customer_sms_slots":[0],"private_numbers":["09129998888"]}"""
    )!!

    @Test
    fun onlyBanksAndWorkSimCustomersLeaveThePhone() {
        assertEquals(SmsRules.Inbound.Bank, SmsRules.classifyInbound("BankMellat", 1, cfg))
        assertEquals(SmsRules.Inbound.Customer, SmsRules.classifyInbound("+989121111111", 0, cfg))
        assertEquals(SmsRules.Inbound.Customer, SmsRules.classifyInbound("۰۹۱۲۱۱۱۱۱۱۱", 0, cfg))
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("09121111111", 1, cfg))      // personal SIM
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("09121111111", null, cfg))   // unknown SIM
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("09129998888", 0, cfg))      // private number
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("02188776655", 0, cfg))      // landline
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("Hamrah-e Aval", 0, cfg))    // operator ads
        val off = SmsConfig.parse("""{"enabled":true,"inbound_senders":["BankMellat"]}""")!!
        assertEquals(SmsRules.Inbound.Keep, SmsRules.classifyInbound("09121111111", 0, off))      // customer SMS off
        assertEquals(SmsRules.Inbound.Bank, SmsRules.classifyInbound("BankMellat", 0, off))
    }

    @Test
    fun emulatorPortsOnlyInDebug() {
        val c = SmsConfig.parse("""{"enabled":true,"dry_run":true}""")!!
        val item = OutboxItem("m", "5556", "x", null, "transactional")
        assertEquals(SendDecision.Refuse("bad_number"), SmsRules.decide(item, c, emptyList(), 0L))
        assertEquals(SendDecision.Send, SmsRules.decide(item, c, emptyList(), 0L, allowEmulatorPorts = true))
        assertEquals(SendDecision.Refuse("bad_number"), SmsRules.decide(OutboxItem("m", "1234", "x", null, "t"), c, emptyList(), 0L, true))
    }
}
