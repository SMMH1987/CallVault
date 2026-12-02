/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.consent

/**
 * Usage lines the phone sends to the hub (meters call_minutes and sms_count).
 * [ref] makes each line idempotent on the hub: the same call or SMS never counts twice.
 */
data class UsageLine(val meter: String, val qty: Double, val ref: String)

object UsageCounter {
    fun forCall(callId: String, talkSeconds: Int): UsageLine? =
        if (talkSeconds <= 0) null else UsageLine("call_minutes", Math.round(talkSeconds / 60.0 * 100) / 100.0, "call:$callId")

    fun forSms(smsId: String): UsageLine = UsageLine("sms_count", 1.0, "sms:$smsId")
}
