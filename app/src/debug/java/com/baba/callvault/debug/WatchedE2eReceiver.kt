/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.WatchedFolders
import java.io.File

/**
 * Debug only: points the app at a test hub and watches a plain folder of fake recordings, for the
 * watched-folder test (scripts/emulator-watched-folders.sh). A real user's folder is a SAF tree
 * picked by tap; this test cannot tap the system picker, so it passes the app's own internal files folder
 * (filled with `run-as`: shell may not write Android/data on every image).
 *   adb shell am broadcast -n com.baba.callvault/com.baba.callvault.debug.WatchedE2eReceiver \
 *     -a com.baba.callvault.debug.WATCHED_E2E --es url http://10.0.2.2:8766 --es key hdv_test --es dir WatchedE2E
 * --es action scan only runs another scan.
 */
class WatchedE2eReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getStringExtra("action") == "scan") {
            WatchedFolders.scanNow(context)
            resultData = "scanning"
            return
        }
        val prefs = AppPreferences(context)
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarServerUrl(it) }
        intent.getStringExtra("key")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarDeviceKey(it) }
        prefs.setAvanegarUploadEnabled(true)
        // Folder name only (letters, digits, - and _): a value like "../x" must not leave filesDir.
        val name = intent.getStringExtra("dir")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,40}")) } ?: "WatchedE2E"
        val dir = File(context.filesDir, name)
        dir.mkdirs()
        WatchedFolders.add(context, Uri.fromFile(dir))
        resultData = "watching ${dir.absolutePath}"
    }
}
