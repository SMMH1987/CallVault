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
 *   action "transfer" / the employee's take-over button ─▶ TRANSFERRED     action "end" ─▶ ENDED
 *
 * Barge-in: when the customer starts talking while the secretary speaks, playback stops at once
 * and the secretary listens (same as Google Call Screen and most voice agents). Any failure of the
 * hub, the model or the speech service hands the call to a person; the secretary never guesses.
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
) {
    enum class Phase { IDLE, GREETING, LISTENING, THINKING, SPEAKING, TRANSFERRED, ENDED;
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
    )

    data class Reply(val say: String, val action: String, val orderComplete: Boolean)

    /** The hub side: one call per customer sentence. */
    interface Brain {
        fun turn(text: String): Reply
        fun takeover()
        fun end(outcome: String?, talkSeconds: Int)
    }

    /** Text-to-speech into the call. [onDone] fires once playback finished or failed (error != null). */
    interface Mouth {
        fun say(text: String, onDone: (error: String?) -> Unit)
        fun stop()
    }

    /** Speech-to-text from the customer side; results come back through [onPartial] / [onFinal]. */
    interface Ears {
        fun start()
        fun stop()
    }

    data class Config(
        val transferText: String,
        val repromptText: String = "ببخشید، صدایتان را نشنیدم. می‌شنوید؟",
        /** Characters of live (non-final) speech that count as barge-in; 1-2 is often noise. */
        val bargeInChars: Int = 3,
        val silenceMs: Long = 12_000,
        val maxReprompts: Int = 1,
    )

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

    val current: State get() = state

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
        if ((state.phase == Phase.SPEAKING || state.phase == Phase.GREETING) && t.length >= config.bargeInChars) {
            utterance++
            mouth.stop()
            update(state.copy(phase = Phase.LISTENING, partial = t))
            return
        }
        update(state.copy(partial = t))
    }

    fun onFinal(text: String) {
        val t = text.trim()
        if (t.isEmpty() || state.phase.finished || state.phase == Phase.IDLE) return
        lastHeardAt = clock()
        reprompts = 0
        update(state.copy(lines = state.lines + Line(Speaker.CUSTOMER, t), partial = ""))
        when (state.phase) {
            Phase.THINKING -> { if (pending.isNotEmpty()) pending.append(' '); pending.append(t) }
            Phase.SPEAKING, Phase.GREETING -> { utterance++; mouth.stop(); ask(t) }
            else -> ask(t)
        }
    }

    /** The employee pressed «من ادامه می‌دهم»: one sentence from the secretary, then the call is theirs. */
    fun takeover(note: String? = null) {
        if (state.phase.finished || state.phase == Phase.IDLE) return
        utterance++
        mouth.stop()
        ears.stop()
        val lines = state.lines + Line(Speaker.AGENT, config.transferText) +
            listOfNotNull(note?.takeIf { it.isNotBlank() }?.let { Line(Speaker.EMPLOYEE, it) })
        update(state.copy(phase = Phase.TRANSFERRED, lines = lines, partial = ""))
        background { runCatching { brain.takeover() } }
        mouth.say(config.transferText) { }
        finish("transferred")
    }

    /** The call ended on the phone (either side hung up). */
    fun hangup() {
        if (state.phase == Phase.IDLE) return
        utterance++
        mouth.stop()
        ears.stop()
        if (!state.phase.finished) update(state.copy(phase = Phase.ENDED, partial = ""))
        finish(state.outcome ?: "hangup")
    }

    /** Called about once a second: re-prompts after silence, then gives up. */
    fun tick() {
        if (state.phase != Phase.LISTENING) return
        if (clock() - lastHeardAt < config.silenceMs) return
        lastHeardAt = clock()
        if (reprompts < config.maxReprompts) {
            reprompts++
            nextAction = "continue"
            speak(config.repromptText, Phase.SPEAKING)
        } else {
            nextAction = "end"
            nextOrderComplete = false
            finishAfterSpeaking = "no_input"
            speak(config.transferText, Phase.SPEAKING)
        }
    }

    private var finishAfterSpeaking: String? = null

    private fun ask(text: String) {
        update(state.copy(phase = Phase.THINKING))
        background {
            val reply = runCatching { brain.turn(text) }
            post { onReply(reply) }
        }
    }

    private fun onReply(result: Result<Reply>) {
        if (state.phase != Phase.THINKING) return            // taken over or hung up meanwhile
        val r = result.getOrNull()?.takeIf { it.say.isNotBlank() && it.action in ACTIONS }
            ?: Reply(config.transferText, "transfer", false)
        val err = result.exceptionOrNull()?.message
        if (err != null) update(state.copy(error = err))
        nextAction = r.action
        nextOrderComplete = r.orderComplete
        speak(r.say, Phase.SPEAKING)
    }

    private fun speak(text: String, phase: Phase) {
        val id = ++utterance
        update(state.copy(phase = phase, lines = state.lines + Line(Speaker.AGENT, text)))
        mouth.say(text) { error -> post { spoken(id, error) } }
    }

    private fun spoken(id: Int, error: String?) {
        if (id != utterance || state.phase.finished) return
        lastHeardAt = clock()
        if (error != null) {                                   // speech service failed: a person takes over
            update(state.copy(phase = Phase.TRANSFERRED, error = error))
            ears.stop()
            finish("error")
            return
        }
        if (state.phase == Phase.GREETING) { update(state.copy(phase = Phase.LISTENING)); return }
        when (nextAction) {
            "transfer" -> { ears.stop(); update(state.copy(phase = Phase.TRANSFERRED)); finish("transferred") }
            "end" -> {
                ears.stop()
                update(state.copy(phase = Phase.ENDED))
                finish(finishAfterSpeaking ?: if (nextOrderComplete) "order" else "info")
            }
            else -> {
                update(state.copy(phase = Phase.LISTENING))
                if (pending.isNotEmpty()) { val t = pending.toString(); pending = StringBuilder(); ask(t) }
            }
        }
    }

    private fun finish(outcome: String) {
        if (finished) return
        finished = true
        update(state.copy(outcome = outcome))
        val seconds = ((clock() - startedAt) / 1000).toInt().coerceAtLeast(0)
        background { runCatching { brain.end(outcome, seconds) } }
    }

    private fun update(s: State) { state = s; onState(s) }

    companion object { val ACTIONS = setOf("continue", "transfer", "end") }
}
