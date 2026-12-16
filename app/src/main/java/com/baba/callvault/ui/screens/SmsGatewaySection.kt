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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.Hub
import com.baba.callvault.integrations.sms.SmsGateway
import com.baba.callvault.integrations.sms.SmsStore

/**
 * The SIM gateway switch. What to send, to whom and when is decided on the hub (the dashboard); the
 * phone only sends within the SIM limits and shows here what the hub last said.
 */
@Composable
internal fun SmsGatewaySection(preferences: AppPreferences, expanded: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val enabled = remember(version) { preferences.isSmsGatewayEnabled() }
    val hubOn = remember(version) { Hub.isOn(context) }
    val granted = remember(version) { SmsGateway.hasPermissions(context) }
    val store = remember { SmsStore(context) }
    val config = remember(version) { store.config() }
    val sentToday = remember(version) { store.sentToday() }

    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        version++
        SmsGateway.apply(context)
    }

    SettingsSection(title = stringResource(R.string.sms_section_title), expanded = expanded, onToggle = onToggle) {
        SettingsToggleRow(
            label = stringResource(R.string.sms_enable_label),
            checked = enabled,
            enabled = hubOn,
            icon = Icons.Filled.Sms,
            description = stringResource(if (hubOn) R.string.sms_enable_desc else R.string.sms_needs_hub),
            onCheckedChange = { on ->
                preferences.setSmsGatewayEnabled(on)
                version++
                if (on && !SmsGateway.hasPermissions(context)) askPermissions.launch(SmsGateway.PERMISSIONS)
                else SmsGateway.apply(context)
            },
        )
        if (enabled) {
            val status = when {
                !granted -> stringResource(R.string.sms_status_no_permission)
                config == null -> stringResource(R.string.sms_status_waiting)
                !config.enabled -> stringResource(R.string.sms_status_hub_off)
                config.dryRun -> stringResource(R.string.sms_status_dry_run, sentToday, config.totalDailyCap)
                else -> stringResource(R.string.sms_status_live, sentToday, config.totalDailyCap)
            }
            NavigationRow(
                icon = Icons.Filled.Info,
                label = stringResource(R.string.sms_status_label),
                value = status,
                supporting = stringResource(R.string.sms_rules_hint),
                onClick = if (!granted) { { askPermissions.launch(SmsGateway.PERMISSIONS) } } else { { SmsGateway.runNow(context); version++ } },
                showChevron = !granted,
            )
        }
    }
}
