/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.debug

import android.content.Context
import android.util.Base64
import com.baba.callvault.integrations.secretary.AudioCapture
import com.baba.callvault.integrations.secretary.AudioPlayback
import com.baba.callvault.integrations.secretary.AudioRoute
import com.baba.callvault.integrations.secretary.SecretaryHubClient
import com.baba.callvault.integrations.secretary.Soniox
import com.baba.callvault.integrations.secretary.SonioxEars
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/*
 * DEBUG ONLY. The "synthetic customer" for the emulator test: an emulator has no microphone, so the
 * customer's sentences are spoken by Soniox text-to-speech (another voice) and fed into the
 * secretary's ears as if they came from the microphone; the secretary's own speech is recorded
 * instead of played, then turned back into text to check it said what it meant (round trip).
 */

/** Microphone stand-in: real-time paced 16 kHz PCM; silence between sentences so Soniox finds the end. */
internal class PcmFeed : AudioCapture(AudioRoute.SPEAKER_TEST) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var current: ByteArray? = null
    private var pos = 0
    private val closed = AtomicBoolean(false)

    fun push(pcm: ByteArray) { queue.add(pcm + ByteArray(sampleRate * 2 * 2)) }   // + 2 s of silence

    override fun open() {}

    override fun read(buf: ByteArray): Int {
        if (closed.get()) return -1
        Thread.sleep(buf.size * 1000L / (sampleRate * 2))                         // real time
        val cur = current ?: queue.poll()?.also { current = it; pos = 0 }
        if (cur == null) { buf.fill(0); return buf.size }
        val n = minOf(buf.size, cur.size - pos)
        System.arraycopy(cur, pos, buf, 0, n)
        if (n < buf.size) buf.fill(0, n, buf.size)
        pos += n
        if (pos >= cur.size) current = null
        return buf.size
    }

    override fun close() { closed.set(true) }
}

/** Speaker stand-in: keeps every sentence the secretary says as PCM instead of playing it. */
internal class PcmTape(context: Context) : AudioPlayback(context, AudioRoute.SPEAKER_TEST) {
    val utterances = mutableListOf<ByteArrayOutputStream>()

    @Synchronized override fun begin() { utterances.add(ByteArrayOutputStream()) }
    @Synchronized override fun write(pcm: ByteArray) { utterances.lastOrNull()?.write(pcm) }
    override fun drain(timeoutMs: Long) {}
    override fun stopNow() {}
    override fun close() {}
}

internal object SyntheticVoice {

    /** Soniox text-to-speech into one PCM buffer (blocking, max 30 s). */
    fun speak(keys: SecretaryHubClient.SpeechKeys, text: String, voice: String?, rate: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val done = CountDownLatch(1)
        var error: String? = null
        val ws = Soniox.open(keys.ttsUrl, keys.ttsKey, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val c = JSONObject().put("stream_id", "c").put("model", keys.ttsModel).put("language", keys.ttsLanguage)
                    .put("audio_format", "pcm_s16le").put("sample_rate", rate)
                voice?.let { c.put("voice", it) }
                webSocket.send(c.toString())
                webSocket.send(JSONObject().put("stream_id", "c").put("text", text).put("text_end", true).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.has("error_code")) { error = m.optString("error_message"); done.countDown(); return }
                m.optString("audio").takeIf { it.isNotEmpty() }?.let { out.write(Base64.decode(it, Base64.DEFAULT)) }
                if (m.optBoolean("audio_end") || m.optBoolean("terminated")) done.countDown()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { error = t.toString(); done.countDown() }
        })
        val ok = done.await(30, TimeUnit.SECONDS)
        ws.close(1000, null)
        if (!ok || error != null || out.size() == 0) throw IllegalStateException("customer TTS: ${error ?: "no audio"}")
        return out.toByteArray()
    }

    /** Soniox speech-to-text of a finished recording (resampled to 16 kHz), blocking. */
    fun hear(keys: SecretaryHubClient.SpeechKeys, pcm: ByteArray, rate: Int): String {
        val feed = PcmFeed()
        val heard = StringBuilder()
        val idle = CountDownLatch(1)
        val ears = SonioxEars(keys, feed, onPartial = {}, onFinal = { heard.append(it).append(' ') },
            onError = { idle.countDown() })
        feed.push(resample(pcm, rate, feed.sampleRate))
        ears.start()
        idle.await(pcm.size * 1000L / (rate * 2) + 6000, TimeUnit.MILLISECONDS)   // the audio length + 6 s
        ears.stop()
        return heard.toString().trim()
    }

    fun resample(pcm: ByteArray, from: Int, to: Int): ByteArray {
        if (from == to) return pcm
        val n = pcm.size / 2
        val m = (n.toLong() * to / from).toInt()
        val out = ByteArray(m * 2)
        for (i in 0 until m) {
            val j = minOf(n - 1, (i.toLong() * from / to).toInt())
            out[2 * i] = pcm[2 * j]; out[2 * i + 1] = pcm[2 * j + 1]
        }
        return out
    }

    /** 0..1 likeness of two Persian sentences (letters only, Arabic/Persian letter forms unified). */
    fun likeness(a: String, b: String): Double {
        fun norm(s: String) = s.replace('ي', 'ی').replace('ك', 'ک').replace("‌", "")
            .filter { it.isLetterOrDigit() }.lowercase()
        val x = norm(a); val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        val d = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..y.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (x[i - 1] == y[j - 1]) 0 else 1)
                prev = t
            }
        }
        return 1.0 - d[y.length].toDouble() / maxOf(x.length, y.length)
    }

    fun wav(file: File, pcm: ByteArray, rate: Int) {
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(0)
            fun i32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            fun i16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
            f.write("RIFF".toByteArray()); f.write(i32(36 + pcm.size)); f.write("WAVEfmt ".toByteArray())
            f.write(i32(16)); f.write(i16(1)); f.write(i16(1)); f.write(i32(rate)); f.write(i32(rate * 2)); f.write(i16(2)); f.write(i16(16))
            f.write("data".toByteArray()); f.write(i32(pcm.size)); f.write(pcm)
        }
    }
}
