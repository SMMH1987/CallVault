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
import org.json.JSONArray
import org.json.JSONObject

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

    /**
     * The same numbers, collected for the hub (sent with the session's end, kept with the call):
     * readable on the dashboard without the phone. No audio, keys or phone numbers in here.
     */
    private var stages = JSONObject()
    private var turns = JSONArray()
    private var errors = JSONArray()
    @Volatile private var handover: String? = null

    @Synchronized
    fun reset() { stages = JSONObject(); turns = JSONArray(); errors = JSONArray(); handover = null }

    /** A call stage, measured from the moment the policy decided to answer. */
    @Synchronized
    fun stage(name: String) {
        if (name == "decided") { callStart = now(); turn = 0; reset() }
        val at = now() - callStart
        if (callStart > 0) stages.put(name, at)
        AppLogger.i(TAG, "stage $name at +$at ms")
    }

    @Synchronized
    fun error(text: String) { if (errors.length() < 20) errors.put(text.take(300)) }

    /** Why the secretary let go of the call: the button, the model's own "transfer", or an error. */
    fun handover(reason: String) { if (handover == null) handover = reason.take(300) }

    @Synchronized
    fun snapshot(): JSONObject = JSONObject()
        .put("stages_ms", stages).put("turns", turns).put("errors", errors)
        .put("handover", handover ?: JSONObject.NULL)
        .put("app_version", com.baba.callvault.BuildConfig.VERSION_NAME + " (" + com.baba.callvault.BuildConfig.VERSION_CODE + ")")

    /** Real STT lag (audio read from the call → sentence final), per sentence. */
    @Synchronized
    fun sttLag(ms: Long) { if (turns.length() < 60) stages.put("stt_lag_${turns.length() + 1}", ms) }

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
            synchronized(this) {
                if (turns.length() < 60) turns.put(JSONObject().put("endpoint", finalAt - heard).put("hub", hubMs)
                    .put("tts", t - sayStart).put("total", t - heard))
            }
        } else {
            AppLogger.i(TAG, "greeting: first audio at +${t - callStart} ms (tts=${t - sayStart} ms)")
            synchronized(this) { stages.put("greeting_audio", t - callStart); stages.put("greeting_tts", t - sayStart) }
        }
        finalAt = 0; hubMs = -1
    }
}
