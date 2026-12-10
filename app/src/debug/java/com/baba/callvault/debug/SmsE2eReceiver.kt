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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.sms.SmsGateway

/**
 * Debug only: points the app at a test hub and turns the SIM gateway on, for the two-emulator SMS
 * test (scripts/emulator-sms-two.sh):
 *   adb shell am broadcast -n com.baba.callvault/com.baba.callvault.debug.SmsE2eReceiver \
 *     -a com.baba.callvault.debug.SMS_E2E --es url http://10.0.2.2:8765 --es key hdv_test
 */
class SmsE2eReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = AppPreferences(context)
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarServerUrl(it) }
        intent.getStringExtra("key")?.takeIf { it.isNotBlank() }?.let { prefs.setAvanegarDeviceKey(it) }
        prefs.setAvanegarUploadEnabled(true)
        prefs.setSmsGatewayEnabled(true)
        SmsGateway.apply(context)
        SmsGateway.runNow(context)
        resultData = if (SmsGateway.client(context) != null) "ready" else "not-ready"
    }
}
