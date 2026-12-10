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
import org.junit.Test

/** The three blind-test switches (Siax 10 Dec 2026): stream_reply, filler (hub only), smart_barge_in. */
class LatencySwitchesTest {
    private class Rig(config: SecretaryEngine.Config, val parts: List<String> = emptyList(), val final: Reply? = null) {
        val said = mutableListOf<String>()
        val done = ArrayDeque<(String?) -> Unit>()
        var stops = 0
        var now = 0L
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        val engine = SecretaryEngine(
            brain = object : SecretaryEngine.Brain {
                override fun turn(text: String): Reply = final!!
                override fun turnStream(text: String, onPart: (String) -> Unit): Reply { parts.forEach(onPart); return final!! }
                override fun takeover() {}
                override fun end(outcome: String?, talkSeconds: Int) {}
            },
            mouth = object : SecretaryEngine.Mouth {
                override fun say(text: String, onDone: (String?) -> Unit) { said += text; done.addLast(onDone) }
                override fun stop() { stops++ }
            },
            ears = object : SecretaryEngine.Ears { override fun start() {}; override fun stop() {} },
            config = config, post = { it() }, background = { it() }, clock = { now }, onState = {},
            later = { ms, block -> timers += (now + ms) to block },
        )
        fun finish() { done.removeFirstOrNull()?.invoke(null) }
        fun runTimers() { val due = timers.filter { it.first <= now }; timers.removeAll(due); due.forEach { it.second() } }
        val phase get() = engine.current.phase
    }

    private val base = SecretaryEngine.Config(transferText = "وصل می‌کنم")

    @Test fun `stream speaks parts in order, then the rest, then listens`() {
        val r = Rig(base.copy(streamReply = true), listOf("سلام.", "رز داریم."), Reply("چند شاخه؟", "continue", false, streamed = true))
        r.engine.start("خوش آمدید"); r.finish()
        r.engine.onFinal("رز دارید؟")
        assertEquals(listOf("خوش آمدید", "سلام."), r.said)          // first part at once, the rest queued
        r.finish(); r.finish()
        assertEquals(listOf("خوش آمدید", "سلام.", "رز داریم.", "چند شاخه؟"), r.said)
        r.finish()
        assertEquals(Phase.LISTENING, r.phase)
    }

    @Test fun `smart barge-in ignores yes and short noise`() {
        val r = Rig(base.copy(bargeInMinWords = 2, bargeInIgnore = setOf("آره", "بله")), final = Reply("x", "continue", false))
        r.engine.start("سلام، گل‌فروشی")
        r.engine.onPartial("آره بله")
        assertEquals(Phase.GREETING, r.phase)
        r.engine.onPartial("ببخشید قیمت")
        assertEquals(Phase.LISTENING, r.phase)
    }

    @Test fun `false interruption says the cut sentence again`() {
        val r = Rig(base.copy(bargeInMinWords = 1, falseInterruptResumeMs = 2_000), final = Reply("x", "continue", false))
        r.engine.start("سلام، گل‌فروشی")
        r.engine.onPartial("اِ")
        assertEquals(Phase.LISTENING, r.phase)
        r.engine.onPartial("")
        r.now = 2_000; r.runTimers()
        assertEquals(listOf("سلام، گل‌فروشی", "سلام، گل‌فروشی"), r.said)
    }

    @Test fun `no resume when the caller really spoke`() {
        val r = Rig(base.copy(bargeInMinWords = 1, falseInterruptResumeMs = 2_000), final = Reply("بفرمایید", "continue", false))
        r.engine.start("سلام، گل‌فروشی")
        r.engine.onPartial("قیمت")
        r.now = 500; r.engine.onFinal("قیمت رز")
        r.now = 2_000; r.runTimers()
        assertEquals(listOf("سلام، گل‌فروشی", "بفرمایید"), r.said)
    }

    @Test fun `one filler per gap, in turn across the call`() {
        val cfg = base.copy(fillerAfterMs = 1_200, fillers = listOf("آهان", "بله", "یه لحظه"))
        val slow = object : SecretaryEngine.Brain {           // the hub answers only when we say so
            override fun turn(text: String): Reply = Reply("جواب", "continue", false)
            override fun takeover() {}
            override fun end(outcome: String?, talkSeconds: Int) {}
        }
        val said = mutableListOf<String>()
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        var now = 0L
        val jobs = mutableListOf<() -> Unit>()
        val e = SecretaryEngine(slow,
            object : SecretaryEngine.Mouth { override fun say(text: String, onDone: (String?) -> Unit) { said += text; onDone(null) }; override fun stop() {} },
            object : SecretaryEngine.Ears { override fun start() {}; override fun stop() {} },
            cfg, post = { it() }, background = { jobs += it }, clock = { now }, onState = {},
            later = { ms, b -> timers += (now + ms) to b })
        e.start("سلام")
        repeat(3) { i ->
            e.onFinal("سؤال $i")
            now += 1_200; timers.toList().forEach { it.second() }; timers.clear()
            e.tick(); e.tick()                                  // no second filler in the same gap
            jobs.removeAt(0)()                                  // the answer arrives
        }
        assertEquals(listOf("سلام", "آهان", "جواب", "بله", "جواب", "یه لحظه", "جواب"), said)
    }
}
