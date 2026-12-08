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
import java.util.concurrent.Executors

/**
 * Always-on journal of the voice secretary's own log lines (tags CV:Sec*, CV:StaffAlarm).
 *
 * Why: on the A56 (8 Dec 2026) a call opened its secretary session 38 s after the ring instead of
 * 16-17 s and the secretary never spoke, but logcat had already been overwritten (about an hour of
 * history) and the opt-in log file was off, so the cause could not be found. These lines are few
 * (a few hundred per call), already redacted by [AppLogger], and are what every secretary report needs.
 *
 * Two files of [MAX_BYTES] each (current + .1), so the last ~1 MB is kept, which is many calls.
 * Every method swallows its own failures: a diagnostic must never break the app.
 */
object SecretaryJournal {

    const val MAX_BYTES = 512L * 1024
    private val TAGS = listOf("CV:Sec", "CV:StaffAlarm")

    @Volatile private var file: File? = null
    @Volatile private var bytes = 0L

    fun init(context: Context) {
        runCatching { open(File(context.filesDir, "secretary-journal.log")) }
    }

    internal fun open(f: File) {
        file = f
        bytes = if (f.exists()) f.length() else 0L
    }

    fun wants(tag: String): Boolean = TAGS.any { tag.startsWith(it) }

    /** Lines come from the audio and call threads: the disk write happens on one background thread. */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "secretary-journal").apply { isDaemon = true } }

    fun record(tag: String, line: String) {
        if (!wants(tag) || file == null) return
        runCatching { writer.execute { write(line) } }
    }

    @Synchronized
    internal fun write(line: String) {
        val f = file ?: return
        runCatching {
            if (bytes >= MAX_BYTES) {
                val old = File(f.path + ".1")
                old.delete()
                f.renameTo(old)
                bytes = 0
            }
            val data = (line + "\n").toByteArray()
            f.appendBytes(data)
            bytes += data.size
        }
    }

    @Synchronized
    fun clear() {
        val f = file ?: return
        runCatching { File(f.path + ".1").delete(); f.delete(); bytes = 0 }
    }

    /** Both files, oldest first, or null when nothing was written yet. */
    @Synchronized
    fun readForReport(): String? = runCatching {
        val f = file ?: return null
        val text = listOf(File(f.path + ".1"), f).filter { it.exists() }.joinToString("") { it.readText() }
        text.ifBlank { null }
    }.getOrNull()
}
