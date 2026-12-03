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
        Thread({ run(app, prefs.getAvanegarServerUrl(), prefs.getAvanegarDeviceKey(), lines) }, "secretary-e2e").start()
    }

    private fun run(app: Context, url: String, key: String, lines: List<String>) {
        val out = JSONObject().put("hub", url).put("started_at", System.currentTimeMillis())
        val turns = JSONArray()
        try {
            val hub = SecretaryHubClient(url, key)
            val t0 = System.currentTimeMillis()
            val session = hub.start("e2e-" + t0, null, null)
            out.put("session", session.id).put("speech_keys_from_hub", session.speech != null)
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

    private fun <T> state(loop: java.util.concurrent.ExecutorService, read: () -> T): T =
        loop.submit<T> { read() }.get(5, TimeUnit.SECONDS)

    companion object { private const val TAG = "SecretaryE2E" }
}
