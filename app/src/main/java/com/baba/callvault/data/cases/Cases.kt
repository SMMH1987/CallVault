/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.cases

import java.util.Calendar
import java.util.TimeZone

/**
 * «پرونده» (case): every call with one customer number, newest first. Approved by Siax on 8 Dec 2026
 * (mockup "calm" version): the case list replaces the separate recordings / transcripts / summaries
 * lists as the main way in.
 *
 * Pure logic only, so all of it is unit-tested without Android.
 */
object Cases {

    /** One call in a case: from the hub, from a recording on this phone, or both joined by hub call id. */
    data class Call(
        val key: String,
        val phone: String?,
        val contactName: String?,
        val startedAtMs: Long,
        val incoming: Boolean,
        val outcome: String?,
        val talkSeconds: Long?,
        val summary: String?,
        val hubCallId: String?,
        val recordingName: String?,
    ) {
        /** The hub's own rule (hamdabir/metrics.py MISSED_OUTCOMES): an unanswered incoming call. */
        val missed: Boolean get() = incoming && outcome in MISSED_OUTCOMES
    }

    data class Case(val key: String, val phone: String?, val name: String?, val calls: List<Call>) {
        val latest: Call get() = calls.first()

        /**
         * Blue dot = a follow-up is still owed: the newest call is a missed incoming one, and nobody
         * has called back since (a later call would be newer). Same KPI as the hub's dashboard:
         * "no missed call left without a follow-up" (agreed 1 Dec 2026).
         */
        val pending: Boolean get() = latest.missed
    }

    val MISSED_OUTCOMES = setOf("missed", "no_answer", "busy", "rejected")

    /** Digits only, Iranian forms folded together (+98912…, 0098912…, 0912… → 0912…). */
    fun normalizePhone(raw: String?): String? {
        val d = raw?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            d.startsWith("0098") -> "0" + d.drop(4)
            d.startsWith("98") && d.length == 12 -> "0" + d.drop(2)
            d.length == 10 && d.startsWith("9") -> "0$d"
            else -> d
        }
    }

    /**
     * Joins hub calls and local recordings (a recording sent to the hub has its hub id in
     * [hubIdOfRecording]) and groups them by normalized number. Calls without a number get a case
     * of their own each, rather than being lumped together as one fake customer.
     */
    private fun nameKey(name: String?): String? =
        name?.trim()?.lowercase()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }?.let { "name:$it" }

    /**
     * One case per contact: groups that share a contact name are joined, whether they have no
     * number or another number of the same contact (a contact with two SIMs is still one person).
     */
    private fun mergeNamesIntoNumbers(byKey: Map<String, List<Call>>): Map<String, List<Call>> {
        val out = linkedMapOf<String, MutableList<Call>>()
        val ownerOfName = hashMapOf<String, String>()
        for ((key, calls) in byKey) {
            val names = calls.mapNotNull { nameKey(it.contactName) }.toSet()
            val target = names.firstNotNullOfOrNull { ownerOfName[it] }
            if (target != null) out.getValue(target) += calls else out[key] = calls.toMutableList()
            names.forEach { ownerOfName.putIfAbsent(it, target ?: key) }
        }
        return out
    }

    fun build(hubCalls: List<Call>, localCalls: List<Call>, hubIdOfRecording: (String) -> String?): List<Case> {
        val byHubId = hubCalls.associateBy { it.hubCallId }.toMutableMap()
        val merged = mutableListOf<Call>()
        for (local in localCalls) {
            val id = local.recordingName?.let(hubIdOfRecording)
            val hub = id?.let { byHubId.remove(it) }
            merged += if (hub != null) hub.copy(
                recordingName = local.recordingName,
                // The phone's own number is the reliable key: the hub copy may
                // carry no number or a masked one, which split one customer
                // into several cases (5 calls offline, 1 online on the A56).
                phone = local.phone ?: hub.phone,
                contactName = hub.contactName ?: local.contactName,
                talkSeconds = hub.talkSeconds ?: local.talkSeconds,
            ) else local
        }
        merged += byHubId.values
        return merged
            // One case per person (Siax, 10 Dec 2026): by number, else by contact name, so a
            // recording with no number still joins the case of the same name.
            .groupBy { c -> normalizePhone(c.phone) ?: nameKey(c.contactName) ?: ("call:" + c.key) }
            .let { byKey -> mergeNamesIntoNumbers(byKey) }
            .map { (key, calls) ->
                val sorted = calls.sortedByDescending { it.startedAtMs }
                Case(key, sorted.firstNotNullOfOrNull { it.phone }, sorted.firstNotNullOfOrNull { it.contactName }, sorted)
            }
            .sortedByDescending { it.latest.startedAtMs }
    }

    /** The week | month | all switch on the case page. */
    enum class Range(val days: Int?) { DAY(1), WEEK(7), MONTH(30), ALL(null) }

    fun within(calls: List<Call>, range: Range, nowMs: Long): List<Call> {
        val days = range.days ?: return calls
        val from = nowMs - days * DAY_MS
        return calls.filter { it.startedAtMs >= from }
    }

    /**
     * Timeline T2-ب on the call page: one band per calendar month (oldest first), each call a dot
     * placed by its day inside the band (0..1). Bands are labelled by the caller (Jalali or not).
     */
    data class Band(val year: Int, val month: Int, val dots: List<Pair<Call, Float>>)

    /** (year, month, position of the day inside that month 0..1) for a time; Gregorian by default. */
    fun gregorianMonth(zone: TimeZone = TimeZone.getDefault()): (Long) -> Triple<Int, Int, Float> = { ms ->
        val cal = Calendar.getInstance(zone).apply { timeInMillis = ms }
        val max = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        Triple(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH),
            (cal.get(Calendar.DAY_OF_MONTH) - 1).toFloat() / (max - 1).coerceAtLeast(1))
    }

    /** [monthOf] lets the app pass the Persian (Jalali) calendar, so bands follow Persian months. */
    fun monthBands(calls: List<Call>, monthOf: (Long) -> Triple<Int, Int, Float> = gregorianMonth()): List<Band> =
        calls.sortedBy { it.startedAtMs }
            .groupBy { monthOf(it.startedAtMs).let { t -> t.first to t.second } }
            .map { (ym, list) -> Band(ym.first, ym.second, list.map { it to monthOf(it.startedAtMs).third }) }

    /** Previous (older) and next (newer) call in the same case, for the arrows on the call page. */
    fun neighbours(case: Case, key: String): Pair<Call?, Call?> {
        val i = case.calls.indexOfFirst { it.key == key }
        if (i < 0) return null to null
        return case.calls.getOrNull(i + 1) to case.calls.getOrNull(i - 1)
    }

    /**
     * The structured summary fields shown on the call page, in order. A field the hub left empty is
     * still listed, as missing, so the page shows it in the warning colour instead of hiding it.
     */
    val SUMMARY_FIELDS = listOf("result", "intent", "next_step", "objections", "tasks")

    fun missingFields(present: (String) -> Boolean): List<String> = SUMMARY_FIELDS.filterNot(present)

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
