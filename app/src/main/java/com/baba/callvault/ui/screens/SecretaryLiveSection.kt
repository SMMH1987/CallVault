/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.secretary.AudioRoute
import com.baba.callvault.integrations.secretary.LiveSecretary
import com.baba.callvault.integrations.secretary.SecretaryEngine
import com.baba.callvault.integrations.secretary.SecretaryHubClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The live secretary: audio source, voice, a test conversation and, while it runs, the live
 * transcript with one large «من ادامه می‌دهم» button (warm transfer: the secretary says one line,
 * then the call is the employee's). What the secretary knows and says is set on the hub dashboard.
 */
@Composable
internal fun SecretaryLiveSection(preferences: AppPreferences, expanded: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    val ui by LiveSecretary.ui.collectAsState()
    var route by remember { mutableStateOf(AudioRoute.fromKey(preferences.getSecretaryAudioRoute())) }
    var voice by remember { mutableStateOf(preferences.getSecretaryVoice()) }
    var voices by remember { mutableStateOf<List<SecretaryHubClient.Voice>?>(null) }
    var voiceMenu by remember { mutableStateOf(false) }
    val hubReady = remember { LiveSecretary.hubClient(context) != null }

    LaunchedEffect(expanded) {
        if (expanded && voices == null && hubReady) {
            voices = withContext(Dispatchers.IO) {
                runCatching { LiveSecretary.hubClient(context)?.voices()?.second }.getOrNull().orEmpty()
            }
        }
    }

    fun startNow() = LiveSecretary.start(context, route, voice.ifBlank { null })
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) startNow() }

    SettingsSection(title = stringResource(R.string.secl_title), expanded = expanded, onToggle = onToggle,
        help = stringResource(R.string.secl_help)) {
        if (ui.running || ui.starting || ui.state.lines.isNotEmpty()) {
            LiveConversation(ui)
            return@SettingsSection
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.secl_route_label), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary)
            AudioRoute.entries.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { route = r; preferences.setSecretaryAudioRoute(r.key) }
                        .padding(vertical = 4.dp)) {
                    RadioButton(selected = route == r, onClick = { route = r; preferences.setSecretaryAudioRoute(r.key) })
                    Column {
                        Text(stringResource(routeLabel(r)), style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(routeDesc(r)), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            // Hear the call in the room while the secretary holds it. The hub setting (listen_on_speaker)
            // overwrites this on the next sync; the in-call button changes it for one call only.
            var listen by remember { mutableStateOf(preferences.isSecretaryListenOnSpeaker()) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                .clickable { listen = !listen; preferences.setSecretaryListenOnSpeaker(listen) }) {
                Text(stringResource(R.string.secl_listen_speaker), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f))
                Switch(checked = listen, onCheckedChange = { listen = it; preferences.setSecretaryListenOnSpeaker(it) })
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.secl_voice_label), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary)
            Box {
                OutlinedButton(onClick = { voiceMenu = true }, enabled = !voices.isNullOrEmpty()) {
                    Text(when {
                        voice.isNotBlank() -> voices?.firstOrNull { it.id == voice }?.label ?: voice
                        voices != null && voices!!.isEmpty() -> stringResource(R.string.secl_voice_none)
                        else -> stringResource(R.string.secl_voice_default)
                    })
                }
                DropdownMenu(expanded = voiceMenu, onDismissRequest = { voiceMenu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.secl_voice_default)) },
                        onClick = { voice = ""; preferences.setSecretaryVoice(""); voiceMenu = false })
                    voices.orEmpty().forEach { v ->
                        DropdownMenuItem(text = { Text(v.label + (v.gender?.let { " · $it" } ?: "")) },
                            onClick = { voice = v.id; preferences.setSecretaryVoice(v.id); voiceMenu = false })
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            LiveSecretary.friendly(ui.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (!hubReady) Text(stringResource(R.string.secl_needs_hub), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
            Button(enabled = hubReady, modifier = Modifier.fillMaxWidth(), onClick = {
                val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (route != AudioRoute.IN_CALL_DIRECT && !mic) askMic.launch(Manifest.permission.RECORD_AUDIO) else startNow()
            }) { Text(stringResource(R.string.secl_start)) }
            // Auto-answer (after N rings, off hours ...) needs this runtime permission; without it the
            // secretary only starts when tapped. Shown until granted.
            var canAnswer by remember { mutableStateOf(
                ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) }
            val askAnswer = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> canAnswer = ok }
            Spacer(Modifier.height(8.dp))
            if (canAnswer) Text(stringResource(R.string.secl_auto_answer_ready), style = MaterialTheme.typography.bodySmall)
            else OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { askAnswer.launch(Manifest.permission.ANSWER_PHONE_CALLS) }) {
                Text(stringResource(R.string.secl_auto_answer_allow))
            }
            InternetCheck(hubReady)
        }
    }
}

@Composable
private fun LiveConversation(ui: LiveSecretary.Ui) {
    val s = ui.state
    val scroll = rememberScrollState()
    LaunchedEffect(s.lines.size, s.partial) { scroll.animateScrollTo(scroll.maxValue) }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (ui.starting || s.phase == SecretaryEngine.Phase.THINKING) {
                CircularProgressIndicator(Modifier.padding(end = 8.dp).height(18.dp), strokeWidth = 2.dp)
            }
            Text(if (ui.starting) stringResource(R.string.secl_starting) else stringResource(phaseLabel(s.phase)),
                fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            s.lines.forEach { line -> Bubble(line) }
            if (s.partial.isNotBlank()) Text(s.partial, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        LiveSecretary.friendly(ui.error ?: s.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (ui.running) {
            Button(onClick = { LiveSecretary.takeover() }, modifier = Modifier.fillMaxWidth().height(64.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)) {
                Text(stringResource(R.string.secl_takeover), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            // In a real call: the microphone stays muted; this only lets the room hear both sides.
            if (ui.route.inCall) OutlinedButton(onClick = { LiveSecretary.setSpeaker(!ui.speaker) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (ui.speaker) R.string.secl_speaker_off else R.string.secl_speaker_on))
            }
        }
        OutlinedButton(onClick = { LiveSecretary.hangup() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.secl_end))
        }
    }
}

@Composable
private fun Bubble(line: SecretaryEngine.Line) {
    val (who, color) = when (line.speaker) {
        SecretaryEngine.Speaker.AGENT -> R.string.secl_you_agent to MaterialTheme.colorScheme.primaryContainer
        SecretaryEngine.Speaker.CUSTOMER -> R.string.secl_you_customer to MaterialTheme.colorScheme.surfaceVariant
        SecretaryEngine.Speaker.EMPLOYEE -> R.string.secl_you_employee to MaterialTheme.colorScheme.tertiaryContainer
    }
    Column(Modifier.fillMaxWidth().background(color, RoundedCornerShape(10.dp)).padding(8.dp)) {
        Text(stringResource(who), style = MaterialTheme.typography.labelSmall)
        Text(line.text, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun routeLabel(r: AudioRoute) = when (r) {
    AudioRoute.SPEAKER_TEST -> R.string.secl_route_speaker_test
    AudioRoute.IN_CALL_DIRECT -> R.string.secl_route_in_call_direct
    AudioRoute.IN_CALL_SPEAKERPHONE -> R.string.secl_route_in_call_speakerphone
}

private fun routeDesc(r: AudioRoute) = when (r) {
    AudioRoute.SPEAKER_TEST -> R.string.secl_route_speaker_test_desc
    AudioRoute.IN_CALL_DIRECT -> R.string.secl_route_in_call_direct_desc
    AudioRoute.IN_CALL_SPEAKERPHONE -> R.string.secl_route_in_call_speakerphone_desc
}

private fun phaseLabel(p: SecretaryEngine.Phase) = when (p) {
    SecretaryEngine.Phase.IDLE, SecretaryEngine.Phase.GREETING -> R.string.secl_phase_greeting
    SecretaryEngine.Phase.LISTENING -> R.string.secl_phase_listening
    SecretaryEngine.Phase.THINKING -> R.string.secl_phase_thinking
    SecretaryEngine.Phase.SPEAKING -> R.string.secl_phase_speaking
    SecretaryEngine.Phase.CALLING_STAFF -> R.string.secl_phase_calling_staff
    SecretaryEngine.Phase.TRANSFERRED -> R.string.secl_phase_transferred
    SecretaryEngine.Phase.ENDED -> R.string.secl_phase_ended
}

/**
 * «سنجش اینترنت»: is this network good enough for the live secretary? Labels only on screen (no
 * server address or service name); the result is also kept on the hub.
 */
@Composable
private fun InternetCheck(hubReady: Boolean) {
    val context = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<com.baba.callvault.integrations.secretary.NetCheck.Result?>(null) }
    var run by remember { mutableStateOf(0) }
    LaunchedEffect(run) {
        if (run == 0) return@LaunchedEffect
        busy = true
        result = withContext(Dispatchers.IO) { runCatching { LiveSecretary.checkInternetNow(context) }.getOrNull() }
        busy = false
    }
    Spacer(Modifier.height(8.dp))
    OutlinedButton(enabled = hubReady && !busy, modifier = Modifier.fillMaxWidth(), onClick = { run++ }) {
        if (busy) CircularProgressIndicator(Modifier.padding(end = 8.dp).height(16.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.secl_net_check))
    }
    result?.let { r ->
        val net = stringResource(when (r.network) {
            "wifi" -> R.string.secl_net_wifi; "cellular" -> R.string.secl_net_cellular
            "none" -> R.string.secl_net_none; else -> R.string.secl_net_other })
        val verdict = stringResource(when (r.verdict) {
            "good" -> R.string.secl_net_good; "slow" -> R.string.secl_net_slow; else -> R.string.secl_net_bad })
        val parts = buildList {
            add(net + (if (r.netId.isNotEmpty()) " (${r.netId})" else ""))
            if (r.vpn) add(stringResource(R.string.secl_net_vpn))
            r.upKbps?.let { add(stringResource(R.string.secl_net_up, it)) }
            r.hubRttMs?.let { add(stringResource(R.string.secl_net_rtt_hub, it)) }
            r.speechRttMs?.let { add(stringResource(R.string.secl_net_rtt_speech, it)) }
        }
        Text(verdict, fontWeight = FontWeight.SemiBold, color = when (r.verdict) {
            "good" -> MaterialTheme.colorScheme.primary; "slow" -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.error })
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
