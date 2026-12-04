/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.agent.AgentField
import com.baba.callvault.integrations.agent.AgentFieldType
import com.baba.callvault.integrations.agent.AgentProfileSummary
import com.baba.callvault.integrations.agent.AgentProfiles
import com.baba.callvault.integrations.agent.AgentScenario
import com.baba.callvault.integrations.agent.AgentSchema
import com.baba.callvault.integrations.agent.AgentSchemaFallback
import com.baba.callvault.integrations.agent.AgentSettingsClient
import com.baba.callvault.integrations.agent.JsonPath
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private enum class AgentTextField { URL, TOKEN }

/** Where the schema on screen came from, so a fallback is never mistaken for the server's. */
private enum class SchemaSource { SERVER, CACHE, BUILT_IN }

/**
 * Settings for the voice agent (secretary): which server holds its profiles, and an editor for them.
 * The profiles live on the agent server and are the same ones the web dashboard edits; this section
 * stores only the address and token. Nothing here touches call recording.
 */
@Composable
internal fun AgentSettingsSection(preferences: AppPreferences, expanded: Boolean, onToggle: () -> Unit) {
    var version by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<AgentTextField?>(null) }
    var editorOpen by remember { mutableStateOf(false) }

    val url = remember(version) { preferences.getAgentServerUrl() }
    val token = remember(version) { preferences.getAgentToken() }
    val notSet = stringResource(R.string.avanegar_not_set)
    val needsSetup = url.isEmpty() || token.isEmpty()

    SettingsSection(title = stringResource(R.string.agent_section_title), expanded = expanded, onToggle = onToggle) {
        NavigationRow(
            icon = Icons.Filled.Cloud,
            label = stringResource(R.string.agent_server_url_label),
            value = url.ifEmpty { notSet },
            supporting = stringResource(R.string.agent_server_url_hint),
            onClick = { editing = AgentTextField.URL },
        )
        NavigationRow(
            icon = Icons.Filled.Shield,
            label = stringResource(R.string.agent_token_label),
            value = if (token.isEmpty()) notSet else stringResource(R.string.avanegar_device_key_set, token.takeLast(4)),
            onClick = { editing = AgentTextField.TOKEN },
        )
        NavigationRow(
            icon = Icons.Filled.RecordVoiceOver,
            label = stringResource(R.string.agent_open_editor_label),
            value = stringResource(if (needsSetup) R.string.agent_needs_setup else R.string.agent_open_editor_value),
            onClick = if (needsSetup) null else { { editorOpen = true } },
        )
    }

    editing?.let { field ->
        val (title, initial, keyboard) = when (field) {
            AgentTextField.URL -> Triple(R.string.agent_server_url_label, url, KeyboardType.Uri)
            AgentTextField.TOKEN -> Triple(R.string.agent_token_label, token, KeyboardType.Password)
        }
        var text by remember(field) { mutableStateOf(initial) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(title)) },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard))
            },
            confirmButton = {
                TextButton(onClick = {
                    when (field) {
                        AgentTextField.URL -> preferences.setAgentServerUrl(text)
                        AgentTextField.TOKEN -> preferences.setAgentToken(text)
                    }
                    editing = null
                    version++
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    if (editorOpen) {
        AgentProfilesDialog(
            client = AgentSettingsClient(url, token, preferences.getAvanegarDeviceName()),
            preferences = preferences,
            onDismiss = { editorOpen = false },
        )
    }
}

/** Everything the editor loaded from the server in one go. */
private class AgentData(
    val schema: AgentSchema,
    val schemaSource: SchemaSource,
    val scenarios: List<AgentScenario>,
    val profiles: List<AgentProfileSummary>,
    val activeId: String?,
)

@Composable
private fun AgentProfilesDialog(client: AgentSettingsClient, preferences: AppPreferences, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf<AgentData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var openProfile by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        error = null
        val result = withContext(Dispatchers.IO) { runCatching { load(client, preferences) } }
        result.onSuccess { data = it }.onFailure { error = it.message ?: it.javaClass.simpleName }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            val current = data
            val profile = openProfile
            when {
                current != null && profile != null -> AgentProfileEditor(
                    client = client,
                    data = current,
                    initial = profile,
                    onClose = { openProfile = null; reload++ },
                )
                else -> Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agent_profiles_title), style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.agent_close)) }
                    }
                    Text(stringResource(R.string.agent_profiles_source_note), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    error?.let {
                        Text(stringResource(R.string.agent_load_failed, it), color = MaterialTheme.colorScheme.error)
                        OutlinedButton(onClick = { reload++ }) { Text(stringResource(R.string.agent_retry)) }
                    }
                    if (current == null && error == null) CircularProgressIndicator()
                    current?.let { d ->
                        if (d.schemaSource != SchemaSource.SERVER) SchemaSourceNote(d.schemaSource)
                        d.profiles.forEach { p ->
                            ProfileRow(p, active = p.id == d.activeId, enabled = !busy) {
                                busy = true
                                scope.launch {
                                    val loaded = withContext(Dispatchers.IO) { runCatching { client.profile(p.id) } }
                                    busy = false
                                    loaded.onSuccess { openProfile = it }.onFailure { error = it.message }
                                }
                            }
                            HorizontalDivider()
                        }
                        if (d.profiles.isEmpty()) Text(stringResource(R.string.agent_no_profiles))
                        OutlinedButton(onClick = { openProfile = JSONObject().put("id", "").put("name", "") }) {
                            Text(stringResource(R.string.agent_new_profile))
                        }
                    }
                }
            }
        }
    }
}

private fun load(client: AgentSettingsClient, preferences: AppPreferences): AgentData {
    val raw = runCatching { client.rawSchema() }.getOrNull()
    // A schema with no field this build can edit (e.g. the server's early form-key list) is not used.
    fun usable(s: AgentSchema?) = s?.takeIf { it.fields.any { f -> f.type != AgentFieldType.UNKNOWN } }
    val fromServer = usable(raw?.let { runCatching { AgentSchema.parse(it) }.getOrNull() })
    val (schema, source) = when {
        fromServer != null -> {
            preferences.setAgentSchemaCache(raw)
            fromServer to SchemaSource.SERVER
        }
        else -> usable(preferences.getAgentSchemaCache()?.let { cached -> runCatching { AgentSchema.parse(cached) }.getOrNull() })
            ?.let { it to SchemaSource.CACHE }
            ?: (AgentSchema.parse(AgentSchemaFallback.JSON) to SchemaSource.BUILT_IN)
    }
    // The profile list is the call that must work: without it there is nothing to show, so its error stands.
    val profiles = client.profiles()
    val activeId = runCatching { client.activeProfileId() }.getOrNull()
    // The phone answers calls by the ACTIVE profile even when this screen is closed, so keep a copy.
    activeId?.let { id -> runCatching { client.profile(id) }.getOrNull()?.let { preferences.setSecretaryProfileCache(it.toString()) } }
    return AgentData(schema, source, schema.scenarios.ifEmpty { runCatching { client.scenarios() }.getOrDefault(emptyList()) }, profiles,
        activeId)
}

@Composable
private fun SchemaSourceNote(source: SchemaSource) {
    Text(
        stringResource(if (source == SchemaSource.CACHE) R.string.agent_schema_cached else R.string.agent_schema_builtin),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun ProfileRow(p: AgentProfileSummary, active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(p.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (active) Text(stringResource(R.string.agent_active_badge), color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold)
        }
        val sub = listOfNotNull(p.scenario, p.updatedAt).joinToString(" · ")
        if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AgentProfileEditor(client: AgentSettingsClient, data: AgentData, initial: JSONObject, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var profile by remember { mutableStateOf(initial) }
    var baseline by remember { mutableStateOf(initial.optString("updated_at").ifEmpty { null }) }
    var status by remember { mutableStateOf<String?>(null) }
    var fieldErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var conflict by remember { mutableStateOf<JSONObject?>(null) }
    var saving by remember { mutableStateOf(false) }
    val isNew = initial.optString("id").isEmpty()
    var newId by remember { mutableStateOf("") }
    val overrides = AgentProfiles.overrides(profile)

    val savedText = stringResource(R.string.agent_saved)
    val activeText = stringResource(R.string.agent_now_active)
    val invalidText = stringResource(R.string.agent_invalid)
    val failedFormat = stringResource(R.string.agent_save_failed)

    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(profile.optString("name").ifEmpty { stringResource(R.string.agent_new_profile) },
                style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text(stringResource(R.string.agent_back)) }
        }
        if (data.schemaSource != SchemaSource.SERVER) SchemaSourceNote(data.schemaSource)
        if (isNew) {
            OutlinedTextField(value = newId, onValueChange = { newId = it.lowercase(Locale.ROOT).filter { c -> c.isLetterOrDigit() || c == '_' || c == '-' }.take(40) },
                label = { Text(stringResource(R.string.agent_profile_id_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }

        if (data.scenarios.isNotEmpty()) {
            val currentScenario = data.scenarios.firstOrNull { it.id == profile.optString(AgentProfiles.SCENARIO) }
            LabeledDropdown(
                label = stringResource(R.string.agent_scenario_label),
                current = currentScenario?.label ?: profile.optString(AgentProfiles.SCENARIO).ifEmpty { "—" },
                options = data.scenarios.map { it.id to it.label },
                onPick = { id -> data.scenarios.firstOrNull { it.id == id }?.let { profile = AgentProfiles.applyScenario(profile, it, data.schema) } },
            )
            if (overrides.isNotEmpty()) Text(stringResource(R.string.agent_custom_count, overrides.size),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        data.schema.fieldsByGroup().forEach { (group, fields) ->
            val shown = fields.filter { it.isVisible(profile) }
            if (shown.isEmpty()) return@forEach
            Text(group.label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            shown.forEach { f ->
                FieldEditor(f, profile, custom = f.key in overrides, error = fieldErrors[f.key]) { v ->
                    profile = AgentProfiles.edit(profile, f.key, v)
                    fieldErrors = fieldErrors - f.key
                }
            }
            HorizontalDivider()
        }

        status?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !saving && (!isNew || newId.isNotEmpty()), onClick = {
                val local = data.schema.fields.mapNotNull { f -> f.validate(JsonPath.get(profile, f.key))?.takeIf { JsonPath.has(profile, f.key) }?.let { f.key to it } }.toMap()
                if (local.isNotEmpty()) { fieldErrors = local; status = invalidText; return@Button }
                val id = if (isNew) newId else profile.optString("id")
                saving = true
                scope.launch {
                    val r = withContext(Dispatchers.IO) { client.saveProfile(id, profile, baseline) }
                    saving = false
                    when (r) {
                        is AgentSettingsClient.SaveResult.Saved -> {
                            profile = r.profile; baseline = r.profile.optString("updated_at").ifEmpty { null }
                            if (id == data.activeId) AppPreferences(context).setSecretaryProfileCache(r.profile.toString())
                            fieldErrors = emptyMap(); status = savedText
                        }
                        is AgentSettingsClient.SaveResult.Conflict -> conflict = r.current ?: JSONObject()
                        is AgentSettingsClient.SaveResult.Invalid -> { fieldErrors = r.errors.toMap(); status = invalidText }
                        is AgentSettingsClient.SaveResult.Failed -> status = String.format(failedFormat, r.reason)
                    }
                }
            }) { Text(stringResource(R.string.agent_save)) }
            if (!isNew) OutlinedButton(enabled = !saving, onClick = {
                val id = profile.optString("id")
                scope.launch {
                    status = withContext(Dispatchers.IO) {
                        runCatching { client.setActiveProfile(id) }.fold({ activeText }, { String.format(failedFormat, it.message.orEmpty()) })
                    }
                }
            }) { Text(stringResource(R.string.agent_make_active)) }
        }
        Spacer(Modifier.padding(bottom = 24.dp))
    }

    conflict?.let { server ->
        AlertDialog(
            onDismissRequest = { conflict = null },
            title = { Text(stringResource(R.string.agent_conflict_title)) },
            text = { Text(stringResource(R.string.agent_conflict_body)) },
            confirmButton = {
                TextButton(onClick = {
                    // Take the server's copy: the safe default, nothing on the server is lost.
                    if (server.has("id")) { profile = server; baseline = server.optString("updated_at").ifEmpty { null } }
                    conflict = null
                }) { Text(stringResource(R.string.agent_conflict_take_server)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    // Keep my edits and save again over the newer copy, on purpose.
                    baseline = server.optString("updated_at").ifEmpty { null }
                    conflict = null
                }) { Text(stringResource(R.string.agent_conflict_keep_mine)) }
            },
        )
    }
}

@Composable
private fun FieldEditor(f: AgentField, profile: JSONObject, custom: Boolean, error: String?, onChange: (Any?) -> Unit) {
    val value = JsonPath.get(profile, f.key)
    val label = if (custom) f.label + " ✎" else f.label
    Column(Modifier.fillMaxWidth()) {
        when (f.type) {
            AgentFieldType.ENUM -> {
                val cur = value?.toString().orEmpty()
                val opts = f.options.map { it.value to (it.label + (it.note?.let { n -> " — $n" } ?: "")) }
                LabeledDropdown(label, f.options.firstOrNull { it.value == cur }?.label ?: cur.ifEmpty { "—" },
                    if (cur.isEmpty() || opts.any { it.first == cur }) opts else opts + (cur to cur)) { onChange(it) }
            }
            AgentFieldType.BOOL -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, modifier = Modifier.weight(1f))
                Switch(checked = value == true, onCheckedChange = { onChange(it) })
            }
            AgentFieldType.NUMBER -> {
                val n = (value as? Number)?.toDouble()
                if (f.min != null && f.max != null && f.max > f.min) {
                    val step = f.step?.takeIf { it > 0 }
                    val steps = step?.let { (((f.max - f.min) / it).roundToInt() - 1).coerceIn(0, 200) } ?: 0
                    Text("$label: " + (n?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"))
                    Slider(
                        value = (n ?: f.min).toFloat().coerceIn(f.min.toFloat(), f.max.toFloat()),
                        onValueChange = { v ->
                            val snapped = step?.let { s -> f.min + ((v - f.min) / s).roundToInt() * s } ?: v.toDouble()
                            onChange(String.format(Locale.ROOT, "%.4f", snapped).toDouble())
                        },
                        valueRange = f.min.toFloat()..f.max.toFloat(),
                        steps = steps,
                    )
                } else {
                    NumberField(label, n?.toString().orEmpty()) { onChange(it.toDoubleOrNull()) }
                }
            }
            AgentFieldType.INT -> NumberField(label, (value as? Number)?.toLong()?.toString().orEmpty()) { onChange(it.toLongOrNull()) }
            AgentFieldType.TEXT -> OutlinedTextField(value = value?.toString().orEmpty(), onValueChange = { onChange(it) },
                label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            AgentFieldType.TEXTAREA -> OutlinedTextField(value = value?.toString().orEmpty(), onValueChange = { onChange(it) },
                label = { Text(label) }, minLines = 3, modifier = Modifier.fillMaxWidth())
            AgentFieldType.TEXT_LIST -> {
                val arr = value as? JSONArray
                val text = if (arr != null) (0 until arr.length()).joinToString("\n") { arr.optString(it) } else value?.toString().orEmpty()
                OutlinedTextField(value = text, onValueChange = { t -> onChange(JSONArray(t.split('\n'))) },
                    label = { Text(label) }, minLines = 2, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.agent_one_per_line)) })
            }
            AgentFieldType.UNKNOWN -> Text("$label: ${value ?: "—"}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        f.help?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun NumberField(label: String, text: String, onText: (String) -> Unit) {
    // Keep what is being typed ("1." is not yet a number) unless the value changed from outside, e.g. a scenario.
    var draft by remember { mutableStateOf(text) }
    if (draft.toDoubleOrNull() != text.toDoubleOrNull()) draft = text
    OutlinedTextField(value = draft, onValueChange = { draft = it; onText(it) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun LabeledDropdown(label: String, current: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                Text(current, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(4.dp))
                Text("▾")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onPick(value) })
                }
            }
        }
    }
}
