/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import java.security.MessageDigest

/**
 * Scans the folders in [WatchedFolders] and sends each past recording to the hub once.
 *
 * For every audio file:
 *  1. skip it while it may still be recording (changed in the last [SETTLE_MS]) or when it is older
 *     than the folder's "from" date;
 *  2. hash its CONTENT (SHA-256), only once per size + modified time (the ledger);
 *  3. ask the hub which hashes the company already has; those are never sent, whatever their name
 *     or whichever phone sent them first;
 *  4. read when and with whom from the file name, find that call in the call log (+-2 min), so the
 *     file joins the call the hub already has instead of becoming a second one;
 *  5. upload it as source=import.
 *
 * A run stops after [RUN_BUDGET_MS] and queues the next one, so a first scan of thousands of files
 * never hits WorkManager's ten-minute limit.
 */
class WatchedFolderWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private data class Candidate(val file: DocumentFile, val folderFrom: Long)

    override suspend fun doWork(): Result {
        val c = applicationContext
        val client = Hub.client(c) ?: return Result.success().also { AppLogger.i(TAG, "Not connected to a hub; nothing scanned") }
        val began = System.currentTimeMillis()
        val now = began

        val candidates = WatchedFolders.folders(c).flatMap { f ->
            val parsedUri = Uri.parse(f.uri)
            // file:// only from the emulator test (debug receiver); a user's folder is always a SAF tree.
            val root = if (parsedUri.scheme == "file") DocumentFile.fromFile(java.io.File(parsedUri.path.orEmpty()))
            else DocumentFile.fromTreeUri(c, parsedUri)
            if (root == null || !root.canRead()) {
                AppLogger.w(TAG, "Folder no longer readable: ${f.uri}")
                emptyList()
            } else walk(root, 0).map { Candidate(it, f.fromMs) }
        }.filter { RecordingNameParser.isAudio(it.file.name.orEmpty()) && it.file.lastModified() < now - SETTLE_MS }
            .sortedByDescending { it.file.lastModified() } // newest first: today's calls matter most

        AppLogger.i(TAG, "Scan: ${WatchedFolders.folders(c).size} folder(s), ${candidates.size} settled audio file(s)")
        // 1+2. hash what is new or changed
        val pending = mutableListOf<Pair<Candidate, WatchedFolders.Entry>>()
        for (cand in candidates) {
            if (System.currentTimeMillis() - began > RUN_BUDGET_MS) return more()
            val key = cand.file.uri.toString()
            val from = cand.folderFrom
            if (from > 0 && (RecordingNameParser.parse(cand.file.name.orEmpty())?.startMs ?: cand.file.lastModified()) < from) continue
            val size = cand.file.length()
            val modified = cand.file.lastModified()
            val old = WatchedFolders.entry(c, key)
            if (old != null && old.size == size && old.modified == modified && old.state != WatchedFolders.State.FAILED) continue
            val sha = old?.takeIf { it.size == size && it.modified == modified }?.sha256 ?: sha256(cand.file.uri) ?: continue
            pending += cand to WatchedFolders.Entry(size, modified, sha, WatchedFolders.State.FAILED)
        }
        if (pending.isEmpty()) return Result.success()

        // 3. the hub says which contents it already has
        val known = try {
            pending.map { it.second.sha256 }.distinct().chunked(500).flatMap { client.knownRecordings(it).keys }.toSet()
        } catch (e: IOException) {
            AppLogger.w(TAG, "Hub unreachable: ${e.message}")
            return Result.retry()
        }
        val sentThisRun = mutableSetOf<String>()
        for ((cand, entry) in pending) {
            val key = cand.file.uri.toString()
            if (entry.sha256 in known || entry.sha256 in sentThisRun) {
                WatchedFolders.record(c, key, entry.copy(state = WatchedFolders.State.DUPLICATE))
                continue
            }
            if (System.currentTimeMillis() - began > RUN_BUDGET_MS) return more()
            val state = try {
                send(client, cand, entry)
            } catch (e: IOException) {
                AppLogger.w(TAG, "Hub unreachable for '${cand.file.name}': ${e.message}")
                return Result.retry()
            }
            WatchedFolders.record(c, key, entry.copy(state = state))
            if (state == WatchedFolders.State.SENT) sentThisRun += entry.sha256
        }
        return Result.success()
    }

    private suspend fun send(client: HubClient, cand: Candidate, entry: WatchedFolders.Entry): WatchedFolders.State {
        val c = applicationContext
        val name = cand.file.name.orEmpty()
        val parsed = RecordingNameParser.parse(name) ?: return WatchedFolders.State.NO_DATE
        val phone = parsed.phone ?: parsed.contactName?.let { numberFor(it) }
        val duration = durationSeconds(cand.file.uri)
        val row = HubCallLogWorker.findLogRow(c, phone, parsed.startMs)
            ?: HubClient.CallRow("imp-${entry.sha256}", "in", "answered", phone ?: parsed.contactName ?: "unknown",
                parsed.contactName, null, Hub.isoTime(parsed.startMs), 0, duration)
        val callId = client.syncCalls(listOf(row))[row.deviceCallId] ?: throw IOException("no call id")
        val mime = when (name.substringAfterLast('.', "").lowercase()) {
            "m4a", "mp4", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            "amr" -> "audio/amr"
            "3gp" -> "audio/3gpp"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
        // Offline text first, when the company makes text on the phone (hub transcription.engine).
        val segments = if (HubStt.onDevice(c)) transcribeHere(cand.file.uri) else null
        if (!HubStt.uploadAudio(c)) {
            // "Text only": the audio never leaves the phone. No text yet (model not downloaded, or it
            // failed) = try again on the next scan, so nothing is lost and nothing is sent half-done.
            if (segments == null) return WatchedFolders.State.FAILED
            client.putTranscript(callId, HubStt.body("callvault-offline", segments))
            AppLogger.i(TAG, "Imported '$name' as text only (call $callId)")
            return WatchedFolders.State.SENT
        }
        val result = c.contentResolver.openInputStream(cand.file.uri)?.use {
            client.uploadRecording(callId, name, mime, 1, entry.sha256, entry.size, it, source = "import")
        } ?: return WatchedFolders.State.FAILED
        if (segments != null && result == HubClient.UploadResult.Stored) {
            client.putTranscript(callId, HubStt.body("callvault-offline", segments))
        }
        return when (result) {
            HubClient.UploadResult.Stored -> WatchedFolders.State.SENT.also { AppLogger.i(TAG, "Imported '$name' (call $callId)") }
            is HubClient.UploadResult.Duplicate -> WatchedFolders.State.DUPLICATE
            HubClient.UploadResult.ExistsOther -> WatchedFolders.State.EXISTS_OTHER
            is HubClient.UploadResult.Retry -> throw IOException(result.reason)
            is HubClient.UploadResult.Rejected ->
                if (result.reason.contains("personal")) WatchedFolders.State.PERSONAL
                else WatchedFolders.State.FAILED.also { AppLogger.e(TAG, "'$name' refused: ${result.reason}") }
        }
    }

    /**
     * This file's text from the phone's own engine, or null when it cannot be made now (no model on
     * the phone, a build without on-device AI, or a failure). A watched file is mono and not in the
     * app's catalog, so it gets no speaker sides: every line is "unknown".
     */
    private suspend fun transcribeHere(uri: Uri): List<Triple<Pair<Long, Long>, String, String?>>? = runCatching {
        // The light Persian engine first (tinyasr + lombalo, inside the APK); whisper only in a build that has it.
        if (com.baba.callvault.transcription.TinyAsrEngine.available(applicationContext)) {
            return@runCatching com.baba.callvault.transcription.TinyAsrEngine.transcribe(applicationContext, uri).lines
                .map { Triple(it.startMs to it.endMs, it.text, it.speaker) }
                .takeIf { segs -> segs.any { it.second.isNotBlank() } }
        }
        val prefs = com.baba.callvault.data.AppPreferences(applicationContext)
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(prefs.getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        val path = com.baba.callvault.transcription.model.ModelRepository.pathFor(applicationContext, model)?.absolutePath
            ?: return null.also { AppLogger.i(TAG, "Offline model ${model.id} not on the phone yet") }
        com.baba.callvault.transcription.TranscriptionEngine.transcribe(
            applicationContext, uri, path, prefs.getTranscriptionLanguage(),
        ).map { Triple(it.startMs to it.endMs, it.text, null as String?) }.takeIf { segs -> segs.any { it.second.isNotBlank() } }
    }.onFailure { AppLogger.w(TAG, "Offline text failed: ${it.message}") }.getOrNull()

    private fun more(): Result {
        WatchedFolders.scanNow(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    private fun walk(dir: DocumentFile, depth: Int): List<DocumentFile> = dir.listFiles().flatMap {
        when {
            it.isDirectory && depth < MAX_DEPTH -> walk(it, depth + 1)
            it.isFile -> listOf(it)
            else -> emptyList()
        }
    }

    private fun sha256(uri: Uri): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        applicationContext.contentResolver.openInputStream(uri)!!.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun durationSeconds(uri: Uri): Int = runCatching {
        MediaMetadataRetriever().run {
            try {
                setDataSource(applicationContext, uri)
                (extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L).div(1000).toInt()
            } finally {
                release()
            }
        }
    }.getOrDefault(0)

    /** A contact's number by display name, when Samsung put the name in the file name. */
    private fun numberFor(name: String): String? {
        val c = applicationContext
        if (ContextCompat.checkSelfPermission(c, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            c.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?", arrayOf(name), null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "CV:WatchedFolders"
        /** A file changed this recently may still be recording. */
        internal const val SETTLE_MS = 2 * 60 * 1000L
        private const val RUN_BUDGET_MS = 8 * 60 * 1000L
        private const val MAX_DEPTH = 3
    }
}
