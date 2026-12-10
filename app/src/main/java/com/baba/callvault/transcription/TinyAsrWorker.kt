/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.os.PowerManager
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.integrations.hub.HubStt
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Turns one finished call into text on the phone with [TinyAsrEngine], right after the call, and hands
 * the text to the hub (HubStt). Every run also measures what it cost the phone ([ResourceProbe]) and
 * appends one JSON line to files/tinyasr-metrics.jsonl, so the "keep it on the phone?" decision rests
 * on real numbers from real calls.
 *
 * Gentle on the phone: it waits while battery is low (WorkManager's "battery not low", about 15%) and
 * while Android reports the phone as hot (thermal status SEVERE or worse). The online path is the
 * fallback: if no text arrives, the hub sends the audio to Avanegar after transcription.device_wait_minutes.
 *
 * bench = true runs the same job for measurement only: nothing is stored or sent.
 */
class TinyAsrWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        HeavyWorkNotification.forWork(applicationContext, R.string.heavy_work_transcribing)

    override suspend fun doWork(): Result {
        val c = applicationContext
        val name = inputData.getString(KEY_NAME) ?: return Result.failure()
        val bench = inputData.getBoolean(KEY_BENCH, false)
        if (!TinyAsrEngine.available(c)) {
            AppLogger.w(TAG, "Engine not in this build; '$name' left to the hub's online engine")
            return Result.success()
        }
        if (!bench && ResourceProbe.thermalNow(c) >= PowerManager.THERMAL_STATUS_SEVERE) {
            AppLogger.i(TAG, "Phone is hot; '$name' waits")
            return Result.retry()
        }
        val uri = RecordingCatalog.all(c).firstOrNull { it.displayName == name }?.localUri?.toUri()
            ?: return Result.success().also { AppLogger.w(TAG, "'$name' is not on the phone") }
        runCatching { setForeground(getForegroundInfo()) }

        val dao = TranscriptDatabase.get(c).transcriptDao()
        if (!bench) dao.upsertTranscript(TranscriptEntry(name, TranscriptState.RUNNING, TinyAsrEngine.MODEL_ID, "fa", System.currentTimeMillis()))
        val probe = ResourceProbe(c).start()
        val result = runCatching { TinyAsrEngine.transcribe(c, uri) }
        val metrics = probe.stop(result.getOrNull()?.audioMs ?: 0L) {
            put("name", name)
            put("bench", bench)
            put("ok", result.isSuccess)
            result.getOrNull()?.let { put("model", it.modelId); put("langs", it.langs); put("lines", it.lines.size); put("channels", it.channels); put("model_load_ms", it.loadMs) }
            result.exceptionOrNull()?.let { put("error", it.message ?: it.javaClass.simpleName) }
        }
        metrics.put("verdict", verdict(metrics))
        result.getOrNull()?.let { TinyAsrModels.recordBench(c, it.modelId, metrics.optDouble("rtf").takeUnless(Double::isNaN), metrics.optDouble("engine_pss_mb").takeUnless(Double::isNaN)) }
        record(c, metrics)
        AppLogger.i(TAG, "Metrics: $metrics")

        val r = result.getOrElse {
            AppLogger.e(TAG, "On-phone text failed for '$name': ${it.message}")
            if (!bench) dao.upsertTranscript(
                TranscriptEntry(name, TranscriptState.FAILED, TinyAsrEngine.MODEL_ID, "fa", System.currentTimeMillis(), it.message),
            )
            // Not retried: the hub's online engine takes over after its wait.
            return Result.success()
        }
        if (bench) return Result.success()
        dao.replaceSegments(name, r.lines.map { TranscriptSegmentEntry(displayName = name, startMs = it.startMs, endMs = it.endMs, text = it.text, speaker = it.speaker) })
        dao.upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "tinyasr-${r.modelId}", r.langs, System.currentTimeMillis()))
        runCatching { HubStt.onTranscribed(c, name) }.onFailure { AppLogger.w(TAG, "Could not queue the text for the hub: ${it.message}") }
        return Result.success()
    }

    companion object {
        private const val TAG = "CV:TinyAsr"
        const val KEY_NAME = "name"
        const val KEY_BENCH = "bench"
        const val METRICS_FILE = "tinyasr-metrics.jsonl"
        private const val MAX_LINES = 300

        /**
         * Limits for "does not strain the phone" (⚪ our own engineering thresholds, not a standard):
         *  - speed: at most 30 s of work per minute of call (real-time factor RTF <= 0.5);
         *  - RAM: the engine's own rise in PSS (peak minus start; PSS = the app's share of memory) <= 250 MB;
         *  - heat: battery temperature rise <= 4 °C, and Android's thermal status never above LIGHT (1);
         *  - battery: <= 1% per 10 minutes of call audio (only judged when not charging).
         */
        fun verdict(m: JSONObject): JSONObject {
            val audioMin = m.optDouble("audio_s", 0.0) / 60.0
            val pct = m.optInt("battery_start_pct") - m.optInt("battery_end_pct")
            return JSONObject().apply {
                put("rtf_ok", m.optDouble("rtf", 9.0) <= 0.5)
                put("ram_ok", m.optDouble("engine_pss_mb", 9e9) <= 250.0)
                put("heat_ok", m.optDouble("temp_rise_c", 99.0) <= 4.0 && m.optInt("thermal_worst", 9) <= PowerManager.THERMAL_STATUS_LIGHT)
                put("battery_ok", m.optBoolean("charging") || audioMin <= 0 || pct <= maxOf(1.0, audioMin / 10.0))
            }
        }

        @Synchronized
        private fun record(c: Context, m: JSONObject) {
            runCatching {
                val f = File(c.filesDir, METRICS_FILE)
                val kept = (if (f.exists()) f.readLines() else emptyList()).takeLast(MAX_LINES - 1)
                f.writeText((kept + m.toString()).joinToString("\n", postfix = "\n"))
            }.onFailure { AppLogger.w(TAG, "Could not save metrics: ${it.message}") }
        }

        /** True when this phone should make the text itself (hub engine device / device_first, engine present). */
        fun handles(c: Context): Boolean = HubStt.engine(c) != HubStt.Engine.ONLINE && TinyAsrEngine.available(c)

        /** Settings' "test": the newest [count] recordings through the current choice, nothing stored. */
        suspend fun benchLatest(c: Context, count: Int = 3): Int {
            val picked = RecordingCatalog.all(c).filter { it.localUri != null }.take(count)
            picked.forEach { enqueue(c, it.displayName, bench = true) }
            return picked.size
        }

        fun enqueue(c: Context, name: String, bench: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<TinyAsrWorker>()
                .setInputData(workDataOf(KEY_NAME to name, KEY_BENCH to bench))
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(!bench).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .build()
            // APPEND: jobs run one after another (the engine is single-threaded anyway).
            WorkManager.getInstance(c).enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }

        private const val QUEUE = "tinyasr"
    }
}
