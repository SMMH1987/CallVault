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

/** A56 call 10 Dec 2026 10:18 Berlin: after a speech error the panel showed "not running", the old guard
 *  (`if (running) hangup()`) skipped the engine, and it kept saying hold lines for ~50 s after hang-up. */
class CallEndedTest {
    @Test fun engineIsToldEvenWhenPanelSaysNotRunning() = assertTrue(endReachesEngine(panelRunning = false, hasEngine = true))
    @Test fun runningPanelIsTold() = assertTrue(endReachesEngine(panelRunning = true, hasEngine = false))
    @Test fun nothingToTell() = assertFalse(endReachesEngine(panelRunning = false, hasEngine = false))
}
