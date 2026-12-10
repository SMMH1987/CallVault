/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.content.Context
import android.media.AudioManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.HubClient
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.CountDownLatch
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
/** Pure rule behind [LiveSecretary.onCallEnded], unit-tested: an existing engine is always told the call ended,
 *  whatever the panel shows (A56 call 10 Dec 10:18: the panel said "not running" and the engine talked on). */
internal fun endReachesEngine(panelRunning: Boolean, hasEngine: Boolean): Boolean = panelRunning || hasEngine

internal object LiveSecretary {

    data class Ui(
        val running: Boolean = false,
        val starting: Boolean = false,
        val route: AudioRoute = AudioRoute.SPEAKER_TEST,
        val state: SecretaryEngine.State = SecretaryEngine.State(),
        val error: String? = null,
        /** In a carrier call: the phone's loudspeaker plays the caller and the secretary (monitor). */
        val speaker: Boolean = false,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()

    private val loop = Executors.newSingleThreadScheduledExecutor { Thread(it, "secretary-loop") }
    private val io = Executors.newCachedThreadPool { Thread(it, "secretary-io") }
    private var engine: SecretaryEngine? = null
    private var ticker: ScheduledFuture<*>? = null
    private var playback: AudioPlayback? = null
    private var mouthNow: SonioxMouth? = null
    private var appContext: Context? = null
    /** Opened by the phone going off-hook after an auto-answer; the audio waits for it. */
    @Volatile private var lineUp: CountDownLatch? = null
    @Volatile private var aborted = false
    /** The microphone mute state we found, restored when the secretary lets go of the call. */
    private var micWasMuted: Boolean? = null
    /** The caller's number for this conversation (null when hidden): decides whether we can promise a call back. */
    private var callerPhone: String? = null

    fun hubClient(context: Context): SecretaryHubClient? {
        val prefs = AppPreferences(context)
        val url = prefs.getAvanegarServerUrl()
        val key = prefs.getAvanegarDeviceKey()
        if (url.isEmpty() || !HubClient.isHubToken(key)) return null
        return SecretaryHubClient(url, key)
    }

    /**
     * Starts a conversation. For an auto-answered call pass [answer]: it is called only once the hub
     * session is ready and the in-call audio host is reachable, so a phone that cannot run the
     * secretary keeps ringing for a person instead of picking up into silence (A56 test, 7 Dec 2026).
     * The audio then waits for [onLineUp].
     */
    fun start(context: Context, route: AudioRoute, voice: String?, phone: String? = null, answer: (() -> Unit)? = null) {
        if (_ui.value.running || _ui.value.starting) return
        val app = context.applicationContext
        appContext = app
        callerPhone = phone
        aborted = false
        if (answer == null) SecretaryTiming.reset()   // a started-by-hand conversation: fresh diagnostics
        lineUp = if (answer != null) CountDownLatch(1) else null
        _ui.value = Ui(starting = true, route = route, speaker = route.inCall && AppPreferences(app).isSecretaryListenOnSpeaker())
        io.execute {
            val hub = hubClient(app)
            if (hub == null) { fail("اپ به هستهٔ همدبیر وصل نیست (نشانی و توکن دستگاه)"); return@execute }
            if (route == AudioRoute.IN_CALL_DIRECT && !RecorderConnection.isConnected) {
                fail("سرویس ضبط پوسته (shell) وصل نیست؛ منشی بدون آن صدای تماس را نمی‌شنود"); return@execute
            }
            SecretaryTiming.stage("hub_session_request")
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
            SecretaryTiming.stage("hub_session_ready")
            SecretaryTiming.playbook(session.playbookVersion)
            SecretaryTiming.features(session.features.filterValues { it }.keys.sorted())
            val keys = session.speech
            if (keys == null) { fail("روی هسته کلید سرویس گفتار تنظیم نشده؛ منشی صوتی بدون آن کار نمی‌کند"); return@execute }
            // The panel over the call screen: get its permission now, while it still rings.
            if (route.inCall) SecretaryOverlay.ensurePermission(app)
            // The voice must be reachable before we pick up: otherwise keep ringing for a person.
            VoiceCache.init(app)
            val out = AudioPlayback(app, route)
            val voice = SonioxMouth(keys, out)
            voice.cacheFirst = session.features["audio_cache"] == true
            if (!voice.ready()) {
                voice.release()
                fail("سرویس گفتار در دسترس نبود؛ منشی جواب نداد و گوشی برای همکار زنگ می‌خورد"); return@execute
            }
            if (answer != null) {
                if (aborted) { fail("تماس پیش از پاسخ قطع شد"); return@execute }
                SecretaryTiming.stage("answer")
                answer()
                if (lineUp?.await(8, TimeUnit.SECONDS) != true || aborted) {
                    fail("خط وصل نشد"); return@execute
                }
                SecretaryTiming.stage("line_up")
            }
            loop.execute { wire(app, hub, session, keys, route, out, voice) }
        }
    }

    /** The phone went off-hook after our auto-answer. */
    fun onLineUp() { lineUp?.countDown() }

    /** The call ended (either side), possibly before the secretary even started. */
    fun onCallEnded() {
        aborted = true
        lineUp?.countDown()
        // Also when the panel already shows "not running" (e.g. after a speech error): the engine may still
        // be taking a message, and without this it kept speaking hold/filler lines for ~50 s after the caller
        // hung up (A56 call 10 Dec 10:18 Berlin).
        if (endReachesEngine(_ui.value.running, engine != null)) hangup()
    }

    private fun wire(app: Context, hub: SecretaryHubClient, session: SecretaryHubClient.Session,
                     keys: SecretaryHubClient.SpeechKeys, route: AudioRoute, out: AudioPlayback, voice: SonioxMouth) {
        playback = out
        mouthNow = voice
        if (route.inCall) {
            // The secretary owns the call now: the phone's own microphone must not carry the room
            // (and the staff's voice) to the caller until someone presses «من ادامه می‌دهم».
            // Same as Samsung's Bixby text call: "The caller will only hear an automated voice."
            muteMic(app, true)
            // Both sides always reach this phone: the caller through the call itself, the secretary
            // through a local copy. Earpiece by default (only the person holding it hears);
            // loudspeaker when chosen, and the last choice is kept for the next call.
            out.monitor = true
            out.loud = _ui.value.speaker
            SecretaryCallControls.show(app, _ui.value.speaker)
            SecretaryOverlay.show(app)
        }
        lateinit var e: SecretaryEngine
        val ears = SonioxEars(keys, AudioCapture(route),
            onPartial = { t -> loop.execute { e.onPartial(t) } },
            onFinal = { t -> loop.execute { e.onFinal(t) } },
            onError = { msg -> loop.execute { _ui.value = _ui.value.copy(error = msg); e.earsFailed(msg) } })
        ears.unsureBelow = (session.timers["unsure_below_pct"] ?: 0L).coerceIn(0L, 95L) / 100.0
        val brain = object : SecretaryEngine.Brain {
            override fun turnStream(text: String, onPart: (String) -> Unit): SecretaryEngine.Reply {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val unsure = ears.lastUnsure.filter { it in text }
                var firstPart = -1L
                return hub.turnStream(session.id, text, unsure) { part ->
                    if (firstPart < 0) firstPart = android.os.SystemClock.elapsedRealtime() - t0
                    onPart(part)
                }.also {
                    val total = android.os.SystemClock.elapsedRealtime() - t0
                    SecretaryTiming.hub(total)
                    SecretaryTiming.stream(firstPart, total)     // did sentences really come early? (blind round 1)
                    if (it.action == "transfer") SecretaryTiming.handover("the model asked for a colleague (staff called)")
                }
            }
            override fun turn(text: String): SecretaryEngine.Reply {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val unsure = ears.lastUnsure.filter { it in text }
                if (unsure.isNotEmpty()) AppLogger.i("CV:SecTiming", "stt unsure words: ${unsure.size}")
                return hub.turn(session.id, text, unsure).also {
                    SecretaryTiming.hub(android.os.SystemClock.elapsedRealtime() - t0)
                    if (it.action == "transfer") SecretaryTiming.handover("the model asked for a colleague (staff called)")
                }
            }
            override fun takeover() = hub.takeover(session.id)
            override fun staffMissed(say: String) {
                SecretaryTiming.handover("nobody answered the staff call: secretary takes a message")
                hub.staffMissed(session.id, say)
            }
            override fun end(outcome: String?, talkSeconds: Int) =
                hub.end(session.id, outcome, talkSeconds,
                    SecretaryTiming.snapshot().apply {
                        e.current.callbackReason?.let { put("callback_reason", it) }
                        appContext?.let { c -> runCatching { NetCheck.network(c) }.getOrNull()?.let { (k, id, vpn) -> put("net", SecretaryTiming.net(k, id, vpn)) } }
                    })
        }
        // Tell speech-to-text what the secretary is about to say (enable_agent_text_input).
        val mouth = object : SecretaryEngine.Mouth {
            override fun say(text: String, onDone: (String?) -> Unit) { ears.agentText(text); voice.say(text, onDone) }
            override fun stop() = voice.stop()
            override fun hold(on: Boolean) { if (route.inCall) HoldMusic.set(out, on) }
        }
        e = SecretaryEngine(
            brain = brain, mouth = mouth, ears = ears,
            config = SecretaryEngine.CallBack.fill(
                SecretaryEngine.Config.fromPlaybook(
                    session.transferText.ifBlank { session.texts["transfer"] ?: "شما را به همکارم وصل می‌کنم." },
                    session.texts, session.timers).copy(
                    streamReply = session.features["stream_reply"] == true,
                    bargeInIgnore = session.bargeInIgnore, fillers = session.fillers),
                inHours = inWorkHours(app), ringStaff = inWorkHours(app) || offHoursAlert(app) == "ring",
                phoneKnown = !callerPhone.isNullOrBlank(), texts = session.texts,
            ),
            post = { loop.execute(it) }, background = { io.execute(it) }, clock = { System.currentTimeMillis() },
            later = { ms, block -> loop.schedule(Runnable { block() }, ms, TimeUnit.MILLISECONDS) },
            onState = { s -> _ui.value = _ui.value.copy(state = s, running = !s.phase.finished, starting = false) },
            staff = object : SecretaryEngine.Staff {
                override fun ring(on: Boolean) {
                    if (!route.inCall) return
                    if (on) SecretaryTiming.stage("staff_called")
                    StaffAlarm.ring(app, on)
                }
                override fun endCall() { if (route.inCall) SecretaryOverlay.endCall(app) }
                override fun nudge() { if (route.inCall && offHoursAlert(app) == "buzz") StaffAlarm.nudge(app) }
            },
        )
        engine = e
        e.fixedPhrases(session.say).let { VoiceCache.fixed = it }
        lastKeys = keys
        lastRoute = route
        SecretaryTiming.stage("audio_wired")
        _ui.value = _ui.value.copy(starting = false, running = true)
        e.start(session.say)
        ticker = loop.scheduleWithFixedDelay({
            e.tick()
            runCatching { voice.keepFresh() }          // the next sentence never waits for a handshake
            if (e.current.phase.finished) cleanupSoon()
        }, 1, 1, TimeUnit.SECONDS)
    }

    /** «من ادامه می‌دهم» / «جواب می‌دهم»: the secretary says one sentence, then the microphone opens. Only this opens it. */
    fun takeover() = loop.execute {
        SecretaryTiming.handover(if (engine?.current?.phase == SecretaryEngine.Phase.CALLING_STAFF)
            "the employee answered the staff call" else "the employee pressed take over")
        engine?.takeover()
        // Free the microphone right after the hand-over sentence, not after the 4 s cleanup.
        loop.schedule(Runnable { appContext?.let { muteMic(it, false) } }, 2500, TimeUnit.MILLISECONDS)
    }

    /** Loudspeaker on or off during a carrier call: hear the caller and the secretary in the room. */
    fun setSpeaker(on: Boolean) = loop.execute {
        val app = appContext ?: return@execute
        _ui.value = _ui.value.copy(speaker = on)
        AppPreferences(app).setSecretaryListenOnSpeaker(on)   // remembered for the next call
        playback?.loud = on
        playback?.speakerphone(on)
        SecretaryCallControls.show(app, on)
    }

    /** «الان نمی‌توانم» on the ringing panel. */
    fun decline() = loop.execute {
        SecretaryTiming.handover("the employee declined the staff call: secretary takes a message")
        engine?.staffDeclined()
    }

    fun hangup() = loop.execute { engine?.hangup(); cleanupSoon() }

    /** Inside the company's working hours (hub phone_setup); unknown hours count as "inside". */
    private fun inWorkHours(app: Context): Boolean {
        val cfg = SecretaryAutoAnswer.config(AppPreferences(app).getSecretaryProfileCache()) ?: return true
        return cfg.inWorkHours()
    }

    /** Dashboard «اگر بیرون از ساعت کاری مشتری همکار خواست»: panel / buzz (default) / ring. */
    private fun offHoursAlert(app: Context): String =
        SecretaryAutoAnswer.config(AppPreferences(app).getSecretaryProfileCache())?.offHoursAlert ?: "buzz"

    @Volatile private var lastKeys: SecretaryHubClient.SpeechKeys? = null
    @Volatile private var lastRoute: AudioRoute = AudioRoute.SPEAKER_TEST

    /**
     * After the call: record the fixed sentences this phone has not saved yet (greeting, apology, message
     * taken…), silently, so the next time the voice service is unreachable they still play.
     */
    private fun saveFixedPhrasesLater() {
        val app = appContext ?: return
        val keys = lastKeys ?: return
        io.execute {
            SystemClockSleep(5_000)
            // Same route as the call, so the saved audio has the call's sample rate (part of the cache key).
            val mute = object : AudioPlayback(app, lastRoute) {
                override fun begin() {}
                override fun write(pcm: ByteArray) {}
                override fun drain(timeoutMs: Long) {}
                override fun stopNow() {}
                override fun close() {}
            }
            val m = SonioxMouth(keys, mute)
            for (t in VoiceCache.fixed) {
                if (VoiceCache.get(keys.voice, mute.sampleRate, t) != null) continue
                val latch = CountDownLatch(1)
                m.say(t) { latch.countDown() }
                latch.await(20, TimeUnit.SECONDS)
            }
            m.release()
        }
    }

    private fun SystemClockSleep(ms: Long) = android.os.SystemClock.sleep(ms)

    /**
     * After each secretary call (never during it: the test upload would compete with the caller's
     * voice): measure upload and round trips and send them to the hub, so a slow network shows on the
     * dashboard next to the call (A56 7 Dec 2026: one Wi-Fi uploaded 9-12 KB/s).
     */
    private fun checkInternetLater() {
        val app = appContext ?: return
        val url = lastKeys?.sttUrl
        io.execute {
            SystemClockSleep(8_000)
            runCatching {
                val hub = hubClient(app) ?: return@runCatching
                hub.netReport(NetCheck.run(app, hub, url).toJson("call"))
            }.onFailure { AppLogger.w("CV:SecTiming", "internet check failed: ${SecretaryTiming.scrub(it.message.orEmpty())}") }
        }
    }

    /** The button «سنجش اینترنت»: same check, shown on the phone and kept on the hub. */
    fun checkInternetNow(context: Context): NetCheck.Result {
        val app = context.applicationContext
        val hub = hubClient(app)
        val r = NetCheck.run(app, hub, lastKeys?.sttUrl)
        runCatching { hub?.netReport(r.toJson("manual")) }
        return r
    }

    private fun cleanupSoon() {
        ticker?.cancel(false)
        ticker = null
        // Let the last sentence (transfer / goodbye) finish before the speaker is released.
        loop.schedule(Runnable {
            appContext?.let { StaffAlarm.ring(it, false) }
            HoldMusic.stop()
            saveFixedPhrasesLater()
            checkInternetLater()
            mouthNow?.release(); mouthNow = null
            playback?.close(); playback = null; engine = null
            appContext?.let { muteMic(it, false); SecretaryCallControls.hide(it) }
            SecretaryOverlay.hide()
        }, 4, TimeUnit.SECONDS)
    }

    /**
     * What staff see on the panel and in the app: plain Persian, never a service name or a raw error
     * (Siax, 7 Dec 2026: no model or system details shown). The raw text stays in the log and diagnostics.
     */
    fun friendly(err: String?): String? = err?.let { if (it.any { c -> c in 'A'..'Z' || c in 'a'..'z' }) "ارتباط منشی با سرویس گفتار برقرار نشد؛ جزئیات در گزارش فنی ثبت شد" else it }

    private fun fail(msg: String) {
        AppLogger.w("CV:LiveSecretary", msg)
        _ui.value = _ui.value.copy(starting = false, running = false, error = msg)
    }

    /**
     * Mutes the phone's microphone for the call. AudioManager.setMicrophoneMute needs only
     * MODIFY_AUDIO_SETTINGS; Telecom itself mutes a carrier call through the same call. The state we
     * found is restored, so a call the user had muted stays muted.
     */
    @Synchronized
    private fun muteMic(app: Context, on: Boolean) {
        val am = app.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (on) {
                if (micWasMuted == null) micWasMuted = am.isMicrophoneMute
                am.isMicrophoneMute = true
            } else {
                val was = micWasMuted ?: return
                micWasMuted = null
                am.isMicrophoneMute = was
            }
        }.onFailure { AppLogger.w("CV:LiveSecretary", "microphone mute $on: ${it.message}") }
    }
}
