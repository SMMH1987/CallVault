/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.os.SystemClock
import com.baba.callvault.utils.AppLogger

/**
 * Measured, not estimated: one log line per stage of the call and per turn, so a slow call can be
 * taken apart afterwards from the phone's log (tag CV:SecTiming). Stages of a turn:
 *
 *  endpoint  last word heard → Soniox says the sentence is over (<end>)
 *  hub       sentence sent → reply text back (language model + network)
 *  tts       reply sent to Soniox TTS → first audio byte back
 *  total     last word heard → first audio byte of the reply
 */
internal object SecretaryTiming {
    private const val TAG = "CV:SecTiming"
    @Volatile private var callStart = 0L
    @Volatile private var lastWord = 0L
    @Volatile private var finalAt = 0L
    @Volatile private var hubMs = -1L
    @Volatile private var sayStart = 0L
    @Volatile private var turn = 0

    private fun now() = SystemClock.elapsedRealtime()

    /** A call stage, measured from the moment the policy decided to answer. */
    fun stage(name: String) {
        if (name == "decided") { callStart = now(); turn = 0 }
        AppLogger.i(TAG, "stage $name at +${now() - callStart} ms")
    }

    fun word() { lastWord = now() }
    fun final() { finalAt = now() }
    fun hub(ms: Long) { hubMs = ms }
    fun sayStarted() { sayStart = now() }

    fun firstAudio() {
        val t = now()
        val heard = lastWord
        if (finalAt > 0 && heard > 0 && finalAt >= heard) {
            turn++
            AppLogger.i(TAG, "turn $turn: endpoint=${finalAt - heard} ms hub=$hubMs ms tts=${t - sayStart} ms total=${t - heard} ms")
        } else {
            AppLogger.i(TAG, "greeting: first audio at +${t - callStart} ms (tts=${t - sayStart} ms)")
        }
        finalAt = 0; hubMs = -1
    }
}
