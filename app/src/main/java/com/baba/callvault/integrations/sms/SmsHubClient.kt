/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * The SMS part of the Hamdabir hub API (see android-app/sms-hub-api.md). Same device token as the
 * call sync; the phone never holds a WordPress, bank or SMS-panel key. The hub signs what it passes
 * on to the Mental Rules plugin (/v1/bank-sms, SIM status) with its own keys.
 */
internal class SmsHubClient(baseUrl: String, private val token: String) {

    private val base = baseUrl.trim().trimEnd('/')

    /** GET /v1/sms/config, as raw JSON so it can be cached and parsed by [SmsConfig.parse]. */
    fun config(): String = request("GET", "/v1/sms/config")

    /** GET /v1/sms/outbox: leases up to [limit] messages for this phone. Unreported ones return to the queue. */
    fun outbox(limit: Int): List<OutboxItem> = OutboxItem.parseList(request("GET", "/v1/sms/outbox?limit=$limit"))

    /** POST /v1/sms/status with a batch of results (queued, sent, delivered, failed). */
    fun reportStatus(items: JSONArray) {
        request("POST", "/v1/sms/status", JSONObject().put("items", items).toString())
    }

    /** POST /v1/sms/inbound with incoming SMS from allowed senders only. */
    fun inbound(messages: JSONArray) {
        request("POST", "/v1/sms/inbound", JSONObject().put("messages", messages).toString())
    }

    private fun request(method: String, path: String, body: String? = null): String {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val text = runCatching {
                (if (code >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            if (code !in 200..299) throw IOException("HTTP $code ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
