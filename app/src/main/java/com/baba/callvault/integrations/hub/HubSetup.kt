/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import com.baba.callvault.data.audio.EffectiveBitRate
import com.baba.callvault.integrations.scrcpy.AUDIO_BIT_RATE_OPTIONS
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The company's phone setup, decided once on the hub dashboard («تنظیمات گوشی‌ها») and applied here
 * by itself, so a new employee only scans the QR and taps "Allow all".
 *
 * [claim] trades the single-use code from the QR for this phone's own key. [refresh] reads
 * GET /v1/device/setup and writes it into the app's settings; it runs right after pairing and on
 * every hub sync, so a change on the dashboard reaches every phone without a second scan. The hub is
 * the single source of truth: a value the hub does not send is left as the user set it.
 */
object HubSetup {
    private const val TAG = "CV:HubSetup"

    /** POST /v1/pair/claim. Returns the device key; throws IOException with the hub's reason. */
    fun claim(url: String, code: String): String {
        val body = JSONObject().put("code", code).toString().toByteArray()
        val conn = (URL(url.trimEnd('/') + "/v1/pair/claim").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body) }
            val code2 = conn.responseCode
            val text = (if (code2 >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code2 !in 200..299) {
                val reason = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                throw IOException(reason.ifEmpty { "HTTP $code2" })
            }
            val key = JSONObject(text).getString("key")
            if (!HubClient.isHubToken(key)) throw IOException("hub returned no device key")
            return key
        } finally {
            conn.disconnect()
        }
    }

    /** Reads the company's setup for this phone and applies it. Returns false when it could not. */
    fun refresh(context: Context): Boolean {
        val prefs = AppPreferences(context)
        val url = prefs.getAvanegarServerUrl()
        val key = prefs.getAvanegarDeviceKey()
        if (url.isEmpty() || !HubClient.isHubToken(key)) return false
        return runCatching {
            val conn = (URL(url.trimEnd('/') + "/v1/device/setup").openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                val setup = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                apply(prefs, setup)
                // Watched folders of past recordings: network and scan interval come from the company.
                WatchedFolders.applySetup(context, setup.optString("import_network").ifBlank { null },
                    setup.optInt("import_scan_hours", 0).takeIf { it > 0 })
                // Who makes the text (Avanegar or this phone), and whether the audio goes up at all.
                HubStt.applySetup(context, setup.optString("stt_engine").ifBlank { null },
                    if (setup.has("upload_audio")) setup.optBoolean("upload_audio", true) else null)
            } finally {
                conn.disconnect()
            }
        }.onFailure { AppLogger.w(TAG, "Setup not applied: ${it.message}") }.isSuccess
    }

    internal fun apply(prefs: AppPreferences, s: JSONObject) {
        fun bool(name: String, set: (Boolean) -> Unit) { if (s.has(name)) set(s.getBoolean(name)) }
        s.optString("device_name").takeIf { it.isNotBlank() }?.let(prefs::setAvanegarDeviceName)
        s.optJSONArray("sim_numbers")?.let { a ->
            if (a.length() > 0) prefs.setAvanegarSimNumbers((0 until a.length()).joinToString(",") { a.getString(it) })
        }
        bool("upload_enabled", prefs::setAvanegarUploadEnabled)
        bool("upload_wifi_only", prefs::setAvanegarWifiOnly)
        bool("record_incoming", prefs::setAutoRecordIncomingEnabled)
        bool("record_outgoing", prefs::setAutoRecordOutgoingEnabled)
        bool("record_voip", prefs::setVoipRecordingEnabled)
        bool("sms_gateway", prefs::setSmsGatewayEnabled)
        s.optString("device_role").takeIf { it.isNotBlank() }?.let(prefs::setHubDeviceRole)
        if (s.has("user_name")) prefs.setHubUserName(s.optString("user_name").takeIf { it.isNotBlank() && it != "null" })
        if (s.has("user_role")) prefs.setHubUserRole(s.optString("user_role").takeIf { it.isNotBlank() && it != "null" })
        // Recording quality from the company (SSOT). Only values the app offers are accepted.
        s.optString("audio_codec").takeIf { c -> ScrcpyAudioCodec.entries.any { it.cliKey == c } }?.let(prefs::setAudioCodec)
        s.optInt("audio_bitrate", 0).takeIf { it in AUDIO_BIT_RATE_OPTIONS }?.let(prefs::setAudioBitRate)
        s.optInt("dual_min_bitrate", 0).takeIf { it > 0 }?.let { prefs.setDualMinBitRate(EffectiveBitRate.clampFloor(it)) }
        s.optString("secretary_voice").takeIf { it.isNotBlank() }?.let(prefs::setSecretaryVoice)
        // When the phone answers for the secretary (modes, rings, work hours, never-answer list): the
        // company's choice reaches a new phone with the same QR scan. Stored where auto-answer reads it.
        s.optJSONObject("secretary")?.let { sec ->
            prefs.setSecretaryProfileCache(sec.toString())
            sec.optString("audio_route").takeIf { it.startsWith("in_call") }?.let(prefs::setSecretaryAudioRoute)
            // The dashboard value is the company DEFAULT: applied when the manager changes it, not on
            // every sync, so the user's last choice on the phone is remembered (Siax, 7 Dec 2026).
            if (sec.has("listen_on_speaker")) {
                val hub = sec.optBoolean("listen_on_speaker")
                if (prefs.getSecretaryListenHubLast() != hub.toString()) {
                    prefs.setSecretaryListenOnSpeaker(hub)
                    prefs.setSecretaryListenHubLast(hub.toString())
                }
            }
        }
        AppLogger.i(TAG, "Company phone setup applied")
    }
}
