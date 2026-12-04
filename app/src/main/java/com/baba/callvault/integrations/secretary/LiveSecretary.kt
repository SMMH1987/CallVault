/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.HubClient
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs one live secretary conversation: asks the hub for a session, wires Soniox speech in and out
 * through the chosen [AudioRoute], and exposes the conversation for the screen. One at a time.
 */
internal object LiveSecretary {

    data class Ui(
        val running: Boolean = false,
        val starting: Boolean = false,
        val route: AudioRoute = AudioRoute.SPEAKER_TEST,
        val state: SecretaryEngine.State = SecretaryEngine.State(),
        val error: String? = null,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()

    private val loop = Executors.newSingleThreadScheduledExecutor { Thread(it, "secretary-loop") }
    private val io = Executors.newCachedThreadPool { Thread(it, "secretary-io") }
    private var engine: SecretaryEngine? = null
    private var ticker: ScheduledFuture<*>? = null
    private var playback: AudioPlayback? = null

    fun hubClient(context: Context): SecretaryHubClient? {
        val prefs = AppPreferences(context)
        val url = prefs.getAvanegarServerUrl()
        val key = prefs.getAvanegarDeviceKey()
        if (url.isEmpty() || !HubClient.isHubToken(key)) return null
        return SecretaryHubClient(url, key)
    }

    fun start(context: Context, route: AudioRoute, voice: String?, phone: String? = null) {
        if (_ui.value.running || _ui.value.starting) return
        val app = context.applicationContext
        _ui.value = Ui(starting = true, route = route)
        io.execute {
            val hub = hubClient(app)
            if (hub == null) { fail("اپ به هستهٔ همدبیر وصل نیست (نشانی و توکن دستگاه)"); return@execute }
            val session = try {
                hub.start("live-" + System.currentTimeMillis(), phone, voice)
            } catch (e: SecretaryHubClient.HubError) {
                fail(when (e.code) {
                    409 -> "منشی برای این شرکت خاموش است (پیشخوان مدیر ← تنظیمات منشی)"
                    503 -> "روی هسته کلید مدل زبانی تنظیم نشده"
                    else -> "هسته: ${e.message}"
                }); return@execute
            } catch (e: Exception) {
                fail("هسته در دسترس نیست: ${e.message}"); return@execute
            }
            val keys = session.speech
            if (keys == null) { fail("روی هسته کلید Soniox تنظیم نشده؛ منشی صوتی بدون آن کار نمی‌کند"); return@execute }
            loop.execute { wire(app, hub, session, keys, route) }
        }
    }

    private fun wire(app: Context, hub: SecretaryHubClient, session: SecretaryHubClient.Session,
                     keys: SecretaryHubClient.SpeechKeys, route: AudioRoute) {
        val out = AudioPlayback(app, route).also { playback = it }
        lateinit var e: SecretaryEngine
        val ears = SonioxEars(keys, AudioCapture(route),
            onPartial = { t -> loop.execute { e.onPartial(t) } },
            onFinal = { t -> loop.execute { e.onFinal(t) } },
            onError = { msg -> loop.execute { _ui.value = _ui.value.copy(error = msg); e.takeover() } })
        val brain = object : SecretaryEngine.Brain {
            override fun turn(text: String) = hub.turn(session.id, text)
            override fun takeover() = hub.takeover(session.id)
            override fun end(outcome: String?, talkSeconds: Int) = hub.end(session.id, outcome, talkSeconds)
        }
        e = SecretaryEngine(
            brain = brain, mouth = SonioxMouth(keys, out), ears = ears,
            config = SecretaryEngine.Config(transferText = session.transferText.ifBlank { "شما را به همکارم وصل می‌کنم." }),
            post = { loop.execute(it) }, background = { io.execute(it) }, clock = { System.currentTimeMillis() },
            onState = { s -> _ui.value = _ui.value.copy(state = s, running = !s.phase.finished, starting = false) },
        )
        engine = e
        _ui.value = _ui.value.copy(starting = false, running = true)
        e.start(session.say)
        ticker = loop.scheduleWithFixedDelay({ e.tick(); if (e.current.phase.finished) cleanupSoon() }, 1, 1, TimeUnit.SECONDS)
    }

    /** «من ادامه می‌دهم» */
    fun takeover() = loop.execute { engine?.takeover() }

    fun hangup() = loop.execute { engine?.hangup(); cleanupSoon() }

    private fun cleanupSoon() {
        ticker?.cancel(false)
        ticker = null
        // Let the last sentence (transfer / goodbye) finish before the speaker is released.
        loop.schedule({ playback?.close(); playback = null; engine = null }, 4, TimeUnit.SECONDS)
    }

    private fun fail(msg: String) {
        _ui.value = _ui.value.copy(starting = false, running = false, error = msg)
    }
}
