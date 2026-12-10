/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.HubPairing
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand
import java.net.URI

/**
 * The setup card at the top of the app's home: the whole Hamdabir setup as at most two big buttons.
 *
 * 1. Not connected: «اتصال به همدبیر» scans the dashboard QR inside the app (a paste route sits below
 *    it for phones without Play services). No address, no key, nothing to type.
 * 2. Connected but permissions missing: one button asks for all of them in a single dialog; after
 *    Android stops asking (two refusals) the same button opens the app's permission page instead.
 * 3. All done: a single green line, so the card costs almost no space once it has done its job.
 *
 * It re-reads its state on every resume, because pairing and the permission page both happen in
 * another screen and the user comes back here.
 */
@Composable
internal fun HubConnectCard() {
    val context = LocalContext.current
    val brand = LocalCvBrand.current
    val prefs = remember { AppPreferences(context) }
    var version by remember { mutableIntStateOf(0) }
    var asked by remember { mutableIntStateOf(0) }
    var pasting by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { version++ }

    val paired = remember(version) { prefs.getAvanegarServerUrl().isNotEmpty() && prefs.getAvanegarDeviceKey().isNotEmpty() }
    val host = remember(version) { runCatching { URI(prefs.getAvanegarServerUrl()).host }.getOrNull().orEmpty() }
    val missing = remember(version) { HubPairing.missingPermissions(context) }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked++
        version++
    }

    val accent = if (paired && missing.isEmpty()) brand.success else MaterialTheme.colorScheme.primary
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)

    CvCard(color = tinted, contentPadding = PaddingValues(16.dp)) {
        when {
            !paired -> {
                HcTitle(stringResource(R.string.hub_connect_title))
                HcBody(stringResource(R.string.hub_connect_body))
                Spacer(Modifier.height(12.dp))
                HcButton(Icons.Filled.QrCodeScanner, stringResource(R.string.hub_connect_scan)) { HubPairing.scan(context) }
                TextButton(onClick = { pasting = true }) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.hub_connect_paste))
                }
            }
            missing.isNotEmpty() -> {
                HcTitle(stringResource(R.string.hub_connected_title, host))
                HcBody(stringResource(R.string.hub_permissions_body, missing.size))
                Spacer(Modifier.height(12.dp))
                HcButton(Icons.Filled.Security, stringResource(R.string.hub_permissions_grant)) {
                    // After the first round, whatever is still missing was refused; Android may no
                    // longer show its dialog, so the second tap goes straight to the permission page.
                    if (asked == 0) askPermissions.launch(missing.toTypedArray()) else HubPairing.openAppSettings(context)
                }
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = brand.success)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.hub_ready, host),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }

    if (pasting) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pasting = false },
            title = { Text(stringResource(R.string.hub_connect_paste)) },
            text = {
                Column {
                    Text(stringResource(R.string.hub_connect_paste_hint), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = { if (HubPairing.open(context, text)) pasting = false }) {
                    Text(stringResource(R.string.pair_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { pasting = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun HcTitle(text: String) = Text(
    text = text,
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold,
    color = MaterialTheme.colorScheme.onSurface,
)

@Composable
private fun HcBody(text: String) {
    Spacer(Modifier.height(4.dp))
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun HcButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        // Stated: M3's default container resolves to CoralDeep in this scheme (see HubScreen).
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
    ) {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(label, fontWeight = FontWeight.Bold)
    }
}
