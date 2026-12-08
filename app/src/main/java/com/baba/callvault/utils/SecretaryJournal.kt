/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Always-on journal of the voice secretary's own log lines (tags CV:Sec*, CV:StaffAlarm) and call detection.
 *
 * Why: on the A56 (8 Dec 2026) a call opened its secretary session 38 s after the ring instead of
 * 16-17 s and the secretary never spoke, but logcat had already been overwritten (about an hour of
 * history) and the opt-in log file was off, so the cause could not be found.
 *
 * One file per day in files/secretary-journal/ (yyyyMMdd.log), kept [KEEP_DAYS] days (Siax 8 Dec 2026:
 * "keep it longer"). Past days are gzip-compressed: these lines are repetitive text and shrink about
 * 8-10x. Measured size ⚪: about 140 bytes a line, ~230 lines for a 3-minute call = ~32 KB per call;
 * at 20 secretary calls a day that is ~0.65 MB a day, ~19 MB raw or ~2-3 MB compressed for 30 days.
 * [MAX_TOTAL_BYTES] is a hard ceiling whatever the call volume: the oldest days go first.
 *
 * Lines arrive already redacted by [AppLogger]. Every method swallows its own failures: a diagnostic
 * must never break the app.
 */
object SecretaryJournal {

    const val KEEP_DAYS = 30
    const val MAX_TOTAL_BYTES = 30L * 1024 * 1024
    // Call detection too: a session that opens late (A56 8 Dec: 38 s after the ring) may start before any
    // secretary line, in the phone-state receiver or the call monitor.
    private val TAGS = listOf("CV:Sec", "CV:StaffAlarm", "CV:PhoneStateReceiver", "CV:CallMonitorService")

    @Volatile private var dir: File? = null
    @Volatile private var today: String = ""

    /** Lines come from the audio and call threads: the disk work happens on one background thread. */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "secretary-journal").apply { isDaemon = true } }

    fun init(context: Context) {
        runCatching { open(File(context.filesDir, "secretary-journal")) }
        runCatching { writer.execute { tidy() } }
    }

    internal fun open(d: File) {
        d.mkdirs()
        dir = d
        today = ""
    }

    fun wants(tag: String): Boolean = TAGS.any { tag.startsWith(it) }

    fun record(tag: String, line: String) {
        if (!wants(tag) || dir == null) return
        runCatching { writer.execute { write(line) } }
    }

    internal fun day(now: Long = System.currentTimeMillis()): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(now))

    @Synchronized
    internal fun write(line: String, now: Long = System.currentTimeMillis()) {
        val d = dir ?: return
        runCatching {
            val name = day(now)
            if (name != today) {
                today = name
                tidy(now)              // a new day: compress yesterday, drop what is too old
            }
            File(d, "$name.log").appendText(line + "\n")
        }
    }

    /** Compresses past days, deletes days older than [KEEP_DAYS], then the oldest until under the ceiling. */
    @Synchronized
    internal fun tidy(now: Long = System.currentTimeMillis()) {
        val d = dir ?: return
        runCatching {
            val current = day(now)
            d.listFiles { f -> f.name.endsWith(".log") && f.name.removeSuffix(".log") != current }?.forEach { f ->
                val gz = File(d, f.name + ".gz")
                GZIPOutputStream(gz.outputStream()).use { out -> f.inputStream().use { it.copyTo(out) } }
                f.delete()
            }
            val oldest = day(now - KEEP_DAYS * 86_400_000L)
            val files = (d.listFiles()?.toList() ?: emptyList()).sortedBy { it.name }
            files.filter { it.name.take(8) < oldest }.forEach { it.delete() }
            var left = files.filter { it.exists() }
            while (left.sumOf { it.length() } > MAX_TOTAL_BYTES && left.size > 1) {
                left.first().delete()
                left = left.drop(1)
            }
        }
    }

    @Synchronized
    fun clear() {
        runCatching { dir?.listFiles()?.forEach { it.delete() } }
    }

    /** The last [days] days, oldest first (compressed days unpacked), or null when nothing was written. */
    @Synchronized
    fun readForReport(days: Int = 2): String? = runCatching {
        val d = dir ?: return null
        val text = (d.listFiles()?.toList() ?: emptyList()).sortedBy { it.name }.takeLast(days).joinToString("") { f ->
            if (f.name.endsWith(".gz")) GZIPInputStream(f.inputStream()).bufferedReader().use { it.readText() } else f.readText()
        }
        text.ifBlank { null }
    }.getOrNull()
}
