/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

/**
 * Client for the voice agent's settings API on the agent (Pipecat) server: the same profiles the web
 * dashboard edits. Nothing is stored on the phone except a display cache; the server is the source.
 * Contract: /mnt/project-files/hamdabir-voice-agent/profiles-api-proposal.md plus android-app/agent-settings-api.md.
 */
internal class AgentSettingsClient(baseUrl: String, private val token: String, private val deviceName: String) {

    private val base = baseUrl.trim().trimEnd('/')

    class HttpError(val code: Int, val body: String) : IOException("HTTP $code ${body.take(200)}")

    sealed interface SaveResult {
        data class Saved(val profile: JSONObject) : SaveResult
        /** Someone (usually the dashboard) saved first. [current] is the server's copy, if it sent one. */
        data class Conflict(val current: JSONObject?) : SaveResult
        data class Invalid(val errors: List<Pair<String, String>>) : SaveResult
        data class Failed(val reason: String) : SaveResult
    }

    /** GET /api/agent/schema as text; null when the server does not offer it yet (404), so the caller can fall back. */
    fun rawSchema(): String? = try {
        request("GET", "/api/agent/schema")
    } catch (e: HttpError) {
        if (e.code == 404) null else throw e
    }

    fun scenarios(): List<AgentScenario> = try {
        AgentScenario.parseList(request("GET", "/api/scenarios"))
    } catch (e: HttpError) {
        if (e.code == 404) emptyList() else throw e
    }

    fun profiles(): List<AgentProfileSummary> = AgentProfileSummary.parseList(request("GET", "/api/profiles"))

    fun profile(id: String): JSONObject = JSONObject(request("GET", "/api/profiles/" + enc(id)))

    /** The profile calls on this phone use; null when the server has no `/api/active` yet. */
    fun activeProfileId(): String? = try {
        JSONObject(request("GET", "/api/active")).let { it.optString("name").ifEmpty { it.optString("profile_id") } }.ifEmpty { null }
    } catch (e: HttpError) {
        if (e.code == 404) null else throw e
    }

    fun setActiveProfile(id: String) {
        // "name" is the live server's field; "profile_id" is the proposal's. Sending both suits either.
        request("PUT", "/api/active", JSONObject().put("name", id).put("profile_id", id)
            .put("updated_by", "device:$deviceName").toString())
    }

    /**
     * PUT /api/profiles/{id} with the whole profile (unknown keys included). [ifMatch] is the
     * `updated_at` the edit started from, so a dashboard save in between is reported, not overwritten.
     */
    fun saveProfile(id: String, profile: JSONObject, ifMatch: String?): SaveResult {
        val body = JSONObject(profile.toString()).put("updated_by", "device:$deviceName")
        if (!body.has("name") && !body.has("id")) body.put("name", id)
        // The live server checks base_updated_at in the body; the If-Match header is the proposal's form.
        if (!ifMatch.isNullOrEmpty()) body.put("base_updated_at", ifMatch)
        return try {
            val headers = if (ifMatch.isNullOrEmpty()) emptyMap() else mapOf("If-Match" to ifMatch)
            SaveResult.Saved(JSONObject(request("PUT", "/api/profiles/" + enc(id), body.toString(), headers)))
        } catch (e: HttpError) {
            when (e.code) {
                409, 412 -> SaveResult.Conflict(serverCopy(e.body))
                422 -> SaveResult.Invalid(parseErrors(e.body))
                else -> SaveResult.Failed(e.message.orEmpty())
            }
        } catch (e: IOException) {
            SaveResult.Failed(e.message.orEmpty())
        }
    }

    /** The server's copy in a 409 body: `{current: …}`, `{profile: …}` or the profile itself. */
    private fun serverCopy(body: String): JSONObject? = runCatching { JSONObject(body) }.getOrNull()?.let {
        it.optJSONObject("current") ?: it.optJSONObject("profile") ?: it.takeIf { j -> j.has("id") || j.has("name") }
    }

    private fun parseErrors(body: String): List<Pair<String, String>> = runCatching {
        JSONObject(body).optJSONArray("errors").objects().map { it.optString("field") to it.optString("msg") }
    }.getOrDefault(emptyList())

    private fun request(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): String {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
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
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
