/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import org.json.JSONArray
import org.json.JSONObject

/*
 * The SIM gateway's rules, kept free of Android so they run in plain JVM tests.
 *
 * The hub decides what to send and when; the phone only enforces the same safety limits a second
 * time, so a hub bug cannot get the shop's SIM card blocked by the operator. The limits match the
 * Mental Rules plugin's SIM gateway (a gap between sends, no marketing from the SIM). The daily cap
 * defaults to 40 and may be set up to 500 from the hub, which warns above 40.
 */

/** What the hub tells the phone about SMS, from GET /v1/sms/config. */
internal data class SmsConfig(
    /** Master switch on the hub. Off means the phone neither sends nor forwards anything. */
    val enabled: Boolean,
    /** Test mode: only [testPhones] may receive a message; every other one is refused on the phone. */
    val dryRun: Boolean,
    val testPhones: Set<String>,
    val dailyCap: Int,
    val minGapSeconds: Int,
    /** Senders whose incoming SMS are forwarded (bank names or short codes). Everything else stays private. */
    val inboundSenders: List<String>,
    /** Which SIM sends when a message does not name one (0-based slot), or null for the system default. */
    val defaultSimSlot: Int?,
    /** Customer SMS into the hub's inbox: only from a mobile, on one of [customerSmsSlots] (work SIMs). */
    val customerSms: Boolean = false,
    val customerSmsSlots: Set<Int> = emptySet(),
    /** Family and friends: their SMS never leave the phone, even on a work SIM (phoneKey form). */
    val privateNumbers: Set<String> = emptySet(),
    /** Cap and gap of each SIM the hub uses for SMS. Empty (older hub): [dailyCap]/[minGapSeconds] for every SIM. */
    val simLimits: Map<Int, SimLimit> = emptyMap(),
) {
    data class SimLimit(val dailyCap: Int, val minGapSeconds: Int)

    /** All SMS SIMs together, for the settings screen. */
    val totalDailyCap: Int get() = if (simLimits.isEmpty()) dailyCap else simLimits.values.sumOf { it.dailyCap }

    /** This config with the limits of one SIM, for [SmsRules.decide]. */
    fun forSlot(slot: Int): SmsConfig =
        simLimits[slot]?.let { copy(dailyCap = it.dailyCap, minGapSeconds = it.minGapSeconds) } ?: this

    companion object {
        /** The plugin's SIM limits. The phone never goes above these, whatever the hub sends. */
        const val SAFE_DAILY_CAP = 40    // used when the hub sends no cap
        const val MAX_DAILY_CAP = 500   // hard ceiling; the hub warns above its safe 40 (Siax 14 Dec)
        const val MIN_GAP_SECONDS = 5   // floor and default, per SIM (Siax 16 Dec)

        private fun cap(o: JSONObject, default: Int) = o.optInt("daily_cap", default).coerceIn(0, MAX_DAILY_CAP)
        private fun gap(o: JSONObject, default: Int) = o.optInt("min_gap_seconds", default).coerceAtLeast(MIN_GAP_SECONDS)

        fun parse(json: String?): SmsConfig? {
            if (json.isNullOrBlank()) return null
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            return SmsConfig(
                enabled = o.optBoolean("enabled", false),
                // Missing means test mode: a half-configured hub must not reach customers.
                dryRun = o.optBoolean("dry_run", true),
                testPhones = o.optJSONArray("test_phones").strings().map(SmsRules::phoneKey).filter { it.isNotEmpty() }.toSet(),
                dailyCap = cap(o, SAFE_DAILY_CAP),
                minGapSeconds = gap(o, MIN_GAP_SECONDS),
                simLimits = o.optJSONArray("sim_limits").let { a ->
                    (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }.filter { it.optInt("slot", -1) >= 0 }
                        .associate { it.getInt("slot") to SimLimit(cap(it, SAFE_DAILY_CAP), gap(it, MIN_GAP_SECONDS)) }
                },
                inboundSenders = o.optJSONArray("inbound_senders").strings().filter { it.isNotBlank() },
                defaultSimSlot = if (o.has("default_sim_slot") && !o.isNull("default_sim_slot")) o.optInt("default_sim_slot") else null,
                customerSms = o.optBoolean("customer_sms", false),
                customerSmsSlots = o.optJSONArray("customer_sms_slots").let { a ->
                    if (a == null) emptySet() else (0 until a.length()).mapNotNull { i -> a.optInt(i, -1).takeIf { it >= 0 } }.toSet()
                },
                privateNumbers = o.optJSONArray("private_numbers").strings().map(SmsRules::phoneKey).filter { it.isNotEmpty() }.toSet(),
            )
        }
    }
}

/** One message the hub wants sent, from GET /v1/sms/outbox. */
internal data class OutboxItem(val id: String, val to: String, val text: String, val simSlot: Int?, val kind: String) {
    companion object {
        fun parseList(json: String): List<OutboxItem> {
            val root = runCatching { JSONObject(json) }.getOrNull()
            val arr = root?.optJSONArray("messages") ?: runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                val to = o.optString("to")
                val text = o.optString("text")
                if (id.isBlank() || to.isBlank() || text.isBlank()) return@mapNotNull null
                val slot = if (o.has("sim_slot") && !o.isNull("sim_slot")) o.optInt("sim_slot") else null
                OutboxItem(id, to, text, slot, o.optString("kind", "transactional"))
            }
        }
    }
}

/** Why a message may or may not go out right now. */
internal sealed interface SendDecision {
    data object Send : SendDecision
    /** Too soon after the last one: try again after this many milliseconds. */
    data class Wait(val millis: Long) : SendDecision
    /** Today's cap is used up: leave the rest for the hub to re-queue. */
    data object CapReached : SendDecision
    /** This message must never go from this SIM; tell the hub it failed and why. */
    data class Refuse(val reason: String) : SendDecision
}

internal object SmsRules {

    /** Last 10 digits, so +98 912..., 0098912... and 0912... are the same number. Persian digits count. */
    fun phoneKey(phone: String?): String = phone.orEmpty()
        .map { c -> if (c in '۰'..'۹') '0' + (c - '۰') else if (c in '٠'..'٩') '0' + (c - '٠') else c }
        .filter { it.isDigit() }.joinToString("").takeLast(10)

    /**
     * The rules in order: switch, marketing, test mode, daily cap, spacing. [sentAt] holds the send
     * times (epoch ms) of messages that already left this phone; only the last 24 hours matter.
     */
    fun decide(item: OutboxItem, config: SmsConfig, sentAt: List<Long>, now: Long, allowEmulatorPorts: Boolean = false): SendDecision {
        if (!config.enabled) return SendDecision.Refuse("sms_disabled")
        if (item.kind.equals("marketing", ignoreCase = true)) return SendDecision.Refuse("marketing_not_from_sim")
        val emulator = allowEmulatorPorts && isEmulatorPort(item.to)
        if (phoneKey(item.to).length < 10 && !emulator) return SendDecision.Refuse("bad_number")
        if (config.dryRun && phoneKey(item.to) !in config.testPhones && !emulator) return SendDecision.Refuse("dry_run_blocked")
        val day = sentAt.filter { now - it < DAY_MS }
        if (day.size >= config.dailyCap) return SendDecision.CapReached
        val last = day.maxOrNull() ?: return SendDecision.Send
        val wait = config.minGapSeconds * 1000L - (now - last)
        return if (wait > 0) SendDecision.Wait(wait) else SendDecision.Send
    }

    /**
     * True when an incoming SMS from [sender] is one the hub asked for. Names compare without case
     * or spaces ("Bank Mellat" = "bankmellat"); numbers compare by [phoneKey] or as exact short codes.
     */
    fun isAllowedSender(sender: String?, allowed: List<String>): Boolean {
        val s = sender?.trim().orEmpty()
        if (s.isEmpty()) return false
        val name = norm(s)
        val digits = s.filter { it.isDigit() }
        return allowed.any { a ->
            val an = norm(a)
            when {
                an.isEmpty() -> false
                an == name -> true
                digits.length >= 10 && a.count { it.isDigit() } >= 10 -> phoneKey(a) == phoneKey(digits)
                else -> false
            }
        }
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * An Android emulator reaches another emulator only by its console port as the number ("5556"),
     * never by its long number. Debug builds only (the caller passes BuildConfig.DEBUG), so the
     * two-emulator CI test can send a real SMS; a release build still refuses anything under 10 digits.
     */
    fun isEmulatorPort(to: String): Boolean = to.trim().toIntOrNull()?.let { it in 5554..5682 && it % 2 == 0 } ?: false

    /** An Iranian mobile (09..., +989..., 00989...): the only senders that can be customers. */
    fun isMobile(sender: String?): Boolean {
        val k = phoneKey(sender)
        return k.length == 10 && k.startsWith("9") && sender.orEmpty().count { it.isDigit() || it in '۰'..'۹' } >= 10
    }

    /** What happens to an incoming SMS: Bank (deposit SMS), Customer (to the inbox), or Keep (stays private). */
    enum class Inbound { Bank, Customer, Keep }

    fun classifyInbound(sender: String?, slot: Int?, config: SmsConfig): Inbound {
        if (!config.enabled) return Inbound.Keep
        if (config.inboundSenders.isNotEmpty() && isAllowedSender(sender, config.inboundSenders)) return Inbound.Bank
        if (!config.customerSms || slot == null || slot !in config.customerSmsSlots || !isMobile(sender)) return Inbound.Keep
        return if (phoneKey(sender) in config.privateNumbers) Inbound.Keep else Inbound.Customer
    }

    /** Drops send times older than a day, so the stored list stays short. */
    fun prune(sentAt: List<Long>, now: Long): List<Long> = sentAt.filter { now - it < DAY_MS }.sorted()

    const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * Android stops an app that sends more than 30 SMS parts in a minute, all SIMs together, and asks
     * the phone's owner on screen (AOSP SmsUsageMonitor: DEFAULT_SMS_MAX_COUNT, 60 s). A long Persian
     * SMS is several parts. How long until [parts] more fit; [partTimes] has one entry per part sent.
     */
    fun androidWaitMs(partTimes: List<Long>, parts: Int, now: Long): Long {
        val recent = partTimes.filter { now - it <= ANDROID_WINDOW_MS }.sorted()
        val tooMany = recent.size + parts - ANDROID_MAX_PARTS
        if (tooMany <= 0 || recent.isEmpty()) return 0
        return recent[tooMany.coerceAtMost(recent.size) - 1] + ANDROID_WINDOW_MS + 1 - now
    }

    const val ANDROID_WINDOW_MS = 60_000L
    const val ANDROID_MAX_PARTS = 30

    /**
     * How long until this SIM may send again under the daily cap; 0 = it may send now. Checked
     * BEFORE leasing: a capped phone that still leases holds messages it cannot send, and each
     * expired lease counts toward the hub's 5-lease limit, so they would end up "dead".
     */
    fun capWaitMs(sentAt: List<Long>, cap: Int, now: Long): Long {
        val day = prune(sentAt, now)
        if (day.size < cap) return 0
        return (day[day.size - cap] + DAY_MS - now).coerceAtLeast(1_000)
    }
}

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it, null) }
