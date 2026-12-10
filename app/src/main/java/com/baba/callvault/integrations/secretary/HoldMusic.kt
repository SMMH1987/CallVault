/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.sin

/**
 * A soft two-note chime for the caller while the staff is called, so the line is never dead silent
 * (Vapi plays hold audio during a warm transfer). Generated here, so it needs no file, no licence and
 * no speech service (costs nothing). Quiet (about -18 dBFS), one chime every 3 s.
 */
internal object HoldMusic {
    private var thread: Thread? = null
    @Volatile private var running = false

    @Synchronized
    fun set(out: AudioPlayback, on: Boolean) { if (on) start(out) else stop() }

    @Synchronized
    private fun start(out: AudioPlayback) {
        if (running) return
        running = true
        val rate = out.sampleRate
        val pattern = chime(rate)
        thread = Thread({
            runCatching { out.begin() }
            val chunk = rate / 10 * 2                  // 100 ms of 16-bit mono
            var pos = 0
            var next = SystemClock.elapsedRealtime()
            while (running) {
                val buf = ByteArray(chunk)
                for (i in 0 until chunk step 2) {
                    val v = pattern[pos]; pos = (pos + 1) % pattern.size
                    buf[i] = (v.toInt() and 0xff).toByte(); buf[i + 1] = (v.toInt() shr 8).toByte()
                }
                if (!running) break
                out.write(buf)
                next += 100
                val wait = next - SystemClock.elapsedRealtime() - 150   // keep ~150 ms queued, no gaps
                if (wait > 0) SystemClock.sleep(wait)
            }
        }, "secretary-hold").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        thread = null
    }

    /** C5 then E5 (523 / 659 Hz), 350 ms each with a smooth fade, then silence to 3 s. */
    private fun chime(rate: Int): ShortArray {
        val total = rate * 3
        val out = ShortArray(total)
        val note = (rate * 0.35).toInt()
        val amp = 32767 * 0.12
        for ((k, hz) in listOf(523.25, 659.25).withIndex()) {
            val start = k * note
            for (i in 0 until note) {
                val env = sin(PI * i / note)              // fade in and out: no clicks
                out[start + i] = (amp * env * sin(2 * PI * hz * i / rate)).toInt().toShort()
            }
        }
        return out
    }
}
