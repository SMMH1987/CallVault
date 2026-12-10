/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject

/** One OkHttp client for both Soniox sockets; the key goes in the same sub-protocol header browsers use. */
internal object Soniox {
    /** Used when the hub names no voice: Soniox real-time TTS requires one ("Missing voice"). Adrian speaks Persian in the web demo (28 Nov 2026). */
    const val DEFAULT_VOICE = "Adrian"

    /**
     * 4 s to connect instead of OkHttp's 10 s default: from Siax's home line the TLS handshake to the
     * speech service measured 0.4-2.5 s (30 tries, 7 Dec 2026), so 4 s means a dead link, and a second
     * try beats ten seconds of silence for the caller.
     */
    val http: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS).build() }

    fun open(url: String, key: String, listener: WebSocketListener): WebSocket =
        http.newWebSocket(Request.Builder().url(url).header("Sec-WebSocket-Protocol", "soniox-api-key, $key").build(), listener)
}

/**
 * Speech-to-text, live (Soniox real-time, model from the hub, Persian hint). Final tokens are
 * collected until Soniox marks the end of the customer's sentence ("<end>" token, endpoint
 * detection), then the sentence goes to [onFinal]. Everything not final yet goes to [onPartial].
 */
/**
 * The Soniox real-time settings this project already tuned and measured in the web demo
 * (soniox-live-agent, preset «متعادل» 28–29 Nov 2026) and that the phone app never carried over:
 * the official low-latency recipe is endpoint_latency_adjustment_level 2 + endpoint_sensitivity 0.3
 * + max_endpoint_delay_ms 1500 (docs.soniox.com/stt/rt/endpoint-detection; level and sensitivity work
 * on stt-rt-v5/v6 only), plus enable_agent_text_input so the model knows what the agent just said
 * (docs.soniox.com/stt/rt/agent-text-input). The hub may override any of these per company.
 */
internal object SpeechTuning {
    val STT_KEYS = listOf("endpoint_latency_adjustment_level", "endpoint_sensitivity", "max_endpoint_delay_ms",
        "enable_agent_text_input", "context", "language_hints_strict")

    fun sttDefaults(): JSONObject = JSONObject()
        .put("endpoint_latency_adjustment_level", 2)
        .put("endpoint_sensitivity", 0.3)
        .put("max_endpoint_delay_ms", 1500)
        .put("enable_agent_text_input", true)
}

internal class SonioxEars(
    private val keys: SecretaryHubClient.SpeechKeys,
    private val capture: AudioCapture,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
) : SecretaryEngine.Ears {

    private var socket: WebSocket? = null
    private val running = AtomicBoolean(false)
    private val finalText = StringBuilder()
    /**
     * Switch 'confirm_unsure': words of the last final sentence heard with confidence under [unsureBelow]
     * (Soniox token confidence 0.0-1.0, docs.soniox.com/stt/concepts/confidence-scores). 0 = off.
     */
    @Volatile var unsureBelow = 0.0
    @Volatile var lastUnsure: List<String> = emptyList()
    private val unsure = ArrayList<String>()
    private val word = StringBuilder()
    private var wordMin = 1.0
    private fun flushWord() {
        val w = word.toString().trim()
        if (w.isNotEmpty() && wordMin < unsureBelow) unsure += w
        word.setLength(0); wordMin = 1.0
    }
    /** Audio position sent so far, and when each 100 ms frame left: to measure the real STT lag. */
    @Volatile private var sentSamples = 0L
    private val sentAt = ArrayDeque<LongArray>()
    @Volatile private var lastEndMs = -1L
    private val pendingAgent = ArrayList<String>()
    @Volatile private var configSent = false
    /** Audio sent so far, and how much of it Soniox has processed (total_audio_proc_ms): the real backlog. */
    @Volatile private var sentMs = 0L
    @Volatile private var procMs = 0L
    /** When Soniox last told us how far it is ([procMs]). A stale value is not a backlog (see [send]). */
    @Volatile private var procAt = 0L

    override fun behindMs(): Long = if (socket == null) 0 else (sentMs - procMs).coerceAtLeast(0)

    /**
     * The real speech-to-text lag for a word: now minus the moment the audio holding its end
     * (Soniox's end_ms, a position in the audio we sent) was read from the call. Unlike the time
     * the text arrived, this includes every queue on the way (A56 call 7 Dec: 16-35 s).
     */
    private fun lagMs(endMs: Long): Long? = synchronized(sentAt) {
        sentAt.firstOrNull { it[0] >= endMs }?.let { android.os.SystemClock.elapsedRealtime() - it[1] }
    }

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            capture.open()
        } catch (e: Exception) {
            running.set(false)
            AppLogger.w("CV:SecTiming", "stt capture open failed: ${e.message}")
            SecretaryTiming.error("capture: ${e.message}")
            SecretaryTiming.handover("call audio could not be opened")
            onError(e.message ?: "audio")
            return
        }
        val openedAt = android.os.SystemClock.elapsedRealtime()
        socket = Soniox.open(keys.sttUrl, keys.sttKey, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                SecretaryTiming.speechConnected(android.os.SystemClock.elapsedRealtime() - openedAt)
                // The config MUST be the first frame: anything before it is refused (Soniox 400
                // "Missing audio format"). Agent text that arrived earlier waits until now.
                webSocket.send(config().toString())
                val held = synchronized(pendingAgent) { configSent = true; pendingAgent.toList().also { pendingAgent.clear() } }
                held.forEach { webSocket.send(it) }
                Thread({ pump(webSocket) }, "secretary-stt").start()
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (running.get()) {
                    AppLogger.w("CV:SecTiming", "stt socket failed: ${t.message ?: response?.code}")
                    SecretaryTiming.error("stt socket: ${t.message ?: response?.code}")
                    SecretaryTiming.handover("stt socket failed")
                    onError("STT: ${t.message ?: response?.code}")
                }
            }
        })
    }

    private fun config() = JSONObject()
        .put("api_key", keys.sttKey)
        .put("model", keys.sttModel)
        // μ-law (G.711) at 8 kHz = 8 KB/s, the telephone standard: a GSM call carries nothing above
        // ~3.4 kHz, so 16 kHz only doubled the bytes (A56 7 Dec: 16 KB/s on a 9-12 KB/s uplink).
        .put("audio_format", "mulaw")
        .put("sample_rate", STT_RATE)
        .put("num_channels", 1)
        .put("language_hints", JSONArray(keys.languageHints))
        .put("enable_endpoint_detection", true)
        .also { c ->
            val tuning = SpeechTuning.sttDefaults()
            keys.sttTuning?.let { o -> o.keys().forEach { k -> tuning.put(k, o.get(k)) } }
            tuning.keys().forEach { k -> c.put(k, tuning.get(k)) }
        }

    /**
     * Tells Soniox what the secretary is about to say (enable_agent_text_input, stt-rt-v6): short
     * answers after it ("بله", "نه") are recognised better and its own voice is filtered if it leaks in.
     */
    fun agentText(text: String) {
        val msg = JSONObject().put("type", "agent_text").put("text", text).put("end_of_segment", true).toString()
        synchronized(pendingAgent) {
            if (!configSent) { pendingAgent.add(msg); return }   // the greeting is spoken before the STT socket is open
        }
        val ws = socket ?: return
        runCatching { ws.send(msg) }
    }

    /**
     * Sends the caller's audio as it comes, and never lets it fall behind.
     *
     * A56 call 7 Dec 17:35: the text arrived 16 s, then 35 s after the caller spoke, growing through
     * the call; the language model took only 1.4 s. Raw PCM is 32 KB/s and OkHttp queues whatever the
     * network cannot carry yet, so a slow uplink turns into an ever-growing delay. Now: μ-law
     * (16 KB/s), one log line a second (read / sent / queued, tag CV:SecTiming), and audio older than
     * [MAX_QUEUED_MS] is dropped instead of queued: the secretary stays on the present moment.
     */
    private fun pump(ws: WebSocket) {
        val buf = ByteArray(capture.sampleRate / 10 * 2)          // 100 ms of PCM-16 at the capture rate
        val step = (capture.sampleRate / STT_RATE).coerceAtLeast(1) // 16 kHz -> 8 kHz: 2
        val law = ByteArray(buf.size / 2 / step + 1)
        var readSec = 0; var sentSec = 0; var dropped = 0
        var tick = android.os.SystemClock.elapsedRealtime()
        while (running.get()) {
            val n = capture.read(buf)
            if (n < 0) break
            if (n > 0) {
                readSec += n
                val samples = n / 2
                var m = 0
                var i = 0
                while (i + step <= samples) {
                    // Average `step` samples: a simple low-pass before dropping to 8 kHz (no aliasing
                    // of the little energy a call has above 4 kHz).
                    var acc = 0
                    for (k in 0 until step) acc += ((buf[2 * (i + k)].toInt() and 0xFF) or (buf[2 * (i + k) + 1].toInt() shl 8)).toShort().toInt()
                    law[m++] = Mulaw.encode(acc / step)
                    i += step
                }
                // The backlog is measured where it really is: audio Soniox has not processed yet. OkHttp's
                // queueSize() stayed ~0 on the A56 while the kernel buffer held 10-50 s (7 Dec 20:43/20:44).
                // Only a FRESH progress report proves a backlog. Soniox sends nothing while it hears only
                // silence, so an old procMs made "behind" look stuck at ~3 s: everything was dropped, Soniox got
                // nothing, never answered, and closed with 408 after 20 s (A56 call 10 Dec 10:18 Berlin).
                if (sttShouldDrop(ws.queueSize(), behindMs(), android.os.SystemClock.elapsedRealtime() - procAt)) dropped += m
                else {
                    ws.send(law.toByteString(0, m)); sentSec += m
                    sentSamples += m
                    sentMs = sentSamples * 1000L / STT_RATE
                    val now = android.os.SystemClock.elapsedRealtime()
                    synchronized(sentAt) {
                        sentAt.addLast(longArrayOf(sentMs, now))
                        while (sentAt.isNotEmpty() && now - sentAt.first()[1] > 90_000) sentAt.removeFirst()  // by time, not count
                    }
                }
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - tick >= 1000) {
                AppLogger.i("CV:SecTiming", "stt audio: read=${readSec}B sent=${sentSec}B queued=${ws.queueSize()}B behind=${behindMs()}ms dropped=${dropped}B/s")
                SecretaryTiming.behind(behindMs())
                if (dropped > 0) SecretaryTiming.dropped(dropped * 1000L / STT_RATE)
                readSec = 0; sentSec = 0; dropped = 0; tick = now
            }
        }
    }

    internal fun handle(text: String) {
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return
        m.optLong("total_audio_proc_ms", -1).takeIf { it >= 0 }?.let { procMs = it; procAt = android.os.SystemClock.elapsedRealtime() }
        if (m.has("error_code")) {
            AppLogger.w("CV:SecTiming", "stt error ${m.optInt("error_code")}: ${m.optString("error_message")}")
            SecretaryTiming.error("stt ${m.optInt("error_code")}: ${m.optString("error_message")}")
            SecretaryTiming.handover("stt error ${m.optInt("error_code")}: ${m.optString("error_message")}")
            onError("STT: " + m.optString("error_message")); return
        }
        val tokens = m.optJSONArray("tokens") ?: return
        val live = StringBuilder()
        var end = false
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            val s = t.optString("text")
            when {
                s == "<end>" -> end = true
                t.optBoolean("is_final") -> {
                    finalText.append(s)
                    if (unsureBelow > 0) {
                        if (s.startsWith(" ")) flushWord()
                        word.append(s); wordMin = minOf(wordMin, t.optDouble("confidence", 1.0))
                    }
                    if (s.isNotBlank()) { SecretaryTiming.word(); t.optLong("end_ms", -1).takeIf { it > 0 }?.let { lastEndMs = it } }
                }
                else -> { live.append(s); if (s.isNotBlank()) SecretaryTiming.word() }
            }
        }
        if (end && finalText.isNotBlank()) {
            val sentence = finalText.toString().trim()
            finalText.setLength(0)
            flushWord(); lastUnsure = unsure.toList(); unsure.clear()
            SecretaryTiming.final()
            if (lastEndMs > 0) {
                val lag = lagMs(lastEndMs) ?: -1
                AppLogger.i("CV:SecTiming", "stt lag: last word ended in the call $lag ms before its sentence was final")
                SecretaryTiming.sttLag(lag)
            }
            onFinal(sentence)
        } else {
            onPartial((finalText.toString() + live).trim())
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        capture.close()
        socket?.let { runCatching { it.send(ByteString.EMPTY) }; it.close(1000, null) }
        socket = null
    }
}

/**
 * Text-to-speech (Soniox real-time TTS). One socket per sentence: config, the text, end of text;
 * audio arrives as base64 PCM chunks and goes straight to [playback].
 */
private const val SPARE_MAX_AGE_MS = 15_000L
/** A new waiting socket is opened this long before the old one would be thrown away. */
private const val SPARE_RENEW_EARLY_MS = 4_000L
private const val MAX_QUEUED_MS = 2_000L
/** Speech-to-text sample rate: 8 kHz, the telephone band (ITU-T G.711). */
private const val STT_RATE = 8_000
/** Past this much unprocessed audio, new audio is dropped so the secretary hears the present, not the past. */
private const val MAX_BEHIND_MS = 3_000L
/** A Soniox progress report older than this is stale: audio is sent again (no drop) until a new one comes. */
private const val PROGRESS_FRESH_MS = 1_500L

/**
 * Drop this frame instead of sending it? Pure, so a JVM test can replay the 10 Dec 10:18 log shape.
 * [queuedBytes] OkHttp's own queue; [behindMs] audio sent minus audio Soniox reported processed;
 * [progressAgeMs] how long ago that report came. Only a fresh report proves a real backlog.
 */
internal fun sttShouldDrop(queuedBytes: Long, behindMs: Long, progressAgeMs: Long): Boolean =
    queuedBytes > STT_RATE.toLong() * MAX_QUEUED_MS / 1000 || (progressAgeMs < PROGRESS_FRESH_MS && behindMs > MAX_BEHIND_MS)

/** ITU-T G.711 μ-law encoder (16-bit linear → 8-bit), the standard bias-and-segment form. */
internal object Mulaw {
    fun encode(sample: Int): Byte {
        var s = sample
        val sign = if (s < 0) 0x80 else 0
        if (s < 0) s = -s
        if (s > 32635) s = 32635
        s += 0x84
        var exp = 7
        var mask = 0x4000
        while (exp > 0 && (s and mask) == 0) { exp--; mask = mask shr 1 }
        val mant = (s shr (exp + 3)) and 0x0F
        return (sign or (exp shl 4) or mant).inv().toByte()
    }
}

internal class SonioxMouth(
    private val keys: SecretaryHubClient.SpeechKeys,
    private val playback: AudioPlayback,
) : SecretaryEngine.Mouth {

    @Volatile private var socket: WebSocket? = null
    @Volatile private var generation = 0
    /**
     * Switch 'audio_cache' (off by default): a fixed sentence already saved on the phone plays at once from
     * the saved copy, without asking the speech service (PolyAI audio caching). Off: the saved copy is
     * only a fallback when the service fails, as before.
     */
    @Volatile var cacheFirst = false

    /**
     * A TTS socket opened ahead of time, so a sentence does not wait for the TLS + WebSocket handshake
     * (the web demo measured this as «اتصال TTS»; Vapi/LiveKit pre-connect the same way). Listener
     * calls go to whoever takes it. Thrown away after [SPARE_MAX_AGE_MS] so it never hits an idle timeout.
     */
    private inner class Spare {
        @Volatile var target: WebSocketListener? = null
        @Volatile var open = false
        @Volatile var failed = false
        val born = android.os.SystemClock.elapsedRealtime()
        val ws: WebSocket = Soniox.open(keys.ttsUrl, keys.ttsKey, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { open = true; target?.onOpen(webSocket, response) }
            override fun onMessage(webSocket: WebSocket, text: String) { target?.onMessage(webSocket, text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failed = true; target?.onFailure(webSocket, t, response) }
        })
        fun fresh() = !failed && android.os.SystemClock.elapsedRealtime() - born < SPARE_MAX_AGE_MS
    }
    @Volatile private var spare: Spare? = null

    /** Opens the next socket now; called at the start of the call and after every sentence. */
    fun prewarm() {
        val old = spare
        if (old != null && old.fresh()) return
        old?.ws?.cancel()
        spare = runCatching { Spare() }.getOrNull()
    }

    /**
     * Called every second during the call: replaces the waiting socket a few seconds BEFORE it ages out,
     * so the next sentence always finds an open one (v109 call 7 Dec 21:21: two of four slow first-audio
     * turns, 1.6-2.1 s instead of 0.5 s, had a spare older than 15 s that had been thrown away).
     */
    fun keepFresh() {
        val s = spare
        if (s == null || s.failed) { prewarm(); return }
        if (s.target == null && android.os.SystemClock.elapsedRealtime() - s.born > SPARE_MAX_AGE_MS - SPARE_RENEW_EARLY_MS) {
            val next = runCatching { Spare() }.getOrNull() ?: return
            spare = next
            s.ws.cancel()
        }
    }

    /**
     * Before the call is answered: a voice socket must be open, or the phone keeps ringing for a person
     * (A56 7 Dec 20:14: the greeting's socket never opened, the caller heard 11 s of silence). Two tries.
     */
    fun ready(timeoutMs: Long = 4_000): Boolean {
        repeat(2) { attempt ->
            prewarm()
            val until = android.os.SystemClock.elapsedRealtime() + timeoutMs
            while (android.os.SystemClock.elapsedRealtime() < until) {
                val s = spare ?: break
                if (s.open) { SecretaryTiming.stage("tts_ready"); return true }
                if (s.failed) break
                android.os.SystemClock.sleep(50)
            }
            AppLogger.w("CV:SecTiming", "tts socket not open (try ${attempt + 1})")
            SecretaryTiming.error("tts connect try ${attempt + 1}")
            spare?.ws?.cancel(); spare = null
        }
        return false
    }

    override fun say(text: String, onDone: (String?) -> Unit) = say(text, onDone, retried = false)

    private fun say(text: String, onDone: (String?) -> Unit, retried: Boolean) {
        if (cacheFirst && VoiceCache.worthKeeping(text)) {
            VoiceCache.get(keys.voice, playback.sampleRate, text)?.let { saved ->
                val g = ++generation
                AppLogger.i("CV:SecTiming", "tts: fixed sentence from the phone's saved copy")
                playback.begin()
                SecretaryTiming.sayStarted(); SecretaryTiming.firstAudio(); SecretaryTiming.spokenStart(text)
                Thread({ playback.write(saved); playback.drain(); if (g == generation) { SecretaryTiming.spokenEnd(); onDone(null) } }, "secretary-tts-cached").start()
                return
            }
        }
        val gen = ++generation
        val done = AtomicBoolean(false)
        val pcm = java.io.ByteArrayOutputStream()
        fun finish(err: String?) {
            if (!done.compareAndSet(false, true)) return
            if (err == null) { if (pcm.size() > 0) VoiceCache.put(keys.voice, playback.sampleRate, text, pcm.toByteArray()); onDone(null); return }
            AppLogger.w("CV:SecTiming", "tts failed: $err")
            SecretaryTiming.error(err.take(200))
            // A saved recording of the same sentence (an earlier call) plays instead of silence.
            val saved = if (pcm.size() == 0) VoiceCache.get(keys.voice, playback.sampleRate, text) else null
            if (saved != null) {
                AppLogger.i("CV:SecTiming", "tts: played the saved recording instead")
                SecretaryTiming.spokenStart(text)
                Thread({ playback.write(saved); playback.drain(); if (gen == generation) { SecretaryTiming.spokenEnd(); onDone(null) } }, "secretary-tts-saved").start()
            } else onDone(err)
        }
        playback.begin()
        SecretaryTiming.sayStarted()
        val firstAudio = AtomicBoolean(false)
        val sentence = text                          // onMessage's own "text" is the socket message
        val configSent = AtomicBoolean(false)
        fun sendConfig(webSocket: WebSocket) {
            if (!configSent.compareAndSet(false, true)) return
            val config = JSONObject().put("stream_id", "s$gen").put("model", keys.ttsModel)
                .put("language", keys.ttsLanguage).put("audio_format", "pcm_s16le").put("sample_rate", playback.sampleRate)
            config.put("voice", keys.voice?.takeIf { it.isNotBlank() } ?: Soniox.DEFAULT_VOICE)   // Soniox TTS refuses a config without a voice
            webSocket.send(config.toString())
            webSocket.send(JSONObject().put("stream_id", "s$gen").put("text", text).put("text_end", false).toString())
            webSocket.send(JSONObject().put("stream_id", "s$gen").put("text", "").put("text_end", true).toString())
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = sendConfig(webSocket)

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.has("error_code")) {
                    SecretaryTiming.error("tts ${m.optInt("error_code")}: ${m.optString("error_message")}")
                    finish("TTS: " + m.optString("error_message")); webSocket.cancel(); return
                }
                m.optString("audio").takeIf { it.isNotEmpty() }?.let {
                    if (firstAudio.compareAndSet(false, true)) { SecretaryTiming.firstAudio(); SecretaryTiming.spokenStart(sentence) }
                    val bytes = Base64.decode(it, Base64.DEFAULT)
                    playback.write(bytes)
                    if (VoiceCache.worthKeeping(sentence)) pcm.write(bytes)
                }
                if (m.optBoolean("audio_end") || m.optBoolean("terminated")) {
                    webSocket.close(1000, null)
                    Thread({ playback.drain(); if (gen == generation) { SecretaryTiming.spokenEnd(); finish(null) } }, "secretary-tts-drain").start()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != generation) return
                // Nothing played yet and no retry so far: one more socket, before giving up.
                if (!retried && !firstAudio.get() && done.compareAndSet(false, true)) {
                    AppLogger.w("CV:SecTiming", "tts socket failed (${t.message ?: response?.code}); retrying once")
                    SecretaryTiming.error("tts socket: ${t.message ?: response?.code}; retry")
                    say(text, onDone, retried = true); return
                }
                finish("TTS: ${t.message ?: response?.code}")
            }
        }
        val warm = spare?.takeIf { it.fresh() }
        if (warm == null) spare?.ws?.cancel()
        spare = null
        if (warm != null) {
            warm.target = listener
            socket = warm.ws
            if (warm.open) sendConfig(warm.ws)   // already open: no onOpen will come; configSent guards the race
        } else {
            socket = Soniox.open(keys.ttsUrl, keys.ttsKey, listener)
        }
        prewarm()
    }

    /** End of the call: drop the socket kept warm for a next sentence. */
    fun release() {
        spare?.ws?.cancel()
        spare = null
    }

    override fun stop() {
        generation++
        SecretaryTiming.spokenEnd()                  // a cut-off sentence ends where the audio stopped
        socket?.cancel()
        socket = null
        playback.stopNow()
    }
}
