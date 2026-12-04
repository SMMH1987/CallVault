/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The schema-driven agent settings: parsing, dotted paths, scenarios, and keeping unknown keys. */
class AgentSchemaTest {

    private val schema = AgentSchema.parse(AgentSchemaFallback.JSON)

    // The live server's flat profile (2026-11-29), a nested block for the path tests, and a key this build does not know.
    private fun profile() = JSONObject(
        """
        {"name":"tajegol_sales","scenario":"sales","scenario_overrides":[],
         "voice":"Reid","tts_speed":1.05,"reduce_silence":false,"turn_mode":"soniox","max_endpoint_delay_ms":1500,"vad_stop_secs":0.2,
         "turn_detection":{"mode":"soniox","soniox":{"max_endpoint_delay_ms":1500}},
         "future_setting":{"x":1},"updated_at":"2026-11-29T09:30:00Z"}
        """
    )

    @Test
    fun builtInSchemaParsesEveryField() {
        assertTrue(schema.fields.size >= 15)
        assertTrue(schema.fields.none { it.type == AgentFieldType.UNKNOWN })
        val speed = schema.fields.first { it.key == "tts_speed" }
        assertEquals(0.7, speed.min!!, 1e-9)
        assertEquals(1.3, speed.max!!, 1e-9)
    }

    @Test
    fun unknownTypeIsKeptReadOnly() {
        val s = AgentSchema.parse("""{"fields":[{"key":"a","type":"color"},{"type":"bool"}]}""")
        assertEquals(1, s.fields.size)   // a field without a key is dropped
        assertEquals(AgentFieldType.UNKNOWN, s.fields[0].type)
    }

    @Test
    fun dottedPathsReadAndWriteNestedValues() {
        val p = profile()
        assertEquals(1500, JsonPath.get(p, "turn_detection.soniox.max_endpoint_delay_ms"))
        assertNull(JsonPath.get(p, "turn_detection.missing.x"))
        JsonPath.put(p, "speech_style.max_sentences", 2)
        assertEquals(2, JsonPath.get(p, "speech_style.max_sentences"))
        assertTrue(JsonPath.has(p, "turn_detection.mode"))
        assertFalse(JsonPath.has(p, "turn_detection.mode.x"))
    }

    @Test
    fun visibleIfHidesFieldsOfTheOtherTurnMode() {
        val p = profile()
        val sonioxDelay = schema.fields.first { it.key == "max_endpoint_delay_ms" }
        val vadStop = schema.fields.first { it.key == "vad_stop_secs" }
        assertTrue(sonioxDelay.isVisible(p))
        assertFalse(vadStop.isVisible(p))
    }

    @Test
    fun editKeepsUnknownKeysAndRecordsTheOverride() {
        val edited = AgentProfiles.edit(profile(), "tts_speed", 1.1)
        assertEquals(1.1, edited.getDouble("tts_speed"), 1e-9)
        assertEquals(1, edited.getJSONObject("future_setting").getInt("x"))
        assertEquals(setOf("tts_speed"), AgentProfiles.overrides(edited))
        // The original is not mutated: the editor relies on copies for Compose state.
        assertEquals(1.05, profile().getDouble("tts_speed"), 1e-9)
    }

    @Test
    fun applyingAScenarioFillsItsFieldsAndClearsOverrides() {
        val scenarios = AgentScenario.parseList(
            """[{"id":"premium","label_fa":"لوکس","values":{"voice":"Adrian","tts_speed":0.95,"turn_mode":"silero_smartturn"}}]"""
        )
        val start = AgentProfiles.edit(profile(), "tts_speed", 1.2)
        val out = AgentProfiles.applyScenario(start, scenarios.single(), schema)
        assertEquals("Adrian", out.getString("voice"))
        assertEquals(0.95, out.getDouble("tts_speed"), 1e-9)
        assertEquals("silero_smartturn", out.getString("turn_mode"))
        // Untouched by the scenario: stays as it was.
        assertEquals(1500, out.getInt("max_endpoint_delay_ms"))
        assertEquals("premium", out.getString("scenario"))
        assertTrue(AgentProfiles.overrides(out).isEmpty())
        assertNotNull(out.optJSONObject("future_setting"))
    }

    @Test
    fun scenariosParseFromAMapToo() {
        val list = AgentScenario.parseList("""{"sales":{"label_fa":"فروش","voice":"Reid","speed":1.05}}""")
        assertEquals("sales", list.single().id)
        assertEquals("فروش", list.single().label)
        assertEquals("Reid", list.single().values.getString("voice"))
        assertFalse(list.single().values.has("label_fa"))
    }

    @Test
    fun validateMatchesTheServerLimits() {
        val speed = schema.fields.first { it.key == "tts_speed" }
        assertNull(speed.validate(1.0))
        assertNotNull(speed.validate(1.5))
        val voice = schema.fields.first { it.key == "voice" }
        assertNull(voice.validate("Reid"))
        assertNotNull(voice.validate("Maya"))   // not in tts-rt-v2 (checked 2026-11-29)
    }

    @Test
    fun profileListAcceptsBareArrayOrWrapped() {
        // A row with neither id nor name is dropped; a name alone is enough (the live server keys by name).
        val a = AgentProfileSummary.parseList("""[{"id":"a","name":"A"},{"scenario":"x"},{"name":"only-name"}]""")
        assertEquals(listOf("a", "only-name"), a.map { it.id })
        val b = AgentProfileSummary.parseList("""{"profiles":[{"id":"b"}]}""")
        assertEquals("b", b.single().name)
        // The live server keys profiles by name, and may list bare names.
        assertEquals(listOf("sales", "support"),
            AgentProfileSummary.parseList("""[{"name":"sales","updated_at":"x"},"support"]""").map { it.id })
    }

    @Test
    fun scenariosCanComeInsideTheSchema() {
        val s = AgentSchema.parse(
            """{"version":1,"fields":[{"key":"tts_speed","type":"number"}],
               "scenarios":[{"id":"sales","label_fa":"فروش","values":{"tts_speed":1.05}}]}"""
        )
        assertEquals(1, s.version)
        assertEquals("sales", s.scenarios.single().id)
        assertTrue(AgentSchema.parse(AgentSchemaFallback.JSON).scenarios.isEmpty())
    }
}
