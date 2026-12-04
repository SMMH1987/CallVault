/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.debug

import com.baba.callvault.integrations.hub.HubClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.OffsetDateTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * DEBUG ONLY. The rest of a call's life after the conversation, measured against ground truth (we know
 * exactly what was said): a dual-track recording is built from the test's own audio (secretary LEFT,
 * customer RIGHT, the same layout the phone records), sent to the hub like a real call, and then the
 * hub's work is read back: transcript per speaker (via the Avanegar API), summary, minutes.
 */
internal object CallChainTest {
    private const val RATE = 16_000
    private const val GAP_MS = 300

    /** One spoken piece: who, what was meant, 16 kHz mono PCM. */
    data class Piece(val left: Boolean, val text: String, val pcm: ByteArray)

    fun run(dir: File, url: String, key: String, pieces: List<Piece>, out: JSONObject, waitSeconds: Int) {
        val chain = JSONObject()
        out.put("chain", chain)
        try {
            // 2. recording: stereo 16-bit, L = secretary, R = customer, pieces one after another
            val gap = ByteArray(RATE * GAP_MS / 1000 * 2)
            val stereo = ByteArrayOutputStream()
            var expectedMs = 0L
            for (p in pieces) {
                var i = 0
                while (i + 1 < p.pcm.size) {                     // one 16-bit sample: secretary goes left, customer right
                    val lo = p.pcm[i].toInt(); val hi = p.pcm[i + 1].toInt()
                    if (p.left) { stereo.write(lo); stereo.write(hi); stereo.write(0); stereo.write(0) }
                    else { stereo.write(0); stereo.write(0); stereo.write(lo); stereo.write(hi) }
                    i += 2
                }
                stereo.write(ByteArray(gap.size * 2))                // the gap, silent on both channels
                expectedMs += (p.pcm.size / 2) * 1000L / RATE + GAP_MS
            }
            val wav = File(dir, "call-dual-track.wav")
            stereoWav(wav, stereo.toByteArray())
            val bytes = wav.readBytes()
            val seconds = (stereo.size() / 4).toDouble() / RATE
            chain.put("recording_seconds", seconds).put("expected_seconds", expectedMs / 1000.0)
                .put("recording_ok", kotlin.math.abs(seconds - expectedMs / 1000.0) <= 1.0)

            // 3. upload like a real call: call row, then the file with its SHA-256
            val hub = HubClient(url, key)
            val ref = "e2e-chain-" + System.currentTimeMillis()
            val ids = hub.syncCalls(listOf(HubClient.CallRow(ref, "in", "answered", "09000000000", "آزمون شبیه‌ساز",
                null, OffsetDateTime.now().minusSeconds(seconds.toLong()).toString(), 3, seconds.toInt())))
            val callId = ids[ref] ?: error("hub gave no call id")
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val up = hub.uploadRecording(callId, "call-dual-track.wav", "audio/wav", 2, sha, bytes.size.toLong(), ByteArrayInputStream(bytes))
            chain.put("call_id", callId).put("upload", up.toString()).put("sha256", sha)
                .put("upload_ok", up is HubClient.UploadResult.Stored)

            // 4-8. read the hub's work back until the transcript and the summary are there
            val until = System.currentTimeMillis() + waitSeconds * 1000L
            var d = hub.callDetail(callId)
            fun done() = (d.optJSONArray("turns")?.length() ?: 0) > 0 && !d.isNull("summary")
            while (System.currentTimeMillis() < until && !done()) {
                Thread.sleep(5000)
                d = hub.callDetail(callId)
            }
            val turns = d.optJSONArray("turns") ?: JSONArray()
            chain.put("transcript_status", d.optString("transcript_status")).put("turns", turns.length())
                .put("talk_seconds_on_hub", d.optInt("talk_seconds"))
                .put("recording_on_hub", d.optJSONObject("recording")?.optLong("size_bytes") == bytes.size.toLong())
            if (turns.length() > 0) {
                fun side(s: String) = (0 until turns.length()).map { turns.getJSONObject(it) }
                    .filter { it.optString("side") == s }.joinToString(" ") { it.optString("text") }
                val meantL = pieces.filter { it.left }.joinToString(" ") { it.text }
                val meantR = pieces.filter { !it.left }.joinToString(" ") { it.text }
                val agent = side("agent"); val customer = side("customer")
                chain.put("left_secretary_likeness", SyntheticVoice.likeness(meantL, agent))
                    .put("right_customer_likeness", SyntheticVoice.likeness(meantR, customer))
                    .put("labels_swapped", SyntheticVoice.likeness(meantL, customer) > SyntheticVoice.likeness(meantL, agent))
            }
            // 8. what the speech API says it really did: engine, audio and billed seconds, cost (API-GUIDE §20)
            d.optJSONObject("transcription")?.let { t ->
                for (k in listOf("model", "model_version", "failure_code", "cost_credits")) if (!t.isNull(k)) chain.put("avn_$k", t.get(k))
                if (!t.isNull("audio_seconds")) chain.put("avn_audio_seconds", t.getDouble("audio_seconds"))
                    .put("usage_ok", kotlin.math.abs(t.getDouble("audio_seconds") - seconds) <= 1.0)
                if (!t.isNull("billed_seconds")) chain.put("avn_billed_seconds", t.getDouble("billed_seconds"))
                chain.put("avn_sandbox", t.optBoolean("sandbox"))
            }
            val s = d.optJSONObject("summary")
            if (s != null) {
                val all = s.toString()
                val facts = listOf("رضایی", "فردا").associateWith { all.contains(it) }
                chain.put("summary_source", s.optString("source")).put("summary_overview", s.optString("overview"))
                    .put("summary_facts", JSONObject(facts as Map<*, *>))
                    .put("summary_facts_found", facts.values.count { it }.toDouble() / facts.size)
            }
        } catch (t: Throwable) {
            chain.put("error", t.toString())
        }
    }

    private fun stereoWav(file: File, pcm: ByteArray) {
        fun i32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        fun i16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        file.outputStream().use { f ->
            f.write("RIFF".toByteArray()); f.write(i32(36 + pcm.size)); f.write("WAVEfmt ".toByteArray())
            f.write(i32(16)); f.write(i16(1)); f.write(i16(2)); f.write(i32(RATE)); f.write(i32(RATE * 4)); f.write(i16(4)); f.write(i16(16))
            f.write("data".toByteArray()); f.write(i32(pcm.size)); f.write(pcm)
        }
    }
}
