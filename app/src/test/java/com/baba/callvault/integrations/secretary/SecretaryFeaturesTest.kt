/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import com.baba.callvault.integrations.secretary.SecretaryEngine.Phase
import com.baba.callvault.integrations.secretary.SecretaryEngine.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * New behaviours behind the hub's switches (Siax 8 Dec 2026: each off by default, tested one by one):
 * filler, patient listening for numbers and addresses, backchannel. With the switches off nothing changes.
 */
class SecretaryFeaturesTest {

    private class Rig(config: SecretaryEngine.Config, replies: List<Reply>) {
        val queue = replies.toMutableList()
        val said = mutableListOf<String>()
        var pendingDone: ((String?) -> Unit)? = null
        var stops = 0
        var now = 0L
        val asked = mutableListOf<String>()
        /** The hub answer runs only when the test says so, so THINKING lasts. */
        var hubWork: (() -> Unit)? = null
        /** Delayed work by due time. */
        val timers = mutableListOf<Pair<Long, () -> Unit>>()

        val engine = SecretaryEngine(
            brain = object : SecretaryEngine.Brain {
                override fun turn(text: String): Reply { asked += text; return queue.removeAt(0) }
                override fun takeover() {}
                override fun end(outcome: String?, talkSeconds: Int) {}
            },
            mouth = object : SecretaryEngine.Mouth {
                override fun say(text: String, onDone: (String?) -> Unit) { said += text; pendingDone = onDone }
                override fun stop() { stops++ }
            },
            ears = object : SecretaryEngine.Ears { override fun start() {}; override fun stop() {} },
            config = config,
            post = { it() }, background = { hubWork = it }, clock = { now }, onState = {},
            later = { ms, block -> timers += (now + ms) to block },
        )

        fun finishSpeaking() { val d = pendingDone; pendingDone = null; d?.invoke(null) }
        fun hubAnswers() { val w = hubWork; hubWork = null; w?.invoke() }
        fun advance(ms: Long) {
            now += ms
            val due = timers.filter { it.first <= now }
            timers.removeAll(due)
            due.forEach { it.second() }
            engine.tick()
        }
        val phase get() = engine.current.phase
    }

    private val base = SecretaryEngine.Config(transferText = "وصل می‌کنم")

    @Test fun `switches off - no filler, no hold, no backchannel`() {
        val r = Rig(base.copy(backchannelText = "اوهوم", fillerText = "یه لحظه…"),
            listOf(Reply("شماره‌تون؟", "continue", false, listenExtraMs = 0)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        assertEquals(Phase.THINKING, r.phase)
        r.advance(5_000)
        assertEquals(listOf("سلام"), r.said)                       // no filler
        r.hubAnswers()
        assertEquals("شماره‌تون؟", r.said.last())
    }

    @Test fun `filler after 2 s, stopped when the real answer comes`() {
        val r = Rig(base.copy(fillerAfterMs = 2_000, fillerText = "یه لحظه…"), listOf(Reply("بفرمایید", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("قیمت تاج گل؟")
        r.advance(1_000)
        assertEquals(listOf("سلام"), r.said)
        r.advance(1_000)
        assertEquals("یه لحظه…", r.said.last())
        r.advance(3_000)
        assertEquals(1, r.said.count { it == "یه لحظه…" })        // once per question
        val stopsBefore = r.stops
        r.hubAnswers()
        assertTrue(r.stops > stopsBefore)                           // the filler never plays over the answer
        assertEquals("بفرمایید", r.said.last())
    }

    @Test fun `no filler when the answer is quick`() {
        val r = Rig(base.copy(fillerAfterMs = 2_000, fillerText = "یه لحظه…"), listOf(Reply("بفرمایید", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        r.advance(1_000)
        r.hubAnswers()
        r.advance(3_000)
        assertFalse(r.said.contains("یه لحظه…"))
    }

    @Test fun `patient listening joins a number said in pieces`() {
        val r = Rig(base, listOf(Reply("شماره‌تون رو می‌گین؟", "continue", false, listenExtraMs = 1_500),
            Reply("ممنون", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام"); r.hubAnswers(); r.finishSpeaking()
        assertEquals(Phase.LISTENING, r.phase)
        r.engine.onFinal("۰۹۱۲")
        assertEquals(Phase.LISTENING, r.phase)                     // holding for the rest
        r.advance(1_000)
        r.engine.onPartial("۳۴۵")                                   // still talking: the wait starts again
        r.advance(1_000)
        r.engine.onFinal("۳۴۵ ۶۷۸۹")
        r.advance(1_000)
        assertEquals(Phase.LISTENING, r.phase)
        r.advance(600)
        assertEquals(Phase.THINKING, r.phase)
        r.hubAnswers()                                              // the hub call runs in the background
        assertEquals(listOf("سلام", "۰۹۱۲ ۳۴۵ ۶۷۸۹"), r.asked)       // one question, not three
        r.finishSpeaking()
        // the patient wait was for that answer only
        r.engine.onFinal("بله")
        assertEquals(Phase.THINKING, r.phase)
    }

    @Test fun `patient wait is capped`() {
        val r = Rig(base, listOf(Reply("نشانی؟", "continue", false, listenExtraMs = 60_000), Reply("باشه", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام"); r.hubAnswers(); r.finishSpeaking()
        r.engine.onFinal("تهران")
        r.advance(SecretaryEngine.MAX_LISTEN_EXTRA_MS)
        assertEquals(Phase.THINKING, r.phase)
    }

    @Test fun `backchannel once during a long turn`() {
        val r = Rig(base.copy(backchannel = true, backchannelText = "اوهوم"), emptyList())
        r.engine.start("سلام"); r.finishSpeaking()
        val long = "می‌خواستم برای مراسم ختم پدر دوستم یه تاج گل بزرگ سفارش بدم که فردا صبح برسه به مسجد"
        r.engine.onPartial(long.take(20))
        r.advance(4_000)
        r.engine.onPartial(long)
        assertEquals("اوهوم", r.said.last())
        r.advance(1_000)
        r.engine.onPartial("$long و")
        assertEquals(1, r.said.count { it == "اوهوم" })
        assertEquals(Phase.LISTENING, r.phase)
    }

    @Test fun `playbook timers turn the switches into config`() {
        val c = SecretaryEngine.Config.fromPlaybook("وصل", mapOf("filler" to "یه لحظه…", "backchannel" to "اوهوم"),
            mapOf("filler_after_ms" to 2_000L, "backchannel" to 1L, "silence_ms" to 6_000L))
        assertEquals(2_000L, c.fillerAfterMs); assertTrue(c.backchannel); assertEquals(6_000L, c.silenceMs)
        val off = SecretaryEngine.Config.fromPlaybook("وصل", mapOf("filler" to "یه لحظه…"),
            mapOf("filler_after_ms" to 0L, "backchannel" to 0L))
        assertEquals(0L, off.fillerAfterMs); assertFalse(off.backchannel)
    }
}
