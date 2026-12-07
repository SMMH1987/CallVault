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
import org.json.JSONObject

/** One OkHttp client for both Soniox sockets; the key goes in the same sub-protocol header browsers use. */
internal object Soniox {
    /** Used when the hub names no voice: Soniox real-time TTS requires one ("Missing voice"). Adrian speaks Persian in the web demo (28 Nov 2026). */
    const val DEFAULT_VOICE = "Adrian"

    val http: OkHttpClient by lazy { OkHttpClient.Builder().build() }

    fun open(url: String, key: String, listener: WebSocketListener): WebSocket =
        http.newWebSocket(Request.Builder().url(url).header("Sec-WebSocket-Protocol", "soniox-api-key, $key").build(), listener)
}

/**
 * Speech-to-text, live (Soniox real-time, model from the hub, Persian hint). Final tokens are
 * collected until Soniox marks the end of the customer's sentence ("<end>" token, endpoint
 * detection), then the sentence goes to [onFinal]. Everything not final yet goes to [onPartial].
 */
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

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            capture.open()
        } catch (e: Exception) {
            running.set(false)
            onError(e.message ?: "audio")
            return
        }
        socket = Soniox.open(keys.sttUrl, keys.sttKey, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(config().toString())
                Thread({ pump(webSocket) }, "secretary-stt").start()
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (running.get()) onError("STT: ${t.message ?: response?.code}")
            }
        })
    }

    private fun config() = JSONObject()
        .put("api_key", keys.sttKey)
        .put("model", keys.sttModel)
        .put("audio_format", "pcm_s16le")
        .put("sample_rate", capture.sampleRate)
        .put("num_channels", 1)
        .put("language_hints", JSONArray(keys.languageHints))
        .put("enable_endpoint_detection", true)
        // Soniox waits up to 2000 ms (default) after speech ends before it calls the sentence done;
        // 800 ms (allowed 500..3000) answers sooner. docs.soniox.com/stt/rt/endpoint-detection, 7 Dec 2026.
        .put("max_endpoint_delay_ms", 800)

    private fun pump(ws: WebSocket) {
        val buf = ByteArray(capture.sampleRate / 10 * 2)          // 100 ms frames
        while (running.get()) {
            val n = capture.read(buf)
            if (n < 0) break
            if (n > 0) ws.send(buf.toByteString(0, n))
        }
    }

    internal fun handle(text: String) {
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (m.has("error_code")) { onError("STT: " + m.optString("error_message")); return }
        val tokens = m.optJSONArray("tokens") ?: return
        val live = StringBuilder()
        var end = false
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            val s = t.optString("text")
            when {
                s == "<end>" -> end = true
                t.optBoolean("is_final") -> finalText.append(s)
                else -> live.append(s)
            }
        }
        if (end && finalText.isNotBlank()) {
            val sentence = finalText.toString().trim()
            finalText.setLength(0)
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
internal class SonioxMouth(
    private val keys: SecretaryHubClient.SpeechKeys,
    private val playback: AudioPlayback,
) : SecretaryEngine.Mouth {

    @Volatile private var socket: WebSocket? = null
    @Volatile private var generation = 0

    override fun say(text: String, onDone: (String?) -> Unit) {
        val gen = ++generation
        val done = AtomicBoolean(false)
        fun finish(err: String?) { if (done.compareAndSet(false, true)) onDone(err) }
        playback.begin()
        socket = Soniox.open(keys.ttsUrl, keys.ttsKey, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val config = JSONObject().put("stream_id", "s$gen").put("model", keys.ttsModel)
                    .put("language", keys.ttsLanguage).put("audio_format", "pcm_s16le").put("sample_rate", playback.sampleRate)
                config.put("voice", keys.voice?.takeIf { it.isNotBlank() } ?: Soniox.DEFAULT_VOICE)   // Soniox TTS refuses a config without a voice
                webSocket.send(config.toString())
                webSocket.send(JSONObject().put("stream_id", "s$gen").put("text", text).put("text_end", false).toString())
                webSocket.send(JSONObject().put("stream_id", "s$gen").put("text", "").put("text_end", true).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.has("error_code")) { finish("TTS: " + m.optString("error_message")); webSocket.cancel(); return }
                m.optString("audio").takeIf { it.isNotEmpty() }?.let { playback.write(Base64.decode(it, Base64.DEFAULT)) }
                if (m.optBoolean("audio_end") || m.optBoolean("terminated")) {
                    webSocket.close(1000, null)
                    Thread({ playback.drain(); if (gen == generation) finish(null) }, "secretary-tts-drain").start()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen == generation) finish("TTS: ${t.message ?: response?.code}")
            }
        })
    }

    override fun stop() {
        generation++
        socket?.cancel()
        socket = null
        playback.stopNow()
    }
}
