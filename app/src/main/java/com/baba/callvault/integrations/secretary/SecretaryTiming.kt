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

    // Internet during the call (Siax 7 Dec 2026): how far speech-to-text fell behind, audio dropped, and
    // how long the speech socket took to open. Shown per call on the dashboard.
    @Volatile private var behindMax = 0L
    @Volatile private var droppedMs = 0L
    @Volatile private var speechConnectMs = -1L

    /**
     * Every sentence the secretary actually played into the call: start and end (ms from "decided", the
     * same clock as [stages]) and its exact text. The hub tags the transcript lines in these times as
     * «منشی همدبیر» and shows this exact text instead of speech-to-text's guess (Siax 10 Dec 2026, option ج).
     */
    private var spoken = JSONArray()
    private var speakingSince = -1L
    private var speakingText: String? = null
    @Volatile private var greeted = false

    @Synchronized
    fun spokenStart(text: String) {
        spokenEndLocked()
        if (callStart <= 0) return
        speakingSince = now() - callStart; speakingText = text
    }

    @Synchronized
    fun spokenEnd() = spokenEndLocked()

    private fun spokenEndLocked() {
        val since = speakingSince; val text = speakingText
        speakingSince = -1L; speakingText = null
        if (since < 0 || text == null || spoken.length() >= 60) return
        spoken.put(JSONObject().put("start_ms", since).put("end_ms", now() - callStart).put("text", text.take(300)))
    }

    /** Event counts for the blind switch test (barge_ins, false_interrupts, resumes) and the longest wait. */
    private var counts = JSONObject()
    private var longestSilence = 0L

    private var stream = JSONArray()

    /** stream_reply per turn: ms from the request to the first say_part (-1 = none came) and to the final line. */
    @Synchronized
    fun stream(firstPartMs: Long, finalMs: Long) {
        if (stream.length() < 60) stream.put(JSONObject().put("first_part_ms", firstPartMs).put("final_ms", finalMs))
        AppLogger.i(TAG, "stream: first_part=${firstPartMs} ms final=${finalMs} ms")
    }

    @Synchronized
    fun count(name: String) { counts.put(name, counts.optInt(name) + 1) }

    @Synchronized
    fun reset() {
        counts = JSONObject(); longestSilence = 0; stream = JSONArray()
        spoken = JSONArray(); speakingSince = -1L; speakingText = null; greeted = false
        stages = JSONObject(); turns = JSONArray(); errors = JSONArray(); handover = null; playbook = null; features = emptyList()
        behindMax = 0; droppedMs = 0; speechConnectMs = -1
    }

    fun behind(ms: Long) { if (ms > behindMax) behindMax = ms }
    fun dropped(ms: Long) { droppedMs += ms }
    fun speechConnected(ms: Long) { speechConnectMs = ms }

    /** The call's internet line for the hub: labels and numbers, no host or IP. */
    fun net(network: String, netId: String, vpn: Boolean): JSONObject = JSONObject()
        .put("network", network).put("net_id", netId).put("vpn", vpn)
        .put("behind_max_ms", behindMax).put("dropped_ms", droppedMs)
        .also { if (speechConnectMs >= 0) it.put("speech_rtt_ms", speechConnectMs) }
        .put("verdict", when { behindMax > 3_000 || droppedMs > 2_000 -> "slow"; else -> "good" })

    /**
     * Error texts can carry a host or an IP (OkHttp: "failed to connect to host/1.2.3.4"). They go to
     * the hub and the dashboard, so both are replaced by a neutral word (Siax 7 Dec 2026: never reveal
     * system details).
     */
    internal fun scrub(text: String): String = text
        .replace(Regex("(wss?|https?)://\\S+"), "[url]")
        .replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b"), "[addr]")
        .replace(Regex("\\b[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)*\\.(com|net|org|io|ai|ir|app|dev|cloud|de)(:\\d+)?\\b"), "[host]")
        .replace(Regex("(?i)soniox|gemini|openrouter"), "service")

    /** A call stage, measured from the moment the policy decided to answer. */
    @Synchronized
    fun stage(name: String) {
        if (name == "decided") { callStart = now(); turn = 0; reset() }
        val at = now() - callStart
        if (callStart > 0) stages.put(name, at)
        AppLogger.i(TAG, "stage $name at +$at ms")
    }

    @Synchronized
    fun error(text: String) { if (errors.length() < 20) errors.put(scrub(text).take(300)) }

    /** Why the secretary let go of the call: the button, the model's own "transfer", or an error. */
    fun handover(reason: String) { if (handover == null) handover = scrub(reason).take(300) }

    /** Version of the hub's secretary playbook this call ran on, so a bad call points at the rules it used. */
    @Volatile private var playbook: String? = null
    fun playbook(version: String) { playbook = version.ifBlank { null }; AppLogger.i(TAG, "playbook ${version.ifBlank { "(none: built-in texts)" }}") }

    /** Switches that were on in this call, so a better or worse call can be traced to them (Siax 8 Dec 2026). */
    @Volatile private var features: List<String> = emptyList()
    fun features(on: List<String>) { features = on; AppLogger.i(TAG, "features on: ${on.ifEmpty { listOf("none") }.joinToString()}") }

    @Synchronized
    fun snapshot(): JSONObject = JSONObject()
        .put("stages_ms", stages).put("turns", turns).put("errors", errors).put("spoken", spoken)
        .put("counts", counts).put("stream", stream).put("longest_silence_ms", longestSilence)
        .put("handover", handover ?: JSONObject.NULL)
        .put("playbook", playbook ?: JSONObject.NULL)
        .put("features", JSONArray(features))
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
                if (t - heard > longestSilence) longestSilence = t - heard
                if (turns.length() < 60) turns.put(JSONObject().put("endpoint", finalAt - heard).put("hub", hubMs)
                    .put("tts", t - sayStart).put("total", t - heard).put("end_to_first_audio_ms", t - heard))
            }
        } else if (greeted) {
            // Not an answer to a caller's sentence: a hold, filler, re-prompt or hand-over line. These were
            // logged as "greeting" before, which looked like 13 extra greetings in A56 call 730 (9 Dec).
            AppLogger.i(TAG, "extra line: first audio at +${t - callStart} ms (tts=${t - sayStart} ms)")
        } else {
            greeted = true
            AppLogger.i(TAG, "greeting: first audio at +${t - callStart} ms (tts=${t - sayStart} ms)")
            synchronized(this) { stages.put("greeting_audio", t - callStart); stages.put("greeting_tts", t - sayStart) }
        }
        finalAt = 0; hubMs = -1
    }
}
