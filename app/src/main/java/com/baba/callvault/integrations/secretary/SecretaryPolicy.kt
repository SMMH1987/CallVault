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

/**
 * When the AI secretary answers a call. Several modes may be on at once; any one that matches
 * activates the secretary (Google Pixel Call Screen / Aircall style). Pure logic, no Android.
 */
enum class ActivationMode(val key: String) {
    ALWAYS("always"),
    AFTER_RINGS("after_rings"),
    AFTER_UNANSWERED("after_unanswered"),
    OFF_HOURS("off_hours"),
    OVERFLOW("overflow"),
    UNKNOWN_NUMBERS("unknown_numbers"),
    MANUAL("manual");

    companion object { fun fromKey(k: String) = entries.firstOrNull { it.key == k } }
}

data class WorkHours(val days: Set<DayOfWeek>, val start: LocalTime, val end: LocalTime) {
    fun contains(day: DayOfWeek, time: LocalTime): Boolean =
        day in days && (if (start <= end) time >= start && time < end else time >= start || time < end)

    companion object {
        /** Default working week: Saturday to Wednesday, 08:00-17:00, the same as the hub's default; each company sets its own. */
        val DEFAULT = WorkHours(
            setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY),
            LocalTime.of(8, 0), LocalTime.of(17, 0)
        )
    }
}

data class SecretaryConfig(
    val enabled: Boolean,
    val modes: Set<ActivationMode>,
    val afterRings: Int = 4,
    val afterUnanswered: Int = 5,
    val workHours: WorkHours = WorkHours.DEFAULT,
    /** Numbers the secretary must never answer (VIPs, family). Normalised digits. */
    val neverAnswer: Set<String> = emptySet(),
    /** Hand-over outside working hours still rings the phone for staff (hub call_staff_off_hours). */
    val callStaffOffHours: Boolean = false,
    /** Outside working hours, how the phone gets attention: panel / buzz / ring (hub off_hours_staff_alert). */
    val offHoursAlert: String = "buzz",
) {
    companion object {
        /** Reads the agent profile's flat keys (same keys as the editor fields). Missing keys keep defaults. */
        fun fromFlat(get: (String) -> Any?): SecretaryConfig {
            fun b(k: String) = get(k)?.toString()?.toBooleanStrictOrNull() ?: false
            fun i(k: String, d: Int) = get(k)?.toString()?.toDoubleOrNull()?.toInt() ?: d
            fun t(k: String, d: LocalTime) = runCatching { LocalTime.parse(get(k).toString().trim()) }.getOrDefault(d)
            val modes = ActivationMode.entries.filter { b("activate_" + it.key) }.toSet()
            val never = when (val v = get("never_answer")) {
                is Iterable<*> -> v.mapNotNull { it?.toString() }
                is String -> v.split(',', '\n')
                else -> emptyList()
            }.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val d = WorkHours.DEFAULT
            // ISO weekday numbers (1 = Monday), as the hub sends them; missing or empty keeps the default week.
            val days = when (val v = get("work_days")) {
                is Iterable<*> -> v.mapNotNull { it?.toString()?.toDoubleOrNull()?.toInt() }
                is String -> v.split(',').mapNotNull { it.trim().toIntOrNull() }
                else -> emptyList()
            }.filter { it in 1..7 }.map { DayOfWeek.of(it) }.toSet().ifEmpty { d.days }
            return SecretaryConfig(
                enabled = b("secretary_enabled"),
                modes = modes,
                afterRings = i("after_rings", 4),
                afterUnanswered = i("after_unanswered", 5),
                workHours = d.copy(days = days, start = t("work_start", d.start), end = t("work_end", d.end)),
                neverAnswer = never,
                callStaffOffHours = b("call_staff_off_hours"),
                offHoursAlert = get("off_hours_staff_alert")?.toString()?.takeIf { it in setOf("panel", "buzz", "ring") }
                    ?: if (b("call_staff_off_hours")) "ring" else "buzz",
            )
        }
    }
}

/** What the phone knows at the moment a ring is evaluated. */
data class CallContext(
    val number: String?,
    val ringCount: Int,
    val unansweredInARow: Int,
    val day: DayOfWeek,
    val time: LocalTime,
    val isKnownContact: Boolean,
    val lineBusy: Boolean,
    val manualRequest: Boolean = false
)

sealed class Decision {
    data class Answer(val reason: ActivationMode) : Decision()
    data class Wait(val why: String) : Decision()
}

object SecretaryPolicy {
    fun normalise(n: String?): String = n.orEmpty().filter { it.isDigit() }.let { if (it.startsWith("98")) "0" + it.drop(2) else it }

    fun decide(cfg: SecretaryConfig, c: CallContext): Decision {
        if (!cfg.enabled) return Decision.Wait("disabled")
        if (normalise(c.number) in cfg.neverAnswer.map(::normalise)) return Decision.Wait("never_answer")
        val order = listOf(
            ActivationMode.MANUAL to c.manualRequest,
            ActivationMode.ALWAYS to true,
            ActivationMode.OVERFLOW to c.lineBusy,
            ActivationMode.OFF_HOURS to !cfg.workHours.contains(c.day, c.time),
            ActivationMode.UNKNOWN_NUMBERS to (!c.isKnownContact),
            ActivationMode.AFTER_UNANSWERED to (c.unansweredInARow >= cfg.afterUnanswered),
            ActivationMode.AFTER_RINGS to (c.ringCount >= cfg.afterRings)
        )
        val hit = order.firstOrNull { (m, ok) -> m in cfg.modes && ok }
        return hit?.let { Decision.Answer(it.first) } ?: Decision.Wait("no_mode_matched")
    }
}

/** Live call ownership: the secretary talks until the employee presses «من ادامه می‌دهم». */
class TakeoverState {
    enum class Owner { SECRETARY, HANDING_OVER, EMPLOYEE }
    var owner: Owner = Owner.SECRETARY
        private set

    /** Press of the take-over button: the secretary says one closing sentence, then hands over. */
    fun requestTakeover(): Boolean {
        if (owner != Owner.SECRETARY) return false
        owner = Owner.HANDING_OVER
        return true
    }

    /** The closing sentence finished playing. */
    fun handoverSpoken() { if (owner == Owner.HANDING_OVER) owner = Owner.EMPLOYEE }

    val secretaryMayTalk: Boolean get() = owner == Owner.SECRETARY
    companion object { const val HANDOVER_SENTENCE_FA = "یک لحظه، همکارم الان با شما صحبت می‌کند." }
}
