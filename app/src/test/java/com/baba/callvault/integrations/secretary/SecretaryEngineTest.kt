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
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretaryEngineTest {

    private class Rig(replies: List<Reply?> = emptyList()) {
        val replies = replies.toMutableList()
        val said = mutableListOf<String>()
        var pendingDone: ((String?) -> Unit)? = null
        var stops = 0
        var earsOn = false
        var takeovers = 0
        val ended = mutableListOf<String?>()
        var now = 0L
        val asked = mutableListOf<String>()

        val engine = SecretaryEngine(
            brain = object : SecretaryEngine.Brain {
                override fun turn(text: String): Reply { asked += text; return replies.removeAt(0) ?: error("hub down") }
                override fun takeover() { takeovers++ }
                override fun end(outcome: String?, talkSeconds: Int) { ended += outcome }
            },
            mouth = object : SecretaryEngine.Mouth {
                override fun say(text: String, onDone: (String?) -> Unit) { said += text; pendingDone = onDone }
                override fun stop() { stops++ }
            },
            ears = object : SecretaryEngine.Ears {
                override fun start() { earsOn = true }
                override fun stop() { earsOn = false }
            },
            config = SecretaryEngine.Config(transferText = "وصل می‌کنم", repromptText = "می‌شنوید؟", silenceMs = 10_000),
            post = { it() }, background = { it() }, clock = { now }, onState = {},
        )

        fun finishSpeaking(error: String? = null) { val d = pendingDone; pendingDone = null; d?.invoke(error) }
        val phase get() = engine.current.phase
    }

    @Test fun `order conversation ends with order outcome`() {
        val r = Rig(listOf(Reply("چند شاخه؟", "continue", false), Reply("ثبت شد", "end", true)))
        r.engine.start("سلام")
        assertEquals(Phase.GREETING, r.phase)
        r.finishSpeaking()
        assertEquals(Phase.LISTENING, r.phase)
        r.engine.onFinal("رز می‌خواهم")
        assertEquals(Phase.SPEAKING, r.phase)
        r.finishSpeaking()
        r.engine.onFinal("ده تا")
        r.finishSpeaking()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(listOf<String?>("order"), r.ended)
        assertEquals(listOf("سلام", "چند شاخه؟", "ثبت شد"), r.said)
        assertTrue(!r.earsOn)
    }

    @Test fun `barge-in stops playback and listens`() {
        val r = Rig(listOf(Reply("قیمت رز پنجاه هزار تومان است و ...", "continue", false), Reply("بله", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("قیمت؟")
        assertEquals(Phase.SPEAKING, r.phase)
        r.engine.onPartial("ب")                    // too short: noise
        assertEquals(Phase.SPEAKING, r.phase)
        r.engine.onPartial("ببخشید")
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(1, r.stops)
        r.finishSpeaking()                         // late "done" of the stopped sentence is ignored
        assertEquals(Phase.LISTENING, r.phase)
        r.engine.onFinal("ببخشید، ارسال دارید؟")
        assertEquals(listOf("قیمت؟", "ببخشید، ارسال دارید؟"), r.asked)
    }

    @Test fun `hub failure hands the call to a person`() {
        val r = Rig(listOf(null))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        assertEquals("وصل می‌کنم", r.said.last())
        r.finishSpeaking()
        assertEquals(Phase.TRANSFERRED, r.phase)
        assertEquals(listOf<String?>("transferred"), r.ended)
    }

    @Test fun `take-over button says one line and stops the secretary`() {
        val r = Rig(listOf(Reply("x", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.takeover()
        assertEquals(Phase.TRANSFERRED, r.phase)
        assertEquals(1, r.takeovers)
        assertEquals("وصل می‌کنم", r.said.last())
        r.engine.onFinal("الو")                    // nothing more goes to the hub
        assertTrue(r.asked.isEmpty())
        r.engine.hangup()
        assertEquals(listOf<String?>("transferred"), r.ended)   // ended once only
    }

    @Test fun `speech service failure transfers`() {
        val r = Rig()
        r.engine.start("سلام")
        r.finishSpeaking("TTS: 401")
        assertEquals(Phase.TRANSFERRED, r.phase)
        assertEquals(listOf<String?>("error"), r.ended)
    }

    @Test fun `silence re-prompts once then ends`() {
        val r = Rig()
        r.engine.start("سلام"); r.finishSpeaking()
        r.now = 11_000; r.engine.tick()
        assertEquals("می‌شنوید؟", r.said.last()); r.finishSpeaking()
        r.now = 22_000; r.engine.tick(); r.finishSpeaking()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(listOf<String?>("no_input"), r.ended)
    }

    @Test fun `speech during thinking is queued for the next turn`() {
        val r = Rig(listOf(Reply("بله؟", "continue", false), Reply("حتما", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        // background runs inline here, so simulate a slow hub by sending the second sentence while SPEAKING
        r.engine.onFinal("سلام")
        r.engine.onFinal("یک سؤال دیگر")             // barge-in by a full sentence: stops and asks again
        assertEquals(listOf("سلام", "یک سؤال دیگر"), r.asked)
    }
}
