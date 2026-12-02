/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.modules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureFlagsTest {
    private val none: (String) -> Boolean? = { null }

    @Test fun keys_are_unique_and_snake_case() {
        val keys = AppModule.entries.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        keys.forEach { assertTrue(it, Regex("^[a-z][a-z0-9_]*$").matches(it)) }
    }

    @Test fun full_uses_defaults_without_config() {
        assertTrue(FeatureFlags.isEnabled(AppModule.RECORDING, Edition.FULL, none))
        assertFalse(FeatureFlags.isEnabled(AppModule.AUTO_SMS, Edition.FULL, none))
    }

    @Test fun remote_config_switches_a_module() {
        assertFalse(FeatureFlags.isEnabled(AppModule.RECORDING, Edition.FULL) { if (it == "recording") false else null })
        assertTrue(FeatureFlags.isEnabled(AppModule.AUTO_SMS, Edition.FULL) { if (it == "auto_sms") true else null })
    }

    @Test fun demo_never_gets_a_non_demo_module_even_if_config_says_on() {
        AppModule.entries.filter { !it.demo }.forEach { m ->
            assertFalse(m.key, FeatureFlags.isEnabled(m, Edition.DEMO) { true })
        }
    }

    @Test fun demo_has_the_secretary() {
        val on = FeatureFlags.enabledModules(Edition.DEMO, none)
        assertTrue(AppModule.SECRETARY in on)
        assertTrue(AppModule.SECRETARY_TAKEOVER in on)
        assertFalse(AppModule.SMS_GATEWAY in on)
    }

    @Test fun edition_parses_flavor_name() {
        assertEquals(Edition.DEMO, Edition.of("demo"))
        assertEquals(Edition.FULL, Edition.of("full"))
        assertEquals(Edition.FULL, Edition.of("anything"))
    }

    @Test fun from_key_round_trips() {
        AppModule.entries.forEach { assertEquals(it, AppModule.fromKey(it.key)) }
    }
}
