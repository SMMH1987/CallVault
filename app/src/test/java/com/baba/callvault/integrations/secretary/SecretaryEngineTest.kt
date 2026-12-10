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

class SecretaryEngineTest {

    private class Rig(replies: List<Reply?> = emptyList()) {
        val queue = replies.toMutableList()
        val said = mutableListOf<String>()
        var pendingDone: ((String?) -> Unit)? = null
        var stops = 0
        var earsOn = false
        var takeovers = 0
        val ended = mutableListOf<String?>()
        var now = 0L
        val asked = mutableListOf<String>()
        var ringing = false
        var hungUp = 0
        var missed = 0
        var holding = false
        var behind = 0L

        val engine = SecretaryEngine(
            brain = object : SecretaryEngine.Brain {
                override fun turn(text: String): Reply { asked += text; return queue.removeAt(0) ?: error("hub down") }
                override fun takeover() { takeovers++ }
                override fun staffMissed(say: String) { missed++ }
                override fun end(outcome: String?, talkSeconds: Int) { ended += outcome }
            },
            mouth = object : SecretaryEngine.Mouth {
                override fun say(text: String, onDone: (String?) -> Unit) { said += text; pendingDone = onDone }
                override fun stop() { stops++ }
                override fun hold(on: Boolean) { holding = on }
            },
            ears = object : SecretaryEngine.Ears {
                override fun start() { earsOn = true }
                override fun stop() { earsOn = false }
                override fun behindMs() = behind
            },
            config = SecretaryEngine.Config(transferText = "وصل می‌کنم", repromptText = "می‌شنوید؟", silenceMs = 10_000),
            post = { it() }, background = { it() }, clock = { now }, onState = {},
            staff = object : SecretaryEngine.Staff {
                override fun ring(on: Boolean) { ringing = on }
                override fun endCall() { hungUp++ }
            },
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

    @Test fun `hub failure rings the staff and keeps the caller on hold`() {
        val r = Rig(listOf(null))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        assertEquals(Phase.CALLING_STAFF, r.phase)
        assertTrue(r.ringing)
        assertEquals(SecretaryEngine.Config("x").holdText, r.said.last())
        assertTrue(r.ended.isEmpty())                          // the call is not handed over blind
        r.engine.takeover()                                     // the staff pressed «جواب می‌دهم»
        assertEquals(Phase.TRANSFERRED, r.phase)
        assertFalse(r.ringing)
        assertEquals(SecretaryEngine.Config("x").staffHereText, r.said.last())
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

    @Test fun `model transfer with nobody answering takes a message`() {
        val c = SecretaryEngine.Config("x")
        val r = Rig(listOf(Reply("به همکارم وصلتان می‌کنم", "transfer", false), Reply("وصل می‌کنم", "transfer", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("با مدیر کار دارم")
        r.finishSpeaking()
        assertEquals(Phase.CALLING_STAFF, r.phase)
        assertTrue(r.ringing)
        r.now = 12_000; r.engine.tick()
        assertEquals(c.holdAgainText, r.said.last())            // never a long silence for the caller
        r.finishSpeaking(); assertTrue(r.holding)               // hold music between sentences
        r.engine.onFinal("من منتظرم")                           // kept for later, not sent while waiting
        assertEquals(1, r.asked.size)
        r.now = 20_000; r.engine.tick()
        assertFalse(r.ringing)
        assertEquals(c.noStaffText, r.said.last())
        assertEquals(1, r.missed)                                // the hub re-opens the session for the message
        r.finishSpeaking()                                       // then the queued sentence goes to the hub
        assertEquals("من منتظرم", r.asked.last())
        r.finishSpeaking()                                       // hub wants to transfer again: no second hand-over
        assertEquals(c.messageTakenText, r.said.last())
        r.finishSpeaking()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(listOf<String?>("callback"), r.ended)
        assertEquals(1, r.hungUp)
    }

    @Test fun `speech-to-text failure rings the staff then apologises`() {
        val c = SecretaryEngine.Config("x")
        val r = Rig()
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.earsFailed("STT: 400")
        assertEquals(Phase.CALLING_STAFF, r.phase)
        assertFalse(r.earsOn)
        r.now = 20_000; r.engine.tick()
        assertEquals(c.sorryText, r.said.last())
        r.finishSpeaking()
        assertEquals(listOf<String?>("callback"), r.ended)
        assertEquals(1, r.hungUp)
    }

    @Test fun `speech service failure rings the staff then hangs up politely`() {
        val r = Rig()
        r.engine.start("سلام")
        r.finishSpeaking("TTS: 401")
        assertEquals(Phase.CALLING_STAFF, r.phase)
        assertTrue(r.ringing)
        r.now = 20_000; r.engine.tick()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(listOf<String?>("callback"), r.ended)
        assertEquals(1, r.hungUp)
    }

    @Test fun `caller hanging up while the staff is called needs a call back`() {
        val r = Rig(listOf(null))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        r.engine.hangup()
        assertFalse(r.ringing)
        assertEquals(listOf<String?>("callback"), r.ended)
    }

    @Test fun `no re-prompt while speech-to-text is behind`() {
        val r = Rig()
        r.engine.start("سلام"); r.finishSpeaking()
        r.behind = 15_000                     // slow uplink: the caller's words are still on their way
        r.now = 12_000; r.engine.tick()
        assertEquals(Phase.LISTENING, r.phase)
        assertEquals(listOf("سلام"), r.said)
        r.behind = 0
        r.now = 26_000; r.engine.tick()        // caught up and still quiet: now it asks
        assertEquals("می‌شنوید؟", r.said.last())
    }

    @Test fun `silence re-prompts once then ends`() {
        val r = Rig()
        r.engine.start("سلام"); r.finishSpeaking()
        r.now = 11_000; r.engine.tick()
        assertEquals("می‌شنوید؟", r.said.last()); r.finishSpeaking()
        r.now = 22_000; r.engine.tick(); r.finishSpeaking()
        assertEquals(Phase.ENDED, r.phase)
        assertEquals(listOf<String?>("no_input"), r.ended)
        assertEquals(1, r.hungUp)                               // the line is closed, not left open and silent
    }

    @Test fun `speech during thinking is queued for the next turn`() {
        val r = Rig(listOf(Reply("بله؟", "continue", false), Reply("حتما", "continue", false)))
        r.engine.start("سلام"); r.finishSpeaking()
        // background runs inline here, so simulate a slow hub by sending the second sentence while SPEAKING
        r.engine.onFinal("سلام")
        r.engine.onFinal("یک سؤال دیگر")             // barge-in by a full sentence: stops and asks again
        assertEquals(listOf("سلام", "یک سؤال دیگر"), r.asked)
    }

    @Test fun `staff can decline and the secretary takes a message`() {
        val c = SecretaryEngine.Config("x")
        val r = Rig(listOf(null))
        r.engine.start("سلام"); r.finishSpeaking()
        r.engine.onFinal("سلام")
        r.engine.staffDeclined()
        assertFalse(r.ringing)
        assertEquals(c.noStaffText, r.said.last())
    }

    @Test fun `outside working hours nobody is rung`() {
        val r = Rig(listOf(Reply("وصل می‌کنم", "transfer", false)))
        val e = SecretaryEngine(
            brain = object : SecretaryEngine.Brain {
                override fun turn(text: String) = Reply("وصل می‌کنم", "transfer", false)
                override fun takeover() {}
                override fun end(outcome: String?, talkSeconds: Int) {}
            },
            mouth = object : SecretaryEngine.Mouth {
                override fun say(text: String, onDone: (String?) -> Unit) { r.said += text; r.pendingDone = onDone }
                override fun stop() {}
            },
            ears = object : SecretaryEngine.Ears { override fun start() {}; override fun stop() {} },
            config = SecretaryEngine.Config(transferText = "x", staffOnSite = false),
            post = { it() }, background = { it() }, clock = { 0L }, onState = {},
            staff = object : SecretaryEngine.Staff {
                override fun ring(on: Boolean) { if (on) r.ringing = true }
                override fun endCall() {}
            },
        )
        e.start("سلام"); r.finishSpeaking()
        e.onFinal("مدیر")
        r.finishSpeaking()
        assertFalse(r.ringing)
        assertTrue(e.current.staffWanted)                       // the panel still offers «جواب می‌دهم», quietly
        assertEquals(SecretaryEngine.Config("x").noStaffText, r.said.last())
    }

    @Test fun `call-back wording never promises what cannot be kept`() {
        val base = SecretaryEngine.Config("x")
        val c = SecretaryEngine.CallBack.fill(base, inHours = true, ringStaff = true, phoneKnown = true)
        assertTrue(c.sorryText.contains(SecretaryEngine.CallBack.IN_HOURS) && !c.sorryText.contains("{when}"))
        val off = SecretaryEngine.CallBack.fill(base, inHours = false, ringStaff = false, phoneKnown = true)
        assertTrue(off.messageTakenText.contains(SecretaryEngine.CallBack.OFF_HOURS))
        assertFalse(off.noStaffText.contains("پشت خط ماندید"))   // nobody waited outside hours
        assertFalse(off.staffOnSite)
        val hidden = SecretaryEngine.CallBack.fill(base, inHours = true, ringStaff = true, phoneKnown = false)
        assertFalse(hidden.sorryText.contains("ثبت کردم"))      // no number: no "I saved your number"
        assertTrue(hidden.noStaffText.contains("شماره‌تان را بگویید"))
    }

    @Test fun `the hub playbook sets the call's sentences and timings in the company's tone`() {
        val texts = mapOf("hold" to "یه لحظه گوشی دستتون باشه، همکارم رو صدا می‌کنم.",
            "off_taken" to "پیغامتون رو نوشتم، همکارام {when} باهاتون تماس می‌گیرن.", "when_off_hours" to "فردا صبح")
        val c = SecretaryEngine.Config.fromPlaybook("وصلتون می‌کنم.", texts, mapOf("staff_wait_ms" to 30_000L, "silence_ms" to 10_000L))
        assertEquals(texts["hold"], c.holdText)
        assertEquals(30_000L, c.staffWaitMs)
        assertEquals(10_000L, c.silenceMs)
        assertEquals(SecretaryEngine.Config("x").repromptText, c.repromptText)   // missing → built-in
        val off = SecretaryEngine.CallBack.fill(c, inHours = false, ringStaff = false, phoneKnown = true, texts = texts)
        assertEquals("پیغامتون رو نوشتم، همکارام فردا صبح باهاتون تماس می‌گیرن.", off.messageTakenText)
        val session = SecretaryHubClient.parseSession(org.json.JSONObject("""{"id":"s","say":"سلام","playbook":
            {"version":"2026-12-08.2","texts":{"hold":"h"},"timers":{"staff_wait_ms":25000}}}"""))
        assertEquals("2026-12-08.2", session.playbookVersion)
        assertEquals(25_000L, session.timers["staff_wait_ms"])
        assertEquals(25, session.maxTurns)                    // same default as the hub
    }
}
