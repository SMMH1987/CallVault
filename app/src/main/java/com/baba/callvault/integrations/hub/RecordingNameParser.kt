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

/**
 * Reads when a call happened and with whom from the NAME of a recording another app wrote, such as
 * Samsung's own call recorder ("Call recording John_241205_143012.m4a", or a number in place of the
 * name). Nothing here trusts the file's modified time: copying a folder resets it.
 *
 * The date is the last date-time token in the name; what stands before it, without the recorder's
 * own label, is the other party: a number when it is made of digits, otherwise a contact name.
 */
object RecordingNameParser {

    data class Parsed(val startMs: Long, val phone: String?, val contactName: String?)

    val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "amr", "3gp", "aac", "ogg", "opus", "wav", "mp4")

    /** The recorder's own label in front of the party, in the languages the phones here use. */
    private val LABELS = listOf("call recording", "call_recording", "callrecording", "ضبط تماس", "ضبط مکالمه",
        "record", "rec")

    private val PATTERNS = listOf(
        // 20241205_143012, 2024-12-05 14-30-12, 2024-12-05_14.30.12
        Regex("""(?<!\d)(20\d{2})-?(\d{2})-?(\d{2})[ _.-]?(\d{2})[-.:]?(\d{2})[-.:]?(\d{2})(?!\d)"""),
        // 241205_143012 (Samsung One UI)
        Regex("""(?<!\d)(\d{2})(\d{2})(\d{2})[ _-](\d{2})(\d{2})(\d{2})(?!\d)"""),
    )

    fun isAudio(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

    fun parse(fileName: String, zone: TimeZone = TimeZone.getDefault(), nowMs: Long = System.currentTimeMillis()): Parsed? {
        val base = fileName.substringBeforeLast('.')
        for (p in PATTERNS) {
            val m = p.findAll(base).lastOrNull() ?: continue
            val g = m.groupValues.drop(1).map { it.toInt() }
            val year = if (g[0] < 100) 2000 + g[0] else g[0]
            if (g[1] !in 1..12 || g[2] !in 1..31 || g[3] > 23 || g[4] > 59 || g[5] > 59) continue
            val cal = Calendar.getInstance(zone).apply {
                clear(); set(year, g[1] - 1, g[2], g[3], g[4], g[5])
            }
            val ms = cal.timeInMillis
            if (year < 2000 || ms > nowMs + DAY_MS) continue
            val party = party(base.substring(0, m.range.first))
            val digits = party?.count { it.isDigit() } ?: 0
            val isNumber = party != null && digits >= 5 && party.all { it.isDigit() || it in "+-() " }
            return Parsed(ms, if (isNumber) party else null, if (isNumber) null else party)
        }
        return null
    }

    private fun party(head: String): String? {
        var s = head.trim(' ', '_', '-', '.')
        for (label in LABELS) {
            if (s.lowercase().startsWith(label)) { s = s.substring(label.length); break }
        }
        s = s.trim(' ', '_', '-', '.', '@')
        return s.replace('_', ' ').trim().ifEmpty { null }
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
