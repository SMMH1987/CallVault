/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.HubCallLogWorker
import com.baba.callvault.integrations.hub.HubPairing
import com.baba.callvault.integrations.hub.HubSetup
import com.baba.callvault.integrations.hub.PairLink
import com.baba.callvault.system.AppLock
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opened by scanning the pairing QR the hub shows when a phone is added (`hamdabir://pair?...`).
 *
 * Its own small Activity, like [ShareImportActivity], so a scan never lands in the middle of
 * onboarding or opens a second copy of the app. Because any page or app can fire this link, three
 * guards stand before anything is written: [PairLink.parse] refuses non-HTTPS servers and anything
 * that is not a device key, the user sees the server's name and must confirm, and when the app lock
 * is on the confirmation also needs the fingerprint or screen lock. The key is never shown or logged.
 */
class PairActivity : AppCompatActivity() {

    // Registered as a field: an activity-result launcher must exist before the activity starts.
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { openApp() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pair = PairLink.parse(intent?.dataString)
        AppLogger.i(TAG, "Pair link received: valid=${pair != null}")
        val prefs = AppPreferences(this)
        setContent {
            val dark = when (prefs.getThemeMode()) {
                AppPreferences.ThemeMode.LIGHT -> false
                AppPreferences.ThemeMode.DARK -> true
                AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            CallVaultTheme(darkTheme = dark, dynamicColor = prefs.isDynamicColorEnabled()) {
                if (pair == null) {
                    AlertDialog(
                        onDismissRequest = ::finish,
                        title = { Text(stringResource(R.string.pair_title)) },
                        text = { Text(stringResource(R.string.pair_invalid)) },
                        confirmButton = { TextButton(onClick = ::finish) { Text(stringResource(android.R.string.ok)) } },
                    )
                } else {
                    val replacing = prefs.getAvanegarServerUrl().isNotEmpty()
                    AlertDialog(
                        onDismissRequest = ::finish,
                        title = { Text(stringResource(R.string.pair_title)) },
                        text = {
                            Text(stringResource(if (replacing) R.string.pair_body_replace else R.string.pair_body, pair.host))
                        },
                        confirmButton = { TextButton(onClick = { confirm(pair) }) { Text(stringResource(R.string.pair_confirm)) } },
                        dismissButton = { TextButton(onClick = ::finish) { Text(stringResource(android.R.string.cancel)) } },
                    )
                }
            }
        }
    }

    private fun confirm(pair: PairLink.Pair) {
        if (!AppLock.isEnabled(this)) return save(pair)
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = save(pair)
        }).authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.app_lock_prompt_title))
                .setAllowedAuthenticators(AppLock.allowedAuthenticators())
                .build()
        )
    }

    private fun save(pair: PairLink.Pair) {
        lifecycleScope.launch { finishPairing(pair) }
    }

    private suspend fun finishPairing(pair: PairLink.Pair) {
        // A code from the QR is traded for this phone's own key; an older key= link carries the key.
        val key = pair.key ?: runCatching { withContext(Dispatchers.IO) { HubSetup.claim(pair.url, pair.code!!) } }
            .getOrElse {
                AppLogger.w(TAG, "Pair code refused: ${it.message}")
                Toast.makeText(this@PairActivity, getString(R.string.pair_claim_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show()
                finish()
                return
            }
        val prefs = AppPreferences(this@PairActivity)
        prefs.setAvanegarServerUrl(pair.url)
        prefs.setAvanegarDeviceKey(key)
        prefs.setAvanegarUploadEnabled(true)
        // The company's settings (name, SIMs, what to record, upload rules...) come straight after.
        withContext(Dispatchers.IO) { HubSetup.refresh(this@PairActivity) }
        HubCallLogWorker.schedule(this@PairActivity)
        AppLogger.i(TAG, "Paired with hub ${pair.host}")
        // Straight on to every permission the hub features need, in one system dialog, so a new user
        // never has to find them one by one in Android's settings. Refusals are fine: the home card
        // shows what is still missing and offers the same button again.
        val missing = HubPairing.missingPermissions(this@PairActivity)
        if (missing.isEmpty()) openApp() else askPermissions.launch(missing.toTypedArray())
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private companion object {
        const val TAG = "CV:Pair"
    }
}
