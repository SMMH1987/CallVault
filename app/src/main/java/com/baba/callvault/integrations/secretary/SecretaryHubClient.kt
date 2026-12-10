/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * The secretary part of the Hamdabir hub API (hub: hamdabir/api/secretary.py). Same device token
 * as the call sync. The hub keeps the Soniox and language-model keys; the phone only gets Soniox
 * keys that expire after one call.
 */
internal class SecretaryHubClient(baseUrl: String, private val token: String) {

    private val base = baseUrl.trim().trimEnd('/')

    data class SpeechKeys(val sttUrl: String, val sttModel: String, val sttKey: String, val languageHints: List<String>,
                          val ttsUrl: String, val ttsModel: String, val ttsKey: String, val ttsLanguage: String,
                          val voice: String?,
                          /** Extra STT settings from the hub (endpointing, context terms); overrides the app's defaults. */
                          val sttTuning: org.json.JSONObject? = null)

    data class Session(val id: String, val say: String, val transferText: String, val goodbye: String,
                       val maxTurns: Int, val speech: SpeechKeys?,
                       /** From the hub's secretary playbook: its version, sentences in the company's tone, timings. */
                       val playbookVersion: String = "", val texts: Map<String, String> = emptyMap(),
                       val timers: Map<String, Long> = emptyMap(),
                       /** The company's switches for new behaviours (all off unless the dashboard turned them on). */
                       val features: Map<String, Boolean> = emptyMap(),
                       /** Words that never count as a barge-in («آره», «بله»…; switch 'smart_barge_in'). */
                       val bargeInIgnore: Set<String> = emptySet(),
                       /** Short filler lines in the company's tone, used one per gap in turn (playbook "fillers"). */
                       val fillers: List<String> = emptyList())

    data class Voice(val id: String, val label: String, val gender: String?)

    fun start(callRef: String, phone: String?, voice: String?): Session {
        val body = JSONObject().put("call_ref", callRef)
        if (!phone.isNullOrBlank()) body.put("phone", phone)
        if (!voice.isNullOrBlank()) body.put("voice", voice)
        return parseSession(JSONObject(request("POST", "/v1/secretary/sessions", body.toString())))
    }

    fun turn(sessionId: String, text: String, unsure: List<String> = emptyList()): SecretaryEngine.Reply {
        val body = JSONObject().put("text", text)
        if (unsure.isNotEmpty()) body.put("unsure", org.json.JSONArray(unsure.take(20)))
        val j = JSONObject(request("POST", "/v1/secretary/sessions/$sessionId/turn", body.toString()))
        return SecretaryEngine.Reply(j.optString("say"), j.optString("action", "transfer"), j.optBoolean("order_complete"),
            listenExtraMs = j.optJSONObject("listen")?.optLong("extra_ms") ?: 0L)
    }

    /**
     * Switch 'stream_reply': the same turn as NDJSON lines (hub POST …/turn-stream). Each {"say_part"} goes
     * to [onPart] at once, in order; the {"final"} line is the usual answer, and its say_rest (what is still
     * to be spoken) becomes [SecretaryEngine.Reply.say]. {"error", status} counts as a failed turn.
     */
    fun turnStream(sessionId: String, text: String, unsure: List<String> = emptyList(), onPart: (String) -> Unit): SecretaryEngine.Reply {
        val body = JSONObject().put("text", text)
        if (unsure.isNotEmpty()) body.put("unsure", org.json.JSONArray(unsure.take(20)))
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL("$base/v1/secretary/sessions/$sessionId/turn-stream").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 10_000; readTimeout = 25_000; doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/x-ndjson")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setFixedLengthStreamingMode(bytes.size)
        }
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) throw HubError(code, runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty().take(300))
            conn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when {
                        j.has("say_part") -> j.optString("say_part").takeIf { it.isNotBlank() }?.let(onPart)
                        j.has("final") -> {
                            val f = j.getJSONObject("final")
                            return SecretaryEngine.Reply(f.optString("say_rest", f.optString("say")), f.optString("action", "transfer"),
                                f.optBoolean("order_complete"), listenExtraMs = f.optJSONObject("listen")?.optLong("extra_ms") ?: 0L,
                                streamed = true)
                        }
                        j.has("error") -> throw HubError(j.optInt("status", 500), j.optString("error").take(300))
                    }
                }
            }
            throw IOException("turn stream ended without a final answer")
        } finally {
            conn.disconnect()
        }
    }

    fun staffMissed(sessionId: String, say: String) {
        request("POST", "/v1/secretary/sessions/$sessionId/staff-missed", JSONObject().put("say", say).toString())
    }

    fun takeover(sessionId: String) {
        request("POST", "/v1/secretary/sessions/$sessionId/takeover", "{}")
    }

    fun end(sessionId: String, outcome: String?, talkSeconds: Int, diag: JSONObject? = null) {
        val body = JSONObject().put("talk_seconds", talkSeconds)
        if (outcome != null) body.put("outcome", outcome)
        if (diag != null) body.put("diag", diag)
        request("POST", "/v1/secretary/sessions/$sessionId/end", body.toString())
    }

    /** Posts [bytes] of filler to the hub's upload sink and returns how long it took, in ms (internet check). */
    fun netProbe(bytes: Int): Long {
        val payload = ByteArray(bytes)
        val t0 = android.os.SystemClock.elapsedRealtime()
        val conn = (URL("$base/v1/secretary/net-probe").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 10_000; readTimeout = 30_000; doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/octet-stream")
            setFixedLengthStreamingMode(payload.size)
        }
        try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            runCatching { conn.inputStream.use { it.readBytes() } }
            if (code !in 200..299) throw HubError(code, "")
            return android.os.SystemClock.elapsedRealtime() - t0
        } finally { conn.disconnect() }
    }

    fun netReport(report: JSONObject) {
        request("POST", "/v1/secretary/net-report", report.toString())
    }

    fun voices(): Pair<String?, List<Voice>> {
        val j = JSONObject(request("GET", "/v1/secretary/voices"))
        val arr = j.optJSONArray("voices")
        val list = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val v = arr!!.optJSONObject(i) ?: return@mapNotNull null
            val id = v.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Voice(id, v.optString("label", id), v.optString("gender").takeIf { it.isNotBlank() && it != "null" })
        }
        return j.optString("default").takeIf { it.isNotBlank() && it != "null" } to list
    }

    private fun request(method: String, path: String, body: String? = null): String {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 25_000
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
            if (code !in 200..299) throw HubError(code, text.take(300))
            return text
        } finally {
            conn.disconnect()
        }
    }

    class HubError(val code: Int, val detail: String) : IOException("HTTP $code $detail")

    companion object {
        internal fun parseSession(j: JSONObject): Session {
            val s = j.optJSONObject("soniox")
            val speech = s?.let {
                val stt = it.getJSONObject("stt")
                val tts = it.getJSONObject("tts")
                val hints = stt.optJSONArray("language_hints")
                SpeechKeys(
                    sttUrl = stt.getString("url"), sttModel = stt.getString("model"), sttKey = stt.getString("api_key"),
                    languageHints = (0 until (hints?.length() ?: 0)).map { i -> hints!!.getString(i) }.ifEmpty { listOf("fa") },
                    ttsUrl = tts.getString("url"), ttsModel = tts.getString("model"), ttsKey = tts.getString("api_key"),
                    ttsLanguage = tts.optString("language", "fa"),
                    voice = tts.optString("voice").takeIf { v -> v.isNotBlank() && v != "null" },
                    sttTuning = org.json.JSONObject().also { t ->
                        for (k in SpeechTuning.STT_KEYS) if (stt.has(k)) t.put(k, stt.get(k))
                    }.takeIf { it.length() > 0 },
                )
            }
            val pb = j.optJSONObject("playbook")
            val texts = pb?.optJSONObject("texts")?.let { o -> o.keys().asSequence().associateWith { k -> o.optString(k) } } ?: emptyMap()
            val timers = pb?.optJSONObject("timers")?.let { o -> o.keys().asSequence().associateWith { k -> o.optLong(k) } } ?: emptyMap()
            val features = pb?.optJSONObject("features")?.let { o -> o.keys().asSequence().associateWith { k -> o.optBoolean(k) } } ?: emptyMap()
            // 25 = the hub's default (an older hub that sends none); was 12 here, a second, different default.
            return Session(j.getString("id"), j.getString("say"), j.optString("transfer_message"),
                j.optString("goodbye"), j.optInt("max_turns", 25), speech,
                pb?.optString("version").orEmpty(), texts, timers, features,
                pb?.optJSONArray("barge_in_ignore")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }.toSet() } ?: emptySet(),
                pb?.optJSONArray("fillers")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } } ?: emptyList())
        }
    }
}
