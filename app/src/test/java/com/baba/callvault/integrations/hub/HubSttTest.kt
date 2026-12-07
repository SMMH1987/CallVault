/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import org.junit.Assert.assertEquals
import org.junit.Test

class HubSttTest {
    @Test fun sidesFollowTheChannels() {
        assertEquals("near", HubStt.sideOf("A"))
        assertEquals("far", HubStt.sideOf("B"))
        assertEquals("unknown", HubStt.sideOf("+"))
        assertEquals("unknown", HubStt.sideOf(null))
    }

    @Test fun bodySkipsBlankLinesAndUsesSeconds() {
        val b = HubStt.body("callvault-small", listOf(
            Triple(500L to 2000L, " سلام ", "A"),
            Triple(2000L to 2500L, "  ", "B"),
            Triple(2500L to 4000L, "ده شاخه رز", "B"),
        ))
        assertEquals("callvault-small", b.getString("engine"))
        val t = b.getJSONArray("turns")
        assertEquals(2, t.length())
        assertEquals("near", t.getJSONObject(0).getString("speaker"))
        assertEquals("سلام", t.getJSONObject(0).getString("text"))
        assertEquals(0.5, t.getJSONObject(0).getDouble("start_s"), 1e-9)
        assertEquals("far", t.getJSONObject(1).getString("speaker"))
    }
}
