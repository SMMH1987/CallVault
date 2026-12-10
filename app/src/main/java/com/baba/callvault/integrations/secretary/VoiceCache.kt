/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * The secretary's fixed sentences (greeting, hold, apology, message taken) saved as audio after the
 * first time they are spoken, so a failed voice connection plays the saved copy instead of silence.
 * Only sentences up to [MAX_CHARS] are kept (fixed phrases, not model answers); at most [MAX_FILES].
 */
internal object VoiceCache {
    private const val MAX_CHARS = 260
    private const val MAX_FILES = 40
    @Volatile private var dir: File? = null

    fun init(context: Context) { if (dir == null) dir = File(context.cacheDir, "secretary-voice").apply { mkdirs() } }

    /** Fixed phrases only: the hub's answers change every call and would just fill the disk. */
    @Volatile var fixed: Set<String> = emptySet()

    fun worthKeeping(text: String) = text.length <= MAX_CHARS && text in fixed

    private fun file(voice: String?, rate: Int, text: String): File? {
        val d = dir ?: return null
        val h = MessageDigest.getInstance("SHA-256").digest("${voice.orEmpty()}|$rate|$text".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        return File(d, "$h.pcm")
    }

    fun put(voice: String?, rate: Int, text: String, pcm: ByteArray) {
        if (!worthKeeping(text)) return
        val f = file(voice, rate, text) ?: return
        if (f.exists()) return
        runCatching {
            f.writeBytes(pcm)
            dir?.listFiles()?.sortedBy { it.lastModified() }?.dropLast(MAX_FILES)?.forEach { it.delete() }
        }
    }

    fun get(voice: String?, rate: Int, text: String): ByteArray? =
        file(voice, rate, text)?.takeIf { it.exists() && it.length() > 0 }?.let { runCatching { it.readBytes() }.getOrNull() }
}
