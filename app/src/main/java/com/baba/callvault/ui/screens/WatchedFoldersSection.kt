/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.R
import com.baba.callvault.integrations.hub.WatchedFolders
import java.util.concurrent.TimeUnit

/** "From" presets instead of typing a date: 0 = every file in the folder. */
private val FROM_DAYS = listOf(0, 30, 90, 180, 365)

/**
 * Folders of past recordings (Samsung's own call recorder, or a folder made for Hamdabir). Each is
 * picked once; the phone then scans it on the company's schedule and sends every file the company
 * does not already have (same content = same SHA-256, whatever the name).
 */
@Composable
internal fun WatchedFoldersSection(expanded: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var pickingFromFor by remember { mutableStateOf<String?>(null) }
    var choosingNetwork by remember { mutableStateOf(false) }
    var choosingHours by remember { mutableStateOf(false) }

    val folders = remember(version) { WatchedFolders.folders(context) }
    val network = remember(version) { WatchedFolders.network(context) }
    val hours = remember(version) { WatchedFolders.scanHours(context) }
    val counts = remember(version) { WatchedFolders.counts(context) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            WatchedFolders.add(context, uri)
            version++
        }
    }

    SettingsSection(
        title = stringResource(R.string.watched_title),
        expanded = expanded,
        onToggle = onToggle,
        help = stringResource(R.string.watched_help),
    ) {
        folders.forEach { f ->
            val name = remember(f.uri) { DocumentFile.fromTreeUri(context, Uri.parse(f.uri))?.name ?: f.uri }
            NavigationRow(
                icon = Icons.Filled.Folder,
                label = name,
                value = fromLabel(f.fromMs),
                supporting = stringResource(R.string.watched_folder_tap),
                onClick = { pickingFromFor = f.uri },
            )
        }
        NavigationRow(
            icon = Icons.Filled.CreateNewFolder,
            label = stringResource(R.string.watched_add),
            value = stringResource(R.string.watched_add_hint),
            onClick = { picker.launch(null) },
        )
        NavigationRow(
            icon = Icons.Filled.Wifi,
            label = stringResource(R.string.watched_network),
            value = networkLabel(network),
            onClick = { choosingNetwork = true },
        )
        NavigationRow(
            icon = Icons.Filled.Schedule,
            label = stringResource(R.string.watched_hours),
            value = stringResource(R.string.watched_hours_value, hours),
            onClick = { choosingHours = true },
        )
        NavigationRow(
            icon = Icons.Filled.Refresh,
            label = stringResource(R.string.watched_scan_now),
            value = stringResource(
                R.string.watched_counts,
                counts[WatchedFolders.State.SENT] ?: 0,
                counts[WatchedFolders.State.DUPLICATE] ?: 0,
                counts[WatchedFolders.State.FAILED] ?: 0,
            ),
            showChevron = false,
            onClick = if (folders.isEmpty()) null else { { WatchedFolders.scanNow(context); version++ } },
        )
    }

    pickingFromFor?.let { uri ->
        val current = folders.firstOrNull { it.uri == uri }?.fromMs ?: 0
        Choice(
            title = stringResource(R.string.watched_from_title),
            options = FROM_DAYS.map { days -> days to fromDaysLabel(days) },
            selected = FROM_DAYS.minByOrNull { kotlin.math.abs(fromMsFor(it) - current) } ?: 0,
            onPick = { days -> WatchedFolders.setFrom(context, uri, fromMsFor(days)); pickingFromFor = null; version++ },
            onDismiss = { pickingFromFor = null },
            extra = {
                TextButton(onClick = { WatchedFolders.remove(context, uri); pickingFromFor = null; version++ }) {
                    Text(stringResource(R.string.watched_remove))
                }
            },
        )
    }
    if (choosingNetwork) {
        Choice(
            title = stringResource(R.string.watched_network),
            options = WatchedFolders.Network.entries.map { it to networkLabel(it) },
            selected = network,
            onPick = { WatchedFolders.setNetwork(context, it); choosingNetwork = false; version++ },
            onDismiss = { choosingNetwork = false },
        )
    }
    if (choosingHours) {
        Choice(
            title = stringResource(R.string.watched_hours),
            options = WatchedFolders.SCAN_HOURS.map { it to stringResource(R.string.watched_hours_value, it) },
            selected = hours,
            onPick = { WatchedFolders.setScanHours(context, it); choosingHours = false; version++ },
            onDismiss = { choosingHours = false },
        )
    }
}

private fun fromMsFor(days: Int): Long =
    if (days == 0) 0 else System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())

@Composable
private fun fromLabel(fromMs: Long): String {
    if (fromMs <= 0) return stringResource(R.string.watched_from_all)
    val days = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis() - fromMs).toInt()
    return fromDaysLabel(FROM_DAYS.filter { it > 0 }.minByOrNull { kotlin.math.abs(it - days) } ?: days)
}

@Composable
private fun fromDaysLabel(days: Int): String =
    if (days == 0) stringResource(R.string.watched_from_all) else stringResource(R.string.watched_from_days, days)

@Composable
private fun networkLabel(n: WatchedFolders.Network): String = stringResource(
    when (n) {
        WatchedFolders.Network.ANY -> R.string.watched_network_any
        WatchedFolders.Network.WIFI -> R.string.watched_network_wifi
        WatchedFolders.Network.WIFI_CHARGING -> R.string.watched_network_wifi_charging
    }
)

@Composable
private fun <T> Choice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
    extra: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onPick(value) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == selected, onClick = { onPick(value) })
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
        dismissButton = extra,
    )
}
