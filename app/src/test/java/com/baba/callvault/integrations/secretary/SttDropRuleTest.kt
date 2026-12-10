/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays the A56 call of 10 Dec 2026 10:18 Berlin with a fake clock: the caller's audio keeps coming
 * (100 ms frames, real time), Soniox reports progress for the first second only, then nothing (it hears
 * silence). The old rule saw "behind" stuck above 3 s and dropped every frame for good (sent=0B, then 408).
 */
class SttDropRuleTest {
    private fun run(drop: (behind: Long, age: Long) -> Boolean): Int {
        var sentMs = 3_000L                      // a 3 s burst went out at the start (buffered audio)
        var procMs = 0L
        var procAt = 0L
        var sentLater = 0
        for (t in 0L until 20_000L step 100) {
            if (t <= 1_000) { procMs = t / 3; procAt = t }    // progress only in the first second
            if (!drop(sentMs - procMs, t - procAt)) { sentMs += 100; if (t > 2_000) sentLater++ }
        }
        return sentLater
    }

    @Test fun staleProgressDoesNotStarveSpeechToText() =
        assertTrue(run { behind, age -> sttShouldDrop(0, behind, age) } > 100)

    @Test fun oldRuleStarvedIt() =                          // documents the bug: frames after 2 s, old rule
        assertTrue(run { behind, _ -> behind > 3_000 } == 0)

    @Test fun freshBacklogStillDrops() = assertTrue(sttShouldDrop(0, behindMs = 3_500, progressAgeMs = 200))
    @Test fun smallBacklogSends() = assertFalse(sttShouldDrop(0, behindMs = 500, progressAgeMs = 200))
    @Test fun fullQueueDrops() = assertTrue(sttShouldDrop(queuedBytes = 1_000_000, behindMs = 0, progressAgeMs = 0))
}
