/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.consent

/**
 * Consent settings for one company, as the hub sends them (hamdabir.yaml "consent").
 * Every part can be switched off on its own.
 */
data class ConsentConfig(
    val recordingNoticeEnabled: Boolean = true,
    val recordingNoticeFa: String = DEFAULT_NOTICE_FA,
    val smsOptOutEnabled: Boolean = true,
    val optOutKeywords: List<String> = listOf("لغو", "11", "stop"),
    val optOutFooterFa: String = "لغو۱۱",
    val blocklistEnabled: Boolean = true,
) {
    /** The sentence the secretary must say before it records, or null when the notice is off. */
    fun noticeBeforeRecording(): String? = if (recordingNoticeEnabled) recordingNoticeFa else null

    /** True when an incoming SMS body is an opt-out request. Persian digits count as Latin. */
    fun isOptOut(body: String): Boolean {
        if (!smsOptOutEnabled) return false
        val t = latinDigits(body.trim().lowercase())
        return optOutKeywords.any { latinDigits(it.lowercase()) == t }
    }

    /** Adds the opt-out footer to an outgoing non-OTP SMS once. */
    fun withFooter(body: String, otp: Boolean): String =
        if (!smsOptOutEnabled || otp || body.contains(optOutFooterFa)) body else "$body\n$optOutFooterFa"

    /** May an SMS go to this number? OTP always may; others not when the number opted out. */
    fun maySend(phoneOptedOut: Boolean, otp: Boolean): Boolean = otp || !blocklistEnabled || !phoneOptedOut

    companion object {
        const val DEFAULT_NOTICE_FA = "این تماس برای بهبود خدمات ضبط می‌شود."

        fun latinDigits(s: String): String = buildString {
            s.forEach { c -> append(if (c in '۰'..'۹') '0' + (c - '۰') else c) }
        }

        /** Reads the flat key/value form used by the agent settings screen. */
        fun fromFlat(get: (String) -> String?): ConsentConfig {
            fun b(k: String, d: Boolean) = get(k)?.toBooleanStrictOrNull() ?: d
            val base = ConsentConfig()
            return ConsentConfig(
                recordingNoticeEnabled = b("consent_recording_notice", base.recordingNoticeEnabled),
                recordingNoticeFa = get("consent_notice_fa")?.takeIf { it.isNotBlank() } ?: base.recordingNoticeFa,
                smsOptOutEnabled = b("consent_sms_opt_out", base.smsOptOutEnabled),
                blocklistEnabled = b("consent_blocklist", base.blocklistEnabled),
            )
        }
    }
}
