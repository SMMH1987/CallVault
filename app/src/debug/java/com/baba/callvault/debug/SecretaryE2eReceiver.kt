/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.secretary.SecretaryEngine
import com.baba.callvault.integrations.secretary.SecretaryHubClient
import com.baba.callvault.integrations.secretary.SonioxEars
import com.baba.callvault.integrations.secretary.SonioxMouth
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * DEBUG BUILDS ONLY (src/debug): end-to-end test of the live secretary without a microphone, for the
 * emulator test on GitHub Actions. The customer's sentences come as text instead of speech; the
 * real conversation loop ([SecretaryEngine]) and the real hub client talk to the real hub and its
 * language model. Speech (Soniox) is not used: an emulator has no microphone.
 *
 *   adb shell am broadcast -n <package>/com.baba.callvault.debug.SecretaryE2eReceiver \
 *     -a com.baba.callvault.debug.SECRETARY_E2E --es url https://hub --es key hdv_… --es lines "سلام|قیمت گل رز؟"
 *
 * With --es voice 1 the customer speaks: each sentence is spoken once by Soniox (another voice),
 * kept in files/customer/ (the CI caches it, so it is made only once) and fed to the secretary's
 * real ears (Soniox speech-to-text); the secretary's real speech is recorded and turned back into
 * text to check it (round trip). Recordings: files/audio/ (WAV files).
 *
 * The result is written to files/secretary-e2e.json and logged under the tag SecretaryE2E.
 * With url and key, they are also saved as the app's hub settings, so the app screens show "connected".
 */
class SecretaryE2eReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarServerUrl(it) }
        intent.getStringExtra("key")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarDeviceKey(it) }
        val lines = intent.getStringExtra("lines").orEmpty().split('|').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) { Log.i(TAG, "settings saved; no lines to test"); return }
        val voice = intent.getStringExtra("voice") == "1"
        val chainWait = intent.getStringExtra("chain")?.toIntOrNull() ?: 0     // seconds to wait for transcript + summary; 0 = no chain test
        // Scenario (Siax 10 Dec 2026: bugs must be caught by tests, not by real calls), voice mode only:
        //   silent_start  the caller is silent 7 s after the greeting, then speaks (STT must not starve)
        //   hangup_mid    the call ends while the secretary answers; nothing may be said afterwards
        val scenario = intent.getStringExtra("scenario").orEmpty()
        File(app.filesDir, "secretary-e2e.json").delete()
        Thread({ run(app, prefs.getAvanegarServerUrl(), prefs.getAvanegarDeviceKey(), lines, voice, chainWait, scenario) }, "secretary-e2e").start()
    }

    private fun run(app: Context, url: String, key: String, lines: List<String>, voice: Boolean, chainWait: Int, scenario: String = "") {
        val out = JSONObject().put("hub", url).put("started_at", System.currentTimeMillis()).put("scenario", scenario.ifBlank { "normal" })
        val turns = JSONArray()
        try {
            val hub = SecretaryHubClient(url, key)
            val t0 = System.currentTimeMillis()
            val session = hub.start("e2e-" + t0, null, null)
            out.put("session", session.id).put("speech_keys_from_hub", session.speech != null)
            if (voice) {
                val keys = session.speech ?: throw IllegalStateException("voice test: the hub gave no Soniox keys")
                out.put("mode", "voice")
                val pieces = runVoice(app, hub, session, keys, lines, out, turns, scenario)
                com.baba.callvault.utils.AppLogger.i(TAG, "scenario ${out.optString("scenario")}: ${if (out.optBoolean("ok")) "PASS" else "FAIL"} " +
                    "error=${out.optString("error", "-")} stt_error=${out.optString("stt_error", "-")} said_after_hangup=${out.optInt("said_after_hangup", -1)}")
                if (chainWait > 0 && scenario.isBlank()) CallChainTest.run(File(app.filesDir, "audio"), url, key, pieces, out, chainWait)
                out.put("turns", turns)
                File(app.filesDir, "secretary-e2e.json").writeText(out.toString(2))
                Log.i(TAG, "RESULT " + out.toString())
                return
            }
            out.put("mode", "text")
            val loop = Executors.newSingleThreadExecutor()
            val io = Executors.newCachedThreadPool()
            val spoken = java.util.concurrent.LinkedBlockingQueue<String>()
            val brain = object : SecretaryEngine.Brain {
                override fun turn(text: String): SecretaryEngine.Reply {
                    val s = System.currentTimeMillis()
                    return hub.turn(session.id, text).also {
                        turns.put(JSONObject().put("customer", text).put("agent", it.say).put("action", it.action)
                            .put("order_complete", it.orderComplete).put("ms", System.currentTimeMillis() - s))
                    }
                }
                override fun takeover() = hub.takeover(session.id)
                override fun end(outcome: String?, talkSeconds: Int) = hub.end(session.id, outcome, talkSeconds)
            }
            val mouth = object : SecretaryEngine.Mouth {        // no speaker: "spoken" at once
                override fun say(text: String, onDone: (String?) -> Unit) { spoken.add(text); onDone(null) }
                override fun stop() {}
            }
            val ears = object : SecretaryEngine.Ears { override fun start() {}; override fun stop() {} }
            val e = SecretaryEngine(brain, mouth, ears,
                SecretaryEngine.Config(transferText = session.transferText.ifBlank { "شما را به همکارم وصل می‌کنم." }),
                post = { loop.execute(it) }, background = { io.execute(it) }, clock = { System.currentTimeMillis() },
                onState = { })
            loop.execute { e.start(session.say) }
            out.put("greeting", spoken.poll(10, TimeUnit.SECONDS))
            for (line in lines) {
                if (state(loop) { e.current.phase.finished }) break
                loop.execute { e.onFinal(line) }
                if (spoken.poll(40, TimeUnit.SECONDS) == null) { out.put("error", "no answer within 40 s to: $line"); break }
                Thread.sleep(300)
            }
            loop.execute { if (!e.current.phase.finished) e.hangup() }
            Thread.sleep(1500)
            val st = state(loop) { e.current }
            out.put("phase", st.phase.name).put("outcome", st.outcome).put("engine_error", st.error)
            out.put("ok", out.optString("error").isEmpty() && turns.length() > 0 &&
                (0 until turns.length()).all { turns.getJSONObject(it).optString("agent").isNotBlank() })
            loop.shutdown(); io.shutdown()
        } catch (t: Throwable) {
            out.put("ok", false).put("error", t.toString())
        }
        out.put("turns", turns)
        File(app.filesDir, "secretary-e2e.json").writeText(out.toString(2))
        Log.i(TAG, "RESULT " + out.toString())
    }

    private fun runVoice(app: Context, hub: SecretaryHubClient, session: SecretaryHubClient.Session,
                         keys: SecretaryHubClient.SpeechKeys, lines: List<String>, out: JSONObject, turns: JSONArray,
                         scenario: String = ""): List<CallChainTest.Piece> {
        val cache = File(app.filesDir, "customer").apply { mkdirs() }
        val audio = File(app.filesDir, "audio").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val secVoice = keys.voice?.takeIf { it.isNotBlank() } ?: com.baba.callvault.integrations.secretary.Soniox.DEFAULT_VOICE
        val custVoice = runCatching { hub.voices().second.map { it.id }.firstOrNull { it != secVoice } }.getOrNull()
            ?: if (secVoice == "Brooke") "Reid" else "Brooke"            // a second, different voice for the customer
        out.put("customer_voice", custVoice ?: "default").put("secretary_voice", secVoice)
        val feed = PcmFeed()
        val tape = PcmTape(app)
        val loop = Executors.newSingleThreadExecutor()
        val io = Executors.newCachedThreadPool()
        val said = java.util.Collections.synchronizedList(mutableListOf<String>())
        val spoken = java.util.concurrent.LinkedBlockingQueue<String>()
        val heard = java.util.Collections.synchronizedList(mutableListOf<String>())
        val engineRef = java.util.concurrent.atomic.AtomicReference<SecretaryEngine>()
        val ears = SonioxEars(keys, feed,
            onPartial = { t -> loop.execute { engineRef.get()?.onPartial(t) } },
            onFinal = { t -> heard.add(t); loop.execute { engineRef.get()?.onFinal(t) } },
            onError = { m -> out.put("stt_error", m) })
        val brain = object : SecretaryEngine.Brain {
            override fun turn(text: String): SecretaryEngine.Reply {
                val s = System.currentTimeMillis()
                return hub.turn(session.id, text).also {
                    turns.put(JSONObject().put("customer", text).put("agent", it.say).put("action", it.action)
                        .put("order_complete", it.orderComplete).put("ms", System.currentTimeMillis() - s))
                }
            }
            override fun takeover() = hub.takeover(session.id)
            override fun end(outcome: String?, talkSeconds: Int) = hub.end(session.id, outcome, talkSeconds)
        }
        val real = SonioxMouth(keys, tape)
        val mouth = object : SecretaryEngine.Mouth {
            override fun say(text: String, onDone: (String?) -> Unit) {
                said.add(text)
                real.say(text) { err -> onDone(err); spoken.add(err ?: "") }
            }
            override fun stop() = real.stop()
        }
        val e = SecretaryEngine(brain, mouth, ears,
            SecretaryEngine.Config(transferText = session.transferText.ifBlank { "شما را به همکارم وصل می‌کنم." }, silenceMs = 60_000),
            post = { loop.execute(it) }, background = { io.execute(it) }, clock = { System.currentTimeMillis() },
            onState = { })
        engineRef.set(e)
        loop.execute { e.start(session.say) }
        out.put("greeting", session.say)
        if (spoken.poll(40, TimeUnit.SECONDS) == null) out.put("error", "greeting was not spoken within 40 s")
        if (scenario == "silent_start") {
            // The feed gives real-time silence meanwhile; the old stale-backlog check dropped everything after ~3 s.
            Thread.sleep(SILENT_START_MS); out.put("silence_ms", SILENT_START_MS)
        }
        val customer = JSONArray()
        val custPcm = mutableListOf<ByteArray>()
        var made = 0
        var reused = 0
        for ((i, line) in lines.withIndex()) {
            if (out.has("error") || state(loop) { e.current.phase.finished }) break
            val name = java.security.MessageDigest.getInstance("SHA-1")
                .digest("${custVoice ?: "default"}|$line".toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
            val f = File(cache, "$name.pcm")
            if (!f.exists() || f.length() == 0L) { f.writeBytes(SyntheticVoice.speak(keys, line, custVoice, 16_000)); made++ } else reused++
            val pcm = f.readBytes()
            custPcm.add(pcm)
            SyntheticVoice.wav(File(audio, "%02d-customer.wav".format(i * 2 + 1)), pcm, 16_000)
            val before = heard.size
            val saidBefore = said.size
            feed.push(pcm)
            if (scenario == "hangup_mid") {
                // Hang up as soon as the secretary starts its answer, then keep the engine ticking like the app does.
                val until = System.currentTimeMillis() + 90_000
                while (said.size == saidBefore && System.currentTimeMillis() < until) Thread.sleep(50)
                if (said.size == saidBefore) { out.put("error", "the secretary never started an answer to: $line"); break }
                Thread.sleep(400)                                     // mid-sentence
                val atHangup = said.size
                loop.execute { e.hangup() }
                repeat(10) { Thread.sleep(1000); loop.execute { e.tick() } }
                out.put("said_after_hangup", said.size - atHangup)
                customer.put(JSONObject().put("said", line).put("heard", heard.drop(before).joinToString(" "))
                    .put("likeness", SyntheticVoice.likeness(line, heard.drop(before).joinToString(" "))))
                break
            }
            if (spoken.poll(90, TimeUnit.SECONDS) == null) { out.put("error", "no spoken answer within 90 s to: $line"); break }
            val got = heard.drop(before).joinToString(" ")
            customer.put(JSONObject().put("said", line).put("heard", got).put("likeness", SyntheticVoice.likeness(line, got)))
        }
        out.put("customer_audio_made_now", made).put("customer_audio_from_cache", reused)
        loop.execute { if (!e.current.phase.finished) e.hangup() }
        Thread.sleep(1500)
        val st = state(loop) { e.current }
        out.put("phase", st.phase.name).put("outcome", st.outcome).put("engine_error", st.error)
        ears.stop()
        // Round trip: what the secretary actually said, back to text.
        val trip = JSONArray()
        val utter = synchronized(tape) { tape.utterances.map { it.toByteArray() } }
        utter.forEachIndexed { i, pcm ->
            SyntheticVoice.wav(File(audio, "%02d-secretary.wav".format(i * 2)), pcm, tape.sampleRate)
            if (pcm.isEmpty()) return@forEachIndexed
            val back = runCatching { SyntheticVoice.hear(keys, pcm, tape.sampleRate) }.getOrElse { "(STT error: ${it.message})" }
            val meant = said.getOrNull(i).orEmpty()
            trip.put(JSONObject().put("meant", meant).put("heard_back", back).put("likeness", SyntheticVoice.likeness(meant, back))
                .put("seconds", pcm.size / 2.0 / tape.sampleRate))
        }
        out.put("customer_recognition", customer).put("secretary_round_trip", trip)
        // for the call-chain test: the whole call in order, secretary (greeting, answers) and customer in turn
        val pieces = mutableListOf<CallChainTest.Piece>()
        utter.forEachIndexed { i, pcm ->
            if (pcm.isNotEmpty()) pieces.add(CallChainTest.Piece(true, said.getOrNull(i).orEmpty(), SyntheticVoice.resample(pcm, tape.sampleRate, 16_000)))
            custPcm.getOrNull(i)?.let { pieces.add(CallChainTest.Piece(false, lines[i], it)) }
        }
        fun avg(a: JSONArray) = if (a.length() == 0) 0.0 else (0 until a.length()).sumOf { a.getJSONObject(it).getDouble("likeness") } / a.length()
        out.put("customer_likeness_avg", avg(customer)).put("secretary_likeness_avg", avg(trip))
        out.put("ok", when (scenario) {
            // cut-off answer: its round trip is partial by design, so only what this scenario is about is checked
            "hangup_mid" -> !out.has("error") && !out.has("stt_error") && out.optInt("said_after_hangup", -1) == 0 && st.phase.finished
            else -> !out.has("error") && !out.has("stt_error") && turns.length() > 0 && avg(customer) >= 0.6 && avg(trip) >= 0.6
        })
        loop.shutdown(); io.shutdown()
        return pieces
    }

    private fun <T> state(loop: java.util.concurrent.ExecutorService, read: () -> T): T =
        loop.submit<T> { read() }.get(5, TimeUnit.SECONDS)

    companion object {
        private const val TAG = "SecretaryE2E"
        private const val SILENT_START_MS = 7_000L
    }
}
