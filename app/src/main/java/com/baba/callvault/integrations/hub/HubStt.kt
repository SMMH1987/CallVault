/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import android.content.Context
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Who turns this phone's calls into text, as the company set it on the hub (settings
 * transcription.engine, the single source of settings):
 *  - online: the hub sends the audio to Avanegar (paid per request);
 *  - device / device_first: this phone transcribes with its own offline engine and sends ONLY the
 *    text (no model cost; with upload_audio off, no audio upload either). The hub then writes the
 *    summary with the model the company chose, which is a separate setting.
 */
object HubStt {

    enum class Engine(val key: String) { ONLINE("online"), DEVICE("device"), DEVICE_FIRST("device_first") }

    private const val PREFS = "hub_stt"
    private const val K_ENGINE = "engine"
    private const val K_UPLOAD_AUDIO = "upload_audio"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun engine(c: Context): Engine =
        Engine.entries.firstOrNull { it.key == prefs(c).getString(K_ENGINE, null) } ?: Engine.ONLINE

    /** False only when the company chose "text only" (which the hub allows only with engine=device). */
    fun uploadAudio(c: Context): Boolean = prefs(c).getBoolean(K_UPLOAD_AUDIO, true)

    fun onDevice(c: Context): Boolean = engine(c) != Engine.ONLINE &&
        (BuildConfig.ON_DEVICE_AI || com.baba.callvault.transcription.TinyAsrEngine.available(c))

    /** From GET /v1/device/setup. Unknown values are ignored, so an old app never breaks on a new hub. */
    fun applySetup(c: Context, engine: String?, uploadAudio: Boolean?) {
        val e = Engine.entries.firstOrNull { it.key == engine }
        prefs(c).edit {
            e?.let { putString(K_ENGINE, it.key) }
            uploadAudio?.let { putBoolean(K_UPLOAD_AUDIO, it) }
        }
        // Offline text is made right after each call; without this the app's own default (manual)
        // would leave every call waiting for a tap, and the hub would wait for text that never comes.
        if (e != null && e != Engine.ONLINE) {
            val p = AppPreferences(c)
            if (!p.getTranscriptionMode().transcribesOnCallEnd) p.setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        }
    }

    /** Called when a recording's offline transcript is stored: send its text to the hub if the company wants that. */
    fun onTranscribed(c: Context, displayName: String) {
        if (!Hub.isOn(c) || engine(c) == Engine.ONLINE) return
        HubTranscriptWorker.enqueue(c, displayName)
    }

    /** "A"/"B" from the speaker labeller: A = this phone's side (near), B = the other side (far). */
    internal fun sideOf(label: String?): String = when (label) {
        "A" -> "near"
        "B" -> "far"
        else -> "unknown"
    }

    internal fun body(engine: String, segments: List<Triple<Pair<Long, Long>, String, String?>>): JSONObject =
        JSONObject().put("engine", engine).put("turns", JSONArray().apply {
            segments.forEach { (span, text, speaker) ->
                if (text.isBlank()) return@forEach
                put(JSONObject().put("speaker", sideOf(speaker)).put("start_s", span.first / 1000.0)
                    .put("end_s", span.second / 1000.0).put("text", text.trim()))
            }
        })
}

/** Sends one recording's offline transcript to the hub (PUT /v1/calls/{id}/transcript). Retried; nothing is lost. */
class HubTranscriptWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val c = applicationContext
        val name = inputData.getString(KEY_NAME) ?: return Result.failure()
        val client = Hub.client(c) ?: return Result.success()
        // The call row is made by the audio upload (or, with upload_audio off, by the upload worker's
        // call-only sync). Until it exists there is nowhere to put the text: wait for it.
        val callId = HubUploadWorker.callIdFor(c, name)
            ?: return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        val dao = TranscriptDatabase.get(c).transcriptDao()
        val segs = dao.segmentsFor(name).map { Triple(it.startMs to it.endMs, it.text, it.speaker) }
        if (segs.none { it.second.isNotBlank() }) return Result.success()
        val model = dao.findTranscript(name)?.modelId ?: "on-device"
        return try {
            val status = client.putTranscript(callId, HubStt.body("callvault-$model", segs))
            AppLogger.i(TAG, "Offline text of '$name' sent to the hub ($status, ${segs.size} segment(s))")
            Result.success()
        } catch (e: IOException) {
            AppLogger.w(TAG, "Hub unreachable for the text of '$name': ${e.message}")
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "CV:HubStt"
        const val KEY_NAME = "name"
        private const val MAX_ATTEMPTS = 30

        fun enqueue(context: Context, name: String) {
            val req = OneTimeWorkRequestBuilder<HubTranscriptWorker>()
                .setInputData(workDataOf(KEY_NAME to name))
                // text is a few KB: any connection will do, whatever the audio's network rule says
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("hub_text:$name", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
