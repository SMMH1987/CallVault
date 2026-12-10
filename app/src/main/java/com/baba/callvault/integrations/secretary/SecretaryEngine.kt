/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

/**
 * The live secretary's conversation loop, pure Kotlin so it is unit-tested without a phone.
 *
 *   GREETING ─spoken─▶ LISTENING ─customer finished a sentence─▶ THINKING ─hub reply─▶ SPEAKING
 *        ▲                                                                              │
 *        └──────────────────────── action "continue" ◀───────────────────────────────────┘
 *   action "transfer" / hub, speech-to-text or text-to-speech failure ─▶ CALLING_STAFF
 *   CALLING_STAFF ─employee presses «جواب می‌دهم»─▶ TRANSFERRED     action "end" ─▶ ENDED
 *   CALLING_STAFF ─nobody within [Config.staffWaitMs]─▶ the secretary takes a message ─▶ ENDED "callback"
 *
 * Barge-in: when the customer starts talking while the secretary speaks, playback stops at once
 * and the secretary listens (same as Google Call Screen and most voice agents).
 *
 * Hand-over is a "warm transfer" (Vapi, Retell): the person must confirm before the caller is theirs.
 * The phone rings for the staff, the caller hears a hold sentence, the microphone stays muted, and if
 * nobody presses the button the secretary comes back and takes a message instead of leaving the
 * caller in silence (A56 test, 7 Dec 2026: the call stayed open and silent after a hand-over).
 *
 * Threading: every public method must be called on one serial thread ([post] runs work there);
 * slow work (the hub call) runs through [background] and comes back through [post].
 */
class SecretaryEngine(
    private val brain: Brain,
    private val mouth: Mouth,
    private val ears: Ears,
    private val config: Config,
    private val post: (() -> Unit) -> Unit,
    private val background: (() -> Unit) -> Unit,
    private val clock: () -> Long,
    private val onState: (State) -> Unit,
    private val staff: Staff = Staff.NONE,
    /** Run [block] after [ms] on the engine's thread; null = only the 1 s [tick] (tests and old callers). */
    private val later: ((ms: Long, block: () -> Unit) -> Unit)? = null,
) {
    enum class Phase { IDLE, GREETING, LISTENING, THINKING, SPEAKING, CALLING_STAFF, TRANSFERRED, ENDED;
        val finished get() = this == TRANSFERRED || this == ENDED
    }

    enum class Speaker { AGENT, CUSTOMER, EMPLOYEE }

    data class Line(val speaker: Speaker, val text: String)

    data class State(
        val phase: Phase = Phase.IDLE,
        val lines: List<Line> = emptyList(),
        val partial: String = "",
        val outcome: String? = null,
        val error: String? = null,
        /** The caller asked for a person (or the secretary could not go on): the panel offers «جواب می‌دهم» from now on. */
        val staffWanted: Boolean = false,
        /** Why a call back is needed: no_answer, declined, off_hours or speech_failed (for the staff alert). */
        val callbackReason: String? = null,
    )

    /**
     * [listenExtraMs]: wait this much longer after the caller's sentence before asking the hub, because the
     * secretary just asked for a number or an address (hub switch 'patient_listen'; PolyAI turn-taking).
     */
    data class Reply(val say: String, val action: String, val orderComplete: Boolean, val listenExtraMs: Long = 0,
                     /** From the stream: [say] is only what was not spoken yet (say_rest). */
                     val streamed: Boolean = false)

    /** The hub side: one call per customer sentence. */
    interface Brain {
        fun turn(text: String): Reply
        /** Switch 'stream_reply': sentences come to [onPart] as the model writes them; the result's say is the rest. */
        fun turnStream(text: String, onPart: (String) -> Unit): Reply = turn(text)
        fun takeover()
        /** Nobody answered the staff call: the hub re-opens the session for the message ([say] is what the phone said). */
        fun staffMissed(say: String) {}
        fun end(outcome: String?, talkSeconds: Int)
    }

    /** Text-to-speech into the call. [onDone] fires once playback finished or failed (error != null). */
    interface Mouth {
        fun say(text: String, onDone: (error: String?) -> Unit)
        fun stop()
        /** Soft hold music for the caller while the staff is called (Vapi plays hold audio the same way); free, no speech service. */
        fun hold(on: Boolean) {}
    }

    /** Speech-to-text from the customer side; results come back through [onPartial] / [onFinal]. */
    interface Ears {
        fun start()
        fun stop()
        /**
         * How far speech-to-text is behind the call, in ms (audio sent but not yet processed).
         * While it is behind, a quiet stretch may be text still on its way, not a silent caller.
         */
        fun behindMs(): Long = 0
    }

    /** The people side of the phone: a ring that calls the staff over, and hanging up the call. */
    interface Staff {
        fun ring(on: Boolean)
        fun endCall()
        /** One short, silent buzz: someone is wanted, but nobody is called over (outside working hours). */
        fun nudge() {}
        object NONE : Staff { override fun ring(on: Boolean) {}; override fun endCall() {} }
    }

    /**
     * Call-back promise wording, built on service research: thanks before apology (You et al. 2020,
     * Journal of Marketing), "I" rather than "we" (Packard et al. 2018), a concrete promise rather than
     * "soon" (Packard & Berger 2021; Maister 1985: uncertain waits feel longer), and "no need to call
     * again" so the caller has nothing left to do. The time is only what the company can keep.
     */
    object CallBack {
        /** Until Siax picks a guaranteed time: no clock promise inside working hours. */
        const val IN_HOURS = "در اولین فرصت"
        const val OFF_HOURS = "اول وقت روز کاری بعد"
        private const val OFF_NO_STAFF = "ممنون که تماس گرفتید. همکارانم الان سر کار نیستند، ولی من پیامتان را می‌گیرم. اسم و کارتان را بگویید تا {when} با شما تماس بگیرند."
        private const val OFF_NO_STAFF_HIDDEN = "ممنون که تماس گرفتید. همکارانم الان سر کار نیستند و شماره‌تان برای من نمایش داده نمی‌شود. اسم و شماره‌تان را بگویید تا {when} با شما تماس بگیرند."
        private const val NO_STAFF_HIDDEN = "ممنون که پشت خط ماندید. همکارم الان نمی‌تواند پای تلفن بیاید و شماره‌تان برای من نمایش داده نمی‌شود. اسم و شماره‌تان را بگویید تا {when} با شما تماس بگیرد."
        private const val OFF_TAKEN = "پیامتان را ثبت کردم و همکارانم {when} با شما تماس می‌گیرند. لازم نیست دوباره زنگ بزنید. خدانگهدار."
        private const val OFF_SORRY = "ممنون که تماس گرفتید. همکارانم الان سر کار نیستند. شماره‌تان را برایشان ثبت کردم و {when} با شما تماس می‌گیرند. لازم نیست دوباره زنگ بزنید. خدانگهدار."
        private const val SORRY_HIDDEN = "ممنون که پشت خط ماندید. همکارم الان نمی‌تواند پای تلفن بیاید و شماره‌تان برای من نمایش داده نمی‌شود؛ لطفاً {when} دوباره تماس بگیرید. خدانگهدار."

        /**
         * [inHours] picks the promised time; [ringStaff] whether the caller waited for a colleague
         * («ممنون که پشت خط ماندید») or nobody was rung at all (off hours); [phoneKnown] whether we may
         * say «شماره‌تان را ثبت کردم» or must ask for the number.
         */
        fun fill(c: Config, inHours: Boolean, ringStaff: Boolean, phoneKnown: Boolean,
                 texts: Map<String, String> = emptyMap()): Config {
            /** The hub's playbook sentence for [key] (in the company's tone), else the built-in one. */
            fun t(key: String, fallback: String) = texts[key]?.takeIf { it.isNotBlank() } ?: fallback
            val w = if (inHours) t("when_in_hours", IN_HOURS) else t("when_off_hours", OFF_HOURS)
            val waited = ringStaff
            val noStaff = when {
                waited && phoneKnown -> c.noStaffText
                waited -> t("no_staff_hidden", NO_STAFF_HIDDEN)
                phoneKnown -> t("off_no_staff", OFF_NO_STAFF)
                else -> t("off_no_staff_hidden", OFF_NO_STAFF_HIDDEN)
            }
            val taken = if (waited) c.messageTakenText else t("off_taken", OFF_TAKEN)
            val sorry = when {
                !phoneKnown -> t("sorry_hidden", SORRY_HIDDEN)
                waited -> c.sorryText
                else -> t("off_sorry", OFF_SORRY)
            }
            fun f(t: String) = t.replace("{when}", w)
            return c.copy(staffOnSite = ringStaff, noStaffText = f(noStaff), messageTakenText = f(taken), sorryText = f(sorry))
        }
    }

    data class Config(
        val transferText: String,
        val repromptText: String = "ببخشید، صدایتان را نشنیدم. می‌شنوید؟",
        val holdText: String = "لطفاً چند لحظه پشت خط بمانید؛ همکارم را صدا می‌زنم.",
        val holdAgainText: String = "هنوز همکارم را صدا می‌زنم؛ ممنون از صبرتان.",
        val staffHereText: String = "همکارم پشت خط است، بفرمایید.",
        val noStaffText: String = "ممنون که پشت خط ماندید. همکارم الان نمی‌تواند پای تلفن بیاید. اسم و پیامتان را بگویید تا برایش ثبت کنم؛ {when} با شما تماس می‌گیرد.",
        val messageTakenText: String = "پیامتان را برایش ثبت کردم و {when} با شما تماس می‌گیرد. لازم نیست دوباره زنگ بزنید. خدانگهدار.",
        val sorryText: String = "ممنون که پشت خط ماندید. همکارم الان نمی‌تواند پای تلفن بیاید و نمی‌خواهم بیشتر معطل شوید. شماره‌تان را برایش ثبت کردم و {when} با شما تماس می‌گیرد. لازم نیست دوباره زنگ بزنید. خدانگهدار.",
        val noInputText: String = "صدایی نمی‌شنوم. همکارم با شما تماس می‌گیرد. خدانگهدار.",
        /** How long the phone rings for the staff before the secretary comes back (Retell's human-detection timeout is 30 s). */
        val staffWaitMs: Long = 20_000,
        /** Between hold music, one reassuring sentence this often (once within the default wait). */
        val holdRepeatMs: Long = 12_000,
        /** Inside working hours someone may come; outside them the phone does not ring, the secretary takes a message at once (NextPhone "outside transfer hours"). */
        val staffOnSite: Boolean = true,
        /** Characters of live (non-final) speech that count as barge-in; 1-2 is often noise. */
        val bargeInChars: Int = 3,
        val silenceMs: Long = 12_000,
        val maxReprompts: Int = 1,
        /** Switch 'filler' (off = 0): no hub answer after this long, say [fillerText] once (PolyAI filler phrases). */
        val fillerAfterMs: Long = 0,
        val fillerText: String = "",
        /** Several short fillers: ONE per gap, in turn across the call (blind round 1: «آهان» and «بله» together sounded wrong). */
        val fillers: List<String> = emptyList(),
        /** Switch 'backchannel' (off by default): a short «اوهوم» once while the caller talks long (Retell backchannel). */
        val backchannel: Boolean = false,
        val backchannelText: String = "",
        /** Switch 'stream_reply': speak each sentence of the answer as soon as the hub has it. */
        val streamReply: Boolean = false,
        /** Switch 'smart_barge_in' (0 = off, [bargeInChars] decides): stop only after this many real words. */
        val bargeInMinWords: Int = 0,
        /** Words that never count as a barge-in («آره», «بله»…), from the playbook. */
        val bargeInIgnore: Set<String> = emptySet(),
        /** Switch 'smart_barge_in' (0 = off): stopped, then silence this long without a sentence = say the rest again. */
        val falseInterruptResumeMs: Long = 0,
    ) {
        companion object {
            /**
             * The call's sentences and timings from the hub's secretary playbook (one file for all the
             * secretary's logic, in the company's tone; Siax 8 Dec 2026). Anything missing keeps the
             * built-in value, so an older hub still works.
             */
            fun fromPlaybook(transferText: String, texts: Map<String, String>, timers: Map<String, Long>): Config {
                val d = Config(transferText = transferText)
                fun t(key: String, fallback: String) = texts[key]?.takeIf { it.isNotBlank() } ?: fallback
                fun ms(key: String, fallback: Long) = timers[key]?.takeIf { it > 0 } ?: fallback
                return d.copy(
                    repromptText = t("reprompt", d.repromptText), holdText = t("hold", d.holdText),
                    holdAgainText = t("hold_again", d.holdAgainText), staffHereText = t("staff_here", d.staffHereText),
                    noStaffText = t("no_staff", d.noStaffText), messageTakenText = t("message_taken", d.messageTakenText),
                    sorryText = t("sorry", d.sorryText), noInputText = t("no_input", d.noInputText),
                    staffWaitMs = ms("staff_wait_ms", d.staffWaitMs), holdRepeatMs = ms("hold_repeat_ms", d.holdRepeatMs),
                    silenceMs = ms("silence_ms", d.silenceMs),
                    bargeInChars = ms("barge_in_chars", d.bargeInChars.toLong()).toInt(),
                    maxReprompts = timers["max_reprompts"]?.toInt()?.takeIf { it >= 0 } ?: d.maxReprompts,
                    fillerAfterMs = timers["filler_after_ms"]?.takeIf { it > 0 } ?: 0L,
                    fillerText = t("filler", ""),
                    backchannel = timers["backchannel"] == 1L,
                    backchannelText = t("backchannel", ""),
                    bargeInMinWords = timers["barge_in_min_words"]?.toInt()?.takeIf { it > 0 } ?: 0,
                    falseInterruptResumeMs = timers["false_interrupt_resume_ms"]?.takeIf { it > 0 } ?: 0L,
                )
            }
        }
    }

    private var state = State()
    private var pending = StringBuilder()
    private var nextAction = "continue"
    private var nextOrderComplete = false
    private var lastHeardAt = 0L
    private var startedAt = 0L
    private var reprompts = 0
    private var finished = false
    /** Each utterance gets a number, so a late "done" from a stopped utterance is ignored. */
    private var utterance = 0
    private var callingSince = 0L
    private var lastHoldAt = 0L
    /** Speech-to-text / text-to-speech still work; decides what the secretary can do after a failed hand-over. */
    private var earsOk = true
    private var mouthOk = true
    /** Nobody answered the hand-over: the secretary now only takes a message, it never transfers again. */
    private var messageMode = false
    /** Filler: when the current question went to the hub, and whether «یه لحظه…» was already said for it. */
    private var askedAt = 0L
    private var askNo = 0
    private var fillerTurn = 0
    // stream_reply: the answer's utterance id once its first sentence came (-1 = waiting), its queue, its end
    private var streamId = -1
    private val streamQueue = ArrayDeque<String>()
    private var streamPlaying = false
    private var streamFinal = false
    // smart_barge_in: what was cut off, so a false interruption can say it again
    private var speakingText = ""
    private var cutText = ""
    private var cutPhase = Phase.SPEAKING
    private var cutAt = 0L
    private var lastFinalAt = Long.MIN_VALUE
    private var resumeToken = 0
    private var fillerSaid = false
    private var fillerPlaying = false
    /** Patient listening: extra wait for the next answer, and a token so only the latest wait releases it. */
    private var listenExtraMs = 0L
    private var holdToken = 0
    /** Backchannel: when the current partial sentence started, and whether one «اوهوم» was said for it. */
    private var partialSince = NO_TIME
    private var backchannelSaid = false

    val current: State get() = state

    /** Sentences that are the same in every call: worth saving as audio for when the voice service fails. */
    fun fixedPhrases(greeting: String): Set<String> = setOf(greeting, config.transferText, config.repromptText,
        config.holdText, config.holdAgainText, config.staffHereText, config.noStaffText, config.messageTakenText,
        config.sorryText, config.noInputText, config.fillerText, config.backchannelText).plus(config.fillers).filter { it.isNotBlank() }.toSet()

    fun start(greeting: String) {
        if (state.phase != Phase.IDLE) return
        startedAt = clock()
        lastHeardAt = startedAt
        ears.start()
        speak(greeting, Phase.GREETING)
    }

    fun onPartial(text: String) {
        if (state.phase.finished) return
        val t = text.trim()
        if (t.isNotEmpty()) lastHeardAt = clock()
        if (t.isEmpty()) partialSince = NO_TIME else if (partialSince == NO_TIME) partialSince = clock()
        if (state.phase == Phase.CALLING_STAFF) { update(state.copy(partial = t)); return }
        // still talking while we hold for a number or an address: keep holding
        if (state.phase == Phase.LISTENING && pending.isNotEmpty() && t.isNotEmpty()) holdFor(listenExtraMs)
        maybeBackchannel(t)
        val barge = if (config.bargeInMinWords > 0) realWords(t) >= config.bargeInMinWords else t.length >= config.bargeInChars
        if ((state.phase == Phase.SPEAKING || state.phase == Phase.GREETING) && barge) {
            SecretaryTiming.count("barge_ins")
            cutText = (listOf(speakingText) + streamQueue).filter { it.isNotBlank() }.joinToString(" ")
            cutPhase = state.phase; cutAt = clock()
            streamQueue.clear(); streamPlaying = false
            utterance++
            mouth.stop()
            if (config.falseInterruptResumeMs > 0 && cutText.isNotBlank()) {
                val token = ++resumeToken
                later?.invoke(config.falseInterruptResumeMs) { maybeResume(token) }
            }
            update(state.copy(phase = Phase.LISTENING, partial = t))
            return
        }
        update(state.copy(partial = t))
    }

    fun onFinal(text: String) {
        val t = text.trim()
        if (t.isEmpty() || state.phase.finished || state.phase == Phase.IDLE) return
        lastHeardAt = clock(); lastFinalAt = lastHeardAt
        reprompts = 0
        partialSince = NO_TIME; backchannelSaid = false
        update(state.copy(lines = state.lines + Line(Speaker.CUSTOMER, t), partial = ""))
        when (state.phase) {
            Phase.THINKING, Phase.CALLING_STAFF -> { if (pending.isNotEmpty()) pending.append(' '); pending.append(t) }
            Phase.SPEAKING, Phase.GREETING -> { utterance++; mouth.stop(); ask(t) }
            else -> if (listenExtraMs > 0 && later != null) {
                // Patient: a number or an address often comes in pieces («۰۹۱۲… ۳۴۵…»); wait a little for the rest.
                if (pending.isNotEmpty()) pending.append(' ')
                pending.append(t)
                holdFor(listenExtraMs)
            } else ask(t)
        }
    }

    /** The employee pressed «من ادامه می‌دهم» / «جواب می‌دهم»: one sentence from the secretary, then the call is theirs. */
    fun takeover(note: String? = null) {
        if (state.phase.finished || state.phase == Phase.IDLE) return
        val line = if (state.phase == Phase.CALLING_STAFF) config.staffHereText else config.transferText
        staff.ring(false)
        mouth.hold(false)
        utterance++
        mouth.stop()
        ears.stop()
        val lines = state.lines + Line(Speaker.AGENT, line) +
            listOfNotNull(note?.takeIf { it.isNotBlank() }?.let { Line(Speaker.EMPLOYEE, it) })
        update(state.copy(phase = Phase.TRANSFERRED, lines = lines, partial = ""))
        background { runCatching { brain.takeover() } }
        if (mouthOk) mouth.say(line) { }
        finish("transferred")
    }

    /** The call ended on the phone (either side hung up). */
    fun hangup() {
        if (state.phase == Phase.IDLE) return
        utterance++
        mouth.stop()
        ears.stop()
        val waiting = state.phase == Phase.CALLING_STAFF || messageMode
        if (!state.phase.finished) update(state.copy(phase = Phase.ENDED, partial = ""))
        finish(state.outcome ?: if (waiting) "callback" else "hangup")
    }

    /** The employee pressed «الان نمی‌توانم» on the ringing panel: the secretary takes a message now. */
    fun staffDeclined() {
        if (state.phase != Phase.CALLING_STAFF) return
        staff.ring(false)
        update(state.copy(callbackReason = "declined"))
        staffMissed()
    }

    /** Speech-to-text stopped working: nobody hears the caller any more, so the staff is called. */
    fun earsFailed(error: String) {
        if (state.phase.finished || state.phase == Phase.IDLE) return
        earsOk = false
        ears.stop()
        update(state.copy(error = error))
        if (state.phase == Phase.CALLING_STAFF) return
        utterance++
        mouth.stop()
        callStaff(sayHold = true)
    }

    private fun holdFor(ms: Long) {
        val token = ++holdToken
        later?.invoke(ms) { releaseHold(token) }
    }

    private fun releaseHold(token: Int) {
        if (token != holdToken || state.phase != Phase.LISTENING || pending.isEmpty()) return
        val t = pending.toString(); pending = StringBuilder()
        ask(t)
    }

    private fun maybeFiller(no: Int) {
        if (no != askNo || state.phase != Phase.THINKING || fillerSaid || !mouthOk) return
        val line = if (config.fillers.isNotEmpty()) config.fillers[fillerTurn % config.fillers.size] else config.fillerText
        if (config.fillerAfterMs <= 0 || line.isBlank() || clock() - askedAt < config.fillerAfterMs) return
        fillerSaid = true
        fillerTurn++
        fillerPlaying = true
        val id = ++utterance
        update(state.copy(lines = state.lines + Line(Speaker.AGENT, line)))
        mouth.say(line) { post { if (id == utterance) fillerPlaying = false } }
    }

    private fun maybeBackchannel(t: String) {
        if (!config.backchannel || config.backchannelText.isBlank() || backchannelSaid || !mouthOk) return
        if (state.phase != Phase.LISTENING || t.length < BACKCHANNEL_CHARS || partialSince == NO_TIME) return
        if (clock() - partialSince < BACKCHANNEL_AFTER_MS) return
        backchannelSaid = true
        mouth.say(config.backchannelText) { }
    }

    /** Called about once a second: re-prompts after silence, then gives up; rings the staff, then takes a message. */
    fun tick() {
        if (finished || state.phase.finished) return            // never speak after the call is over
        if (state.phase == Phase.THINKING) { maybeFiller(askNo); return }
        if (state.phase == Phase.CALLING_STAFF) {
            val now = clock()
            if (now - callingSince >= config.staffWaitMs) { staff.ring(false); update(state.copy(callbackReason = "no_answer")); staffMissed() }
            else if (mouthOk && now - lastHoldAt >= config.holdRepeatMs) { lastHoldAt = now; sayOnly(config.holdAgainText, thenHold = true) }
            return
        }
        if (state.phase != Phase.LISTENING) return
        // A lagging speech-to-text is not a silent caller (A56 calls 7 Dec 20:43/20:44: text came 12 s+
        // late on a slow uplink and the secretary asked again over the caller's answer).
        if (clock() - lastHeardAt < config.silenceMs + ears.behindMs()) return
        lastHeardAt = clock()
        if (reprompts < config.maxReprompts) {
            reprompts++
            nextAction = "continue"
            speak(config.repromptText, Phase.SPEAKING)
        } else {
            nextAction = "end"
            nextOrderComplete = false
            finishAfterSpeaking = if (messageMode) "callback" else "no_input"
            speak(config.noInputText, Phase.SPEAKING)
        }
    }

    private var finishAfterSpeaking: String? = null

    private fun ask(text: String) {
        listenExtraMs = 0
        askedAt = clock(); fillerSaid = false
        val no = ++askNo
        if (config.fillerAfterMs > 0) later?.invoke(config.fillerAfterMs) { maybeFiller(no) }
        update(state.copy(phase = Phase.THINKING))
        streamId = -1; streamQueue.clear(); streamPlaying = false; streamFinal = false
        background {
            val reply = runCatching {
                if (config.streamReply) brain.turnStream(text) { part -> post { onSayPart(no, part) } } else brain.turn(text)
            }
            post { onReply(reply) }
        }
    }

    /** stream_reply: one finished sentence of the answer, spoken at once (queued behind the one playing). */
    private fun onSayPart(no: Int, part: String) {
        if (no != askNo || state.phase.finished) return
        if (streamId < 0) {
            if (state.phase != Phase.THINKING) return
            if (fillerPlaying) { fillerPlaying = false; utterance++; mouth.stop() }   // the answer is here: no filler
            mouth.hold(false)
            streamId = ++utterance
            update(state.copy(phase = Phase.SPEAKING))
        } else if (streamId != utterance) return                // the caller cut in: the rest is not said
        update(state.copy(lines = state.lines + Line(Speaker.AGENT, part)))
        streamQueue.addLast(part)
        pump()
    }

    private fun pump() {
        if (streamPlaying || streamQueue.isEmpty()) return
        val id = streamId
        val t = streamQueue.removeFirst()
        streamPlaying = true; speakingText = t
        mouth.say(t) { error -> post { partDone(id, error) } }
    }

    private fun partDone(id: Int, error: String?) {
        if (id != utterance) return
        streamPlaying = false
        if (error != null) { spoken(id, error); return }
        if (streamQueue.isNotEmpty()) pump() else if (streamFinal) spoken(id, null)
    }

    private fun onReply(result: Result<Reply>) {
        if (streamId >= 0) { onStreamEnd(result); return }
        if (state.phase != Phase.THINKING) return            // taken over or hung up meanwhile
        // the real answer never plays over «یه لحظه…»: the filler stops first
        if (fillerPlaying) { fillerPlaying = false; utterance++; mouth.stop() }
        val err = result.exceptionOrNull()?.message
        if (err != null) update(state.copy(error = err))
        val ok = result.getOrNull()?.takeIf { it.say.isNotBlank() && it.action in ACTIONS }
        if (messageMode && (ok == null || ok.action == "transfer")) {
            // The staff already did not come: close with the message taken instead of a second hand-over.
            nextAction = "end"; finishAfterSpeaking = "callback"
            speak(config.messageTakenText, Phase.SPEAKING)
            return
        }
        if (ok == null) { callStaff(sayHold = true); return }     // hub or model failed: a person, never a guess
        val r = ok
        if (messageMode && r.action == "end" && !r.orderComplete) finishAfterSpeaking = "callback"
        nextAction = r.action
        nextOrderComplete = r.orderComplete
        listenExtraMs = r.listenExtraMs.coerceIn(0, MAX_LISTEN_EXTRA_MS)
        speak(r.say, Phase.SPEAKING)
    }

    /** The stream's final line, after some sentences were already said. */
    private fun onStreamEnd(result: Result<Reply>) {
        if (streamId != utterance || state.phase != Phase.SPEAKING) return   // cut in or ended meanwhile
        val r = result.getOrNull()
        if (r == null || r.action !in ACTIONS) {
            update(state.copy(error = result.exceptionOrNull()?.message ?: "bad answer"))
            nextAction = "transfer"                          // part said, then the hub failed: a person, never a guess
        } else {
            if (messageMode && r.action == "end" && !r.orderComplete) finishAfterSpeaking = "callback"
            nextAction = if (messageMode && r.action == "transfer") "end".also { finishAfterSpeaking = "callback" } else r.action
            nextOrderComplete = r.orderComplete
            listenExtraMs = r.listenExtraMs.coerceIn(0, MAX_LISTEN_EXTRA_MS)
            if (r.say.isNotBlank()) { update(state.copy(lines = state.lines + Line(Speaker.AGENT, r.say))); streamQueue.addLast(r.say) }
        }
        streamFinal = true
        if (!streamPlaying && streamQueue.isEmpty()) spoken(streamId, null) else pump()
    }

    /** smart_barge_in: the caller cut in and then said nothing: say the cut-off sentence again. */
    private fun maybeResume(token: Int) {
        if (token != resumeToken || state.phase != Phase.LISTENING || pending.isNotEmpty()) return
        if (lastFinalAt >= cutAt || state.partial.isNotBlank() || cutText.isBlank()) return
        SecretaryTiming.count("false_interrupts"); SecretaryTiming.count("resumes")
        speak(cutText, if (cutPhase == Phase.GREETING) Phase.GREETING else Phase.SPEAKING)
    }

    private fun realWords(t: String): Int =
        t.split(Regex("[\\s،,.!?؟]+")).count { it.isNotBlank() && it !in config.bargeInIgnore }

    private fun speak(text: String, phase: Phase) {
        mouth.hold(false)
        speakingText = text
        val id = ++utterance
        update(state.copy(phase = phase, lines = state.lines + Line(Speaker.AGENT, text)))
        mouth.say(text) { error -> post { spoken(id, error) } }
    }

    private fun spoken(id: Int, error: String?) {
        if (id != utterance || state.phase.finished) return
        lastHeardAt = clock()
        if (error != null) {                                   // text-to-speech failed: call a person
            mouthOk = false
            update(state.copy(error = error))
            callStaff(sayHold = false)
            return
        }
        if (state.phase == Phase.GREETING) { update(state.copy(phase = Phase.LISTENING)); return }
        when (nextAction) {
            "transfer" -> callStaff(sayHold = false)          // the model already said it is calling a colleague
            "end" -> {
                ears.stop()
                update(state.copy(phase = Phase.ENDED))
                finish(finishAfterSpeaking ?: if (nextOrderComplete) "order" else "info")
                staff.endCall()                                // goodbye said: the line does not stay open and silent
            }
            else -> {
                update(state.copy(phase = Phase.LISTENING))
                if (pending.isNotEmpty()) { val t = pending.toString(); pending = StringBuilder(); ask(t) }
            }
        }
    }

    /** Warm hand-over: ring the staff, keep the caller company, never open the line by itself. */
    private fun callStaff(sayHold: Boolean) {
        if (state.phase.finished || state.phase == Phase.CALLING_STAFF) return
        if (messageMode) {                                     // nobody came the first time: do not ring again
            if (mouthOk) { nextAction = "end"; finishAfterSpeaking = "callback"; speak(config.messageTakenText, Phase.SPEAKING) }
            else { update(state.copy(phase = Phase.ENDED)); finish("callback"); staff.endCall() }
            return
        }
        if (!config.staffOnSite) {
            // Outside working hours: no alarm and no hand-over; the secretary takes the message while the
            // panel quietly offers «جواب می‌دهم» to anyone who happens to be there (like Google Take a Message).
            update(state.copy(staffWanted = true, callbackReason = "off_hours"))
            staff.nudge()
            staffMissed(); return
        }
        callingSince = clock(); lastHoldAt = callingSince
        update(state.copy(phase = Phase.CALLING_STAFF, partial = "", staffWanted = true))
        staff.ring(true)
        if (sayHold && mouthOk) sayOnly(config.holdText, thenHold = true) else if (mouthOk) mouth.hold(true)
    }

    /** Nobody pressed the button in time. */
    private fun staffMissed() {
        messageMode = true
        if (!mouthOk || !earsOk) update(state.copy(callbackReason = "speech_failed"))
        when {
            !mouthOk -> { ears.stop(); update(state.copy(phase = Phase.ENDED)); finish("callback"); staff.endCall() }
            !earsOk -> { nextAction = "end"; finishAfterSpeaking = "callback"; speak(config.sorryText, Phase.SPEAKING) }
            else -> {
                background { runCatching { brain.staffMissed(config.noStaffText) } }
                nextAction = "continue"; speak(config.noStaffText, Phase.SPEAKING)
            }
        }
    }

    /** A sentence that does not move the conversation on (hold messages). */
    private fun sayOnly(text: String, thenHold: Boolean) {
        val id = ++utterance
        mouth.hold(false)
        update(state.copy(lines = state.lines + Line(Speaker.AGENT, text)))
        mouth.say(text) { error -> post {
            if (id != utterance) return@post
            if (error != null) mouthOk = false
            else if (thenHold && state.phase == Phase.CALLING_STAFF) mouth.hold(true)
        } }
    }

    private fun finish(outcome: String) {
        if (finished) return
        finished = true
        staff.ring(false)
        mouth.hold(false)
        update(state.copy(outcome = outcome))
        val seconds = ((clock() - startedAt) / 1000).toInt().coerceAtLeast(0)
        background { runCatching { brain.end(outcome, seconds) } }
    }

    private fun update(s: State) { state = s; onState(s) }

    companion object {
        val ACTIONS = setOf("continue", "transfer", "end")
        /** Never wait more than this for the rest of a number, whatever the hub says. */
        const val MAX_LISTEN_EXTRA_MS = 3_000L
        /** Backchannel only for a long turn: this many characters of live text, talking for this long. */
        const val BACKCHANNEL_CHARS = 60
        const val BACKCHANNEL_AFTER_MS = 4_000L
        /** "No time yet" (a clock may start at 0, so 0 cannot mean none). */
        private const val NO_TIME = Long.MIN_VALUE
    }
}
