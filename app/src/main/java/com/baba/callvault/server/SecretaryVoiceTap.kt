/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The secretary's voice, handed from its call track to the recording.
 *
 * Why this is needed (A56 call 7 Dec 2026, 17:35): the recording's LEFT channel is VOICE_UPLINK,
 * the phone's own microphone path. While the secretary holds the call that microphone is muted, and
 * the secretary's voice is injected AFTER it (the telephony TX mix), so the left channel came out
 * silent and only the caller could be heard. The host plays every secretary sample itself
 * ([SecretaryCallAudio]), so it copies them here and [DualTrackRecorderSession] mixes them into the
 * left channel: the file again has us on the left and the caller on the right.
 *
 * Both run in the same host process. Audio arrives at the secretary's rate (16 kHz) and leaves at the
 * recording's (48 kHz); 16k→48k is an exact ×3, done by linear interpolation.
 */
internal object SecretaryVoiceTap {
    private const val OUT_RATE = 48_000
    /** At most ~10 s waiting: a recording that is not running must not let this grow without end. */
    private const val MAX_SAMPLES = OUT_RATE * 10

    private val buf = ShortArray(MAX_SAMPLES)
    private var head = 0
    private var size = 0
    private var last = 0
    /** System.nanoTime of the sample at [head] — the recorder's clock too (its slots are content times). */
    private var headNanos = 0L
    private const val NANOS_PER_SAMPLE = 1_000_000_000L / OUT_RATE

    /** Secretary PCM-16 little-endian mono at [rate] Hz, as it is handed to the call track. */
    @Synchronized
    fun push(pcm: ByteArray, len: Int, rate: Int) {
        val now = System.nanoTime()
        // Contiguous speech continues the timeline; after a pause the timeline restarts at "now", so the
        // file keeps the real gaps between sentences.
        if (size == 0 || headNanos + size * NANOS_PER_SAMPLE < now) { head = 0; size = 0; headNanos = now }
        val factor = (OUT_RATE / rate).coerceAtLeast(1)
        var i = 0
        while (i + 1 < len) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            for (k in 1..factor) put(last + (s - last) * k / factor)
            last = s
            i += 2
        }
    }

    private fun put(v: Int) {
        if (size == MAX_SAMPLES) { head = (head + 1) % MAX_SAMPLES; size--; headNanos += NANOS_PER_SAMPLE }   // drop the oldest
        buf[(head + size) % MAX_SAMPLES] = v.toShort()
        size++
    }

    /** Barge-in or end of the call: what was not played must not be recorded. */
    @Synchronized
    fun clear() { head = 0; size = 0; last = 0; headNanos = 0 }

    /**
     * Mixes the secretary samples that belong to the recording slot starting at [slotNanos] into [mono]
     * (PCM-16 LE, 48 kHz, [frames] long) in place, clipping at the 16-bit limits. Aligned by time, so
     * a greeting spoken before the recorder started is not written late: samples older than the slot
     * are dropped, samples for a later slot wait. Returns how many were mixed.
     */
    @Synchronized
    fun mixInto(mono: ByteArray, frames: Int, slotNanos: Long): Int {
        if (size == 0) return 0
        if (headNanos < slotNanos) {                       // stale: before this slot
            val skip = minOf(size.toLong(), (slotNanos - headNanos) / NANOS_PER_SAMPLE).toInt()
            head = (head + skip) % MAX_SAMPLES; size -= skip; headNanos += skip * NANOS_PER_SAMPLE
            if (size == 0) return 0
        }
        val offset = ((headNanos - slotNanos) / NANOS_PER_SAMPLE).toInt().coerceAtLeast(0)
        if (offset >= frames) return 0                     // belongs to a later slot
        val n = minOf(frames - offset, size)
        for (j in 0 until n) {
            val o = (offset + j) * 2
            val cur = ((mono[o].toInt() and 0xFF) or (mono[o + 1].toInt() shl 8)).toShort().toInt()
            val v = (cur + buf[head]).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            mono[o] = (v and 0xFF).toByte(); mono[o + 1] = (v shr 8).toByte()
            head = (head + 1) % MAX_SAMPLES; size--; headNanos += NANOS_PER_SAMPLE
        }
        return n
    }
}
