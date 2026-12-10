/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

/**
 * On-phone Persian speech-to-text with tinyasr (Rust, GPL-3.0-or-later) and the lombalo en-fa.tzf
 * model (35 MB, shipped inside the APK). Replaces whisper.cpp for this fork: whisper's default model is
 * 874 MB and is not even built here (ON_DEVICE_AI off), while tinyasr is a few MB of code and measured
 * WER about 9% against Avanegar's 8% on the same 171-word test (laptop bench, 7 Dec 2026).
 *
 * Dual-track recordings (left = this phone's side, right = the other side) are transcribed one channel
 * at a time: each line then knows who said it ("A" near / "B" far), and two clean voices are read
 * better than their mix. Mono recordings are read as one channel with no speaker.
 *
 * Runs on its own single thread: tinyasr needs all calls for one model on one thread, and the JNI
 * pins that thread to the fast CPU cores (the little ones stay free for the phone).
 */
object TinyAsrEngine {

    const val MODEL_ID = "tinyasr-lombalo-en-fa"
    private const val TAG = "CV:TinyAsr"
    private const val ASSET_DIR = "tinyasr"
    private const val MODEL = "en-fa.tzf"
    private const val VAD = "silero_vad.onnx"
    /** tinyasr's default beam (4). 1 = greedy: faster, a little less accurate. */
    private const val BEAM = 0
    private const val SLICE_MS = 60_000L

    data class Line(val startMs: Long, val endMs: Long, val text: String, val speaker: String?)

    data class Result(val lines: List<Line>, val audioMs: Long, val channels: Int, val loadMs: Long, val modelId: String = "", val langs: String = "fa")

    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cv-tinyasr").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    @Volatile var isRunning = false
        private set

    /** The engine and its model are in this build (full edition with the engine staged by CI). */
    fun available(context: Context): Boolean =
        BuildConfig.TINYASR && TinyAsrNative.loaded &&
            runCatching { context.assets.list(ASSET_DIR)?.contains(MODEL) == true }.getOrDefault(false)

    /** Copies a model file out of the APK once (again only when a new APK carries a different size). */
    private fun ensureFile(context: Context, name: String): File {
        val dir = File(context.filesDir, ASSET_DIR).apply { mkdirs() }
        val out = File(dir, name)
        val size = context.assets.openFd("$ASSET_DIR/$name").use { it.length }
        if (out.length() != size) {
            val tmp = File(dir, "$name.part")
            context.assets.open("$ASSET_DIR/$name").use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
            check(tmp.renameTo(out)) { "cannot move $name into place" }
            AppLogger.i(TAG, "Copied $name out of the APK ($size bytes)")
        }
        return out
    }

    /** Transcribes [uri]. Lines in time order (empty when nothing was said). */
    suspend fun transcribe(context: Context, uri: Uri, maxThreads: Int = 4): Result = withContext(dispatcher) {
        isRunning = true
        try {
            val loadStart = System.nanoTime()
            // Which model and language(s): the per-language choice in Settings (TinyAsrModels).
            val (model, langs) = TinyAsrModels.forCall(context)
            val modelPath = if (model.builtIn) ensureFile(context, MODEL).absolutePath else model.path
            val m = TinyAsrNative.load(modelPath, ensureFile(context, VAD).absolutePath, maxThreads)
            check(m != 0L) { "tinyasr could not load the model" }
            val loadMs = (System.nanoTime() - loadStart) / 1_000_000
            try {
                val durationMs = runCatching { AudioDecoder.durationMs(context, uri) }.getOrDefault(0L)
                // One-minute slices: A56 bench 8 Dec showed peak RAM growing with the slice (22 s → 244 MB,
                // 140 s → 406 MB, dual-track 48 kHz decode + two 16 kHz copies), so a short slice caps it.
                val plan = ChunkPlan.plan(durationMs, targetMs = SLICE_MS, overlapMs = 5_000L, minTailMs = 15_000L)
                val single = plan.size == 1
                val lines = mutableListOf<Line>()
                var channels = 1
                for (chunk in plan) {
                    var perChannel: List<FloatArray> = emptyList()
                    // Five-minute slices (ChunkPlan) keep peak memory flat however long the call was.
                    val slice = AudioDecoder.decodeRange(
                        context, uri,
                        fromMs = if (single) 0L else chunk.decodeFromMs,
                        toMs = if (single || chunk.endMs <= 0L) Long.MAX_VALUE else chunk.endMs,
                        onInterleaved = { pcm, length, ch, rate, _ ->
                            channels = ch
                            if (ch == 2) {
                                perChannel = (0..1).map { c ->
                                    AudioDecoder.pcm16ToMono16k(deinterleave(pcm, length, c), 1, rate)
                                }
                            }
                        },
                    )
                    val tracks = if (perChannel.size == 2) listOf(perChannel[0] to "A", perChannel[1] to "B")
                    else listOf(slice.audio to null)
                    val offset = if (single) 0L else slice.startMs
                    for ((audio, speaker) in tracks) {
                        for ((s, e, t) in read(m, audio, langs)) {
                            // Drop what the run-up already gave the previous slice (as ChunkPlan.stitch does).
                            if (!single && offset + e <= chunk.keepFromMs) continue
                            lines += Line(offset + s, offset + e, t, speaker)
                        }
                    }
                }
                AppLogger.i(TAG, "Read ${lines.size} line(s) from ${durationMs / 1000}s, $channels ch (model load $loadMs ms)")
                Result(lines.sortedBy { it.startMs }, durationMs, channels, loadMs, model.id, langs)
            } finally {
                TinyAsrNative.free(m)
                // The per-channel audio copies are large Java arrays: let them go before the next job.
                System.gc()
            }
        } finally {
            isRunning = false
        }
    }

    /**
     * The language codes a model file declares, or null when tinyasr cannot load it (not a model, or a
     * model for another engine version). Loads and frees it on the engine's own thread.
     */
    suspend fun languagesOf(context: Context, file: File): List<String>? = withContext(dispatcher) {
        val m = TinyAsrNative.load(file.absolutePath, ensureFile(context, VAD).absolutePath, 1)
        if (m == 0L) return@withContext null
        try {
            (0 until TinyAsrNative.langCount(m)).mapNotNull { TinyAsrNative.lang(m, it) }
        } finally {
            TinyAsrNative.free(m)
        }
    }

    private fun deinterleave(pcm: ShortArray, length: Int, channel: Int): ShortArray =
        ShortArray(length / 2) { pcm[it * 2 + channel] }

    /** One buffer through tinyasr: each piece it returns becomes one line. */
    private fun read(models: Long, audio: FloatArray, langs: String): List<Triple<Long, Long, String>> {
        if (audio.isEmpty()) return emptyList()
        val f = TinyAsrNative.fileNew(models, audio, langs, BEAM)
        if (f == 0L) return emptyList()
        val out = mutableListOf<Triple<Long, Long, String>>()
        try {
            while (true) {
                val json = TinyAsrNative.fileNext(f) ?: break
                val words = JSONArray(json)
                if (words.length() == 0) continue
                val text = (0 until words.length())
                    .joinToString(" ") { words.getJSONObject(it).getString("text").trim() }.trim()
                if (text.isEmpty()) continue
                out += Triple(
                    (words.getJSONObject(0).getDouble("start") * 1000).toLong(),
                    (words.getJSONObject(words.length() - 1).getDouble("end") * 1000).toLong(),
                    text,
                )
            }
        } finally {
            TinyAsrNative.fileFree(f)
        }
        return out
    }
}
