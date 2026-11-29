/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * The voice agent's editable settings, as the agent server describes them (`GET /api/agent/schema`).
 *
 * The phone does not know the fields in advance: the server is the one source of truth, shared with
 * the web dashboard, so a setting added there shows up here without a new app build. A field type this
 * build does not understand is shown read-only and its value is never touched.
 */
data class AgentSchema(
    val version: Int,
    val groups: List<AgentGroup>,
    val fields: List<AgentField>,
    /** Presets shipped inside the schema (`scenarios`); empty when the server serves them separately. */
    val scenarios: List<AgentScenario> = emptyList(),
) {
    /** Fields in schema order, grouped by [AgentField.group]; groups the schema did not name come last. */
    fun fieldsByGroup(): List<Pair<AgentGroup, List<AgentField>>> {
        val known = groups.map { g -> g to fields.filter { it.group == g.key } }.filter { it.second.isNotEmpty() }
        val named = groups.map { it.key }.toSet()
        val rest = fields.filter { it.group !in named }
            .groupBy { it.group }
            .map { (key, list) -> AgentGroup(key, key.ifEmpty { "-" }) to list }
        return known + rest
    }

    companion object {
        fun parse(json: String): AgentSchema = parse(JSONObject(json))

        fun parse(root: JSONObject): AgentSchema {
            val groups = root.optJSONArray("groups").objects().map {
                AgentGroup(it.optString("key"), it.optString("label_fa").ifEmpty { it.optString("label", it.optString("key")) })
            }
            val fields = root.optJSONArray("fields").objects().mapNotNull { AgentField.parse(it) }
            val version = if (root.has("schema_version")) root.optInt("schema_version") else root.optInt("version", 0)
            val scenarios = root.opt("scenarios")?.let { AgentScenario.parseList(it.toString()) }.orEmpty()
            return AgentSchema(version, groups, fields, scenarios)
        }
    }
}

data class AgentGroup(val key: String, val label: String)

data class AgentOption(val value: String, val label: String, val note: String?)

enum class AgentFieldType(val wire: String) {
    ENUM("enum"), NUMBER("number"), INT("int"), BOOL("bool"),
    TEXT("text"), TEXTAREA("textarea"), TEXT_LIST("text_list"), UNKNOWN("");

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire && it != UNKNOWN } ?: UNKNOWN
    }
}

/**
 * One editable setting. [key] is a dotted path into the profile JSON (`turn_detection.mode`), so nested
 * settings need no special casing.
 */
data class AgentField(
    val key: String,
    val group: String,
    val type: AgentFieldType,
    val label: String,
    val help: String?,
    val options: List<AgentOption>,
    val min: Double?,
    val max: Double?,
    val step: Double?,
    val visibleIfKey: String?,
    val visibleIfEquals: String?,
) {
    /** Whether the field applies, given the profile's other values (`visible_if`). */
    fun isVisible(profile: JSONObject): Boolean {
        val k = visibleIfKey ?: return true
        return JsonPath.get(profile, k)?.toString() == visibleIfEquals
    }

    /**
     * Checks a value the user typed or picked, the same limits the server enforces, so an obvious
     * mistake is caught before a round trip. The server still validates; its answer wins.
     * Returns null when the value is acceptable, or a short reason.
     */
    fun validate(value: Any?): String? = when (type) {
        AgentFieldType.NUMBER, AgentFieldType.INT -> {
            val n = (value as? Number)?.toDouble()
            when {
                n == null -> "not a number"
                min != null && n < min -> "below $min"
                max != null && n > max -> "above $max"
                else -> null
            }
        }
        AgentFieldType.ENUM ->
            if (options.isNotEmpty() && options.none { it.value == value?.toString() }) "not one of the options" else null
        else -> null
    }

    companion object {
        fun parse(o: JSONObject): AgentField? {
            val key = o.optString("key").trim()
            if (key.isEmpty()) return null
            val vis = o.optJSONObject("visible_if")
            return AgentField(
                key = key,
                group = o.optString("group"),
                type = AgentFieldType.of(o.optString("type")),
                label = o.optString("label_fa").ifEmpty { o.optString("label", key) },
                help = o.optString("help_fa").ifEmpty { o.optString("help") }.ifEmpty { null },
                options = o.optJSONArray("options").objects().map {
                    val v = it.opt("value")?.toString().orEmpty()
                    AgentOption(v, it.optString("label_fa").ifEmpty { it.optString("label", v) },
                        it.optString("note_fa").ifEmpty { it.optString("note") }.ifEmpty { null })
                },
                min = o.optDoubleOrNull("min"),
                max = o.optDoubleOrNull("max"),
                step = o.optDoubleOrNull("step"),
                visibleIfKey = vis?.optString("key")?.ifEmpty { null },
                visibleIfEquals = vis?.opt("equals")?.toString(),
            )
        }
    }
}

/** A row of `GET /api/profiles`. */
data class AgentProfileSummary(val id: String, val name: String, val scenario: String?, val updatedAt: String?) {
    companion object {
        fun parseList(json: String): List<AgentProfileSummary> {
            val trimmed = json.trim()
            val arr = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).optJSONArray("profiles") ?: JSONArray()
            // The live server keys profiles by name; a list may also be bare names.
            return (0 until arr.length()).mapNotNull { i ->
                when (val v = arr.opt(i)) {
                    is String -> AgentProfileSummary(v, v, null, null)
                    is JSONObject -> {
                        val id = v.optString("id").ifEmpty { v.optString("name") }
                        AgentProfileSummary(
                            id = id,
                            name = v.optString("name").ifEmpty { id },
                            scenario = v.optString("scenario").ifEmpty { null },
                            updatedAt = v.optString("updated_at").ifEmpty { null },
                        )
                    }
                    else -> null
                }
            }.filter { it.id.isNotEmpty() }
        }
    }
}

/** A ready-made preset (`GET /api/scenarios`): picking it fills the form, the user can still change any field. */
data class AgentScenario(val id: String, val label: String, val values: JSONObject) {
    companion object {
        /** Accepts `[{id, label_fa, values}]`, `{"scenarios": [...]}` or `{id: {label_fa?, values?|...}}`. */
        fun parseList(json: String): List<AgentScenario> {
            val trimmed = json.trim()
            val list: List<JSONObject> = when {
                trimmed.startsWith("[") -> JSONArray(trimmed).objects()
                else -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("scenarios")?.objects()
                        ?: root.keys().asSequence().mapNotNull { id ->
                            root.optJSONObject(id)?.let { JSONObject(it.toString()).put("id", it.optString("id").ifEmpty { id }) }
                        }.toList()
                }
            }
            return list.mapNotNull { o ->
                val id = o.optString("id").ifEmpty { return@mapNotNull null }
                val values = o.optJSONObject("values") ?: JSONObject(o.toString()).apply {
                    remove("id"); remove("label_fa"); remove("label"); remove("name")
                }
                AgentScenario(id, o.optString("label_fa").ifEmpty { o.optString("label", o.optString("name", id)) }, values)
            }
        }
    }
}

/**
 * Applying a scenario and recording hand edits, on a profile kept as its whole JSON object so keys
 * this build does not know survive a save untouched.
 */
object AgentProfiles {
    const val SCENARIO = "scenario"
    const val OVERRIDES = "scenario_overrides"

    /** Copies every schema field the scenario sets into a copy of [profile], and clears the hand-edit list. */
    fun applyScenario(profile: JSONObject, scenario: AgentScenario, schema: AgentSchema): JSONObject {
        val out = JSONObject(profile.toString())
        for (f in schema.fields) {
            if (f.type == AgentFieldType.UNKNOWN) continue
            if (JsonPath.has(scenario.values, f.key)) JsonPath.put(out, f.key, JsonPath.get(scenario.values, f.key))
        }
        out.put(SCENARIO, scenario.id)
        out.put(OVERRIDES, JSONArray())
        return out
    }

    /** Sets one field in a copy of [profile] and lists it among the hand edits when a scenario is chosen. */
    fun edit(profile: JSONObject, key: String, value: Any?): JSONObject {
        val out = JSONObject(profile.toString())
        JsonPath.put(out, key, value)
        if (out.optString(SCENARIO).isNotEmpty()) {
            val list = out.optJSONArray(OVERRIDES).strings().toMutableList()
            if (key !in list) list += key
            out.put(OVERRIDES, JSONArray(list))
        }
        return out
    }

    /** Fields edited by hand after the scenario was picked: the "custom" marks in the editor. */
    fun overrides(profile: JSONObject): Set<String> = profile.optJSONArray(OVERRIDES).strings().toSet()
}

/** Dotted-path access into nested JSON objects (`turn_detection.soniox.max_endpoint_delay_ms`). */
object JsonPath {
    fun get(root: JSONObject, path: String): Any? {
        var cur: Any? = root
        for (part in path.split('.')) {
            cur = (cur as? JSONObject)?.opt(part) ?: return null
        }
        return if (cur == JSONObject.NULL) null else cur
    }

    fun has(root: JSONObject, path: String): Boolean {
        var cur: Any? = root
        for (part in path.split('.')) {
            val obj = cur as? JSONObject ?: return false
            if (!obj.has(part)) return false
            cur = obj.opt(part)
        }
        return true
    }

    /** Sets [value] at [path], creating intermediate objects; null removes the leaf. */
    fun put(root: JSONObject, path: String, value: Any?) {
        val parts = path.split('.')
        var cur = root
        for (part in parts.dropLast(1)) {
            val next = cur.optJSONObject(part) ?: JSONObject().also { cur.put(part, it) }
            cur = next
        }
        if (value == null) cur.remove(parts.last()) else cur.put(parts.last(), value)
    }
}

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it) }

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) optDouble(key).takeUnless { it.isNaN() } else null
