/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import com.baba.callvault.utils.AppLogger
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The secretary's ears and mouth INSIDE a carrier call, run in the shell-uid recorder host.
 *
 * Why here and not in the app: hearing the far party needs VOICE_DOWNLINK, which needs
 * CAPTURE_AUDIO_OUTPUT, and putting a voice on the call's uplink (an AudioTrack routed to the
 * TYPE_TELEPHONY output) needs MODIFY_PHONE_STATE. Both are signature|privileged; an installed app
 * never gets them, the shell user (uid 2000) has both. Measured on the A56, 7 Dec 2026: the app's own
 * AudioRecord failed with status -1 and its telephony track was refused with "modify phone state not
 * allowed for uid …", while this host recorded the same call fine.
 *
 * Audio crosses to the app over two pipes, 16-bit mono PCM: the host writes what it hears into one,
 * and plays whatever the app writes into the other. A pipe keeps the binder out of the audio path.
 */
internal class SecretaryCallAudio {

    @Volatile private var record: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    private var playIn: FileInputStream? = null

    /** Opens the far party's voice and returns the read end of a pipe carrying it, or null. */
    @SuppressLint("MissingPermission")
    fun openCapture(sampleRate: Int): ParcelFileDescriptor? {
        closeRecord()
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = HostAudioRecord.open("secretary ears", MediaRecorder.AudioSource.VOICE_DOWNLINK, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, sampleRate)) ?: return null
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            AppLogger.w(TAG, "ears: VOICE_DOWNLINK record not initialised at $sampleRate Hz")
            r.release(); return null
        }
        val pipe = ParcelFileDescriptor.createPipe()
        r.startRecording()
        record = r
        Thread({
            val out = FileOutputStream(pipe[1].fileDescriptor)
            val buf = ByteArray(sampleRate / 50 * 2)   // 20 ms
            try {
                while (record === r) {
                    val n = r.read(buf, 0, buf.size)
                    if (n < 0) { AppLogger.w(TAG, "ears: read $n"); break }
                    if (n > 0) out.write(buf, 0, n)
                }
            } catch (e: Exception) {
                AppLogger.i(TAG, "ears: the app closed its end (${e.message})")
            } finally {
                runCatching { pipe[1].close() }
                // The app hanging up its end is the normal stop: release the capture with it.
                synchronized(this) { if (record === r) closeRecord() }
            }
        }, "secretary-ears").start()
        AppLogger.i(TAG, "ears: VOICE_DOWNLINK open at $sampleRate Hz")
        return pipe[0]
    }

    /** Opens a track on the call's uplink and returns the write end of a pipe feeding it, or null. */
    fun openPlayback(sampleRate: Int): ParcelFileDescriptor? {
        closeTrack()
        SecretaryVoiceTap.clear()
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, sampleRate / 5 * 2))   // ~200 ms: short, so barge-in is quick
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure { AppLogger.w(TAG, "mouth: track build failed: ${it.message}") }.getOrNull() ?: return null
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); return null }
        val tx = telephonyOutput()
        if (tx == null || !t.setPreferredDevice(tx)) {
            AppLogger.w(TAG, "mouth: " + if (tx == null) "no TYPE_TELEPHONY output" else "telephony route refused")
            t.release(); return null
        }
        val pipe = ParcelFileDescriptor.createPipe()
        val input = FileInputStream(pipe[0].fileDescriptor)
        playIn = input
        t.play()
        track = t
        Thread({
            val buf = ByteArray(sampleRate / 50 * 2)
            try {
                while (track === t) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        synchronized(this) { t.write(buf, 0, n) }
                        SecretaryVoiceTap.push(buf, n, sampleRate)   // into the recording's left channel
                    }
                }
            } catch (e: Exception) {
                AppLogger.i(TAG, "mouth: pipe closed (${e.message})")
            } finally {
                runCatching { pipe[0].close() }
                // End of stream = the app is done talking. stop() on a streaming track plays out what
                // is already queued, so the last sentence ("I'll connect you…") is not cut off.
                synchronized(this) { if (track === t) closeTrack() }
            }
        }, "secretary-mouth").start()
        AppLogger.i(TAG, "mouth: telephony uplink track open at $sampleRate Hz (device ${tx.id})")
        return pipe[1]
    }

    /** Barge-in: drop what is queued in the track and in the pipe. */
    fun flush() {
        val t = track ?: return
        synchronized(this) {
            runCatching {
                t.pause(); t.flush()
                SecretaryVoiceTap.clear()
                playIn?.let { s -> val skip = ByteArray(4096); while (s.available() > 0) s.read(skip) }
                t.play()
            }
        }
    }

    /** Hard reset: both directions, at once. */
    fun close() {
        closeRecord(); closeTrack()
    }

    @Synchronized
    private fun closeRecord() {
        val r = record ?: return
        record = null
        runCatching { r.stop() }; r.release()
        AppLogger.i(TAG, "ears closed")
    }

    @Synchronized
    private fun closeTrack() {
        val t = track ?: return
        track = null
        playIn = null
        runCatching { t.stop() }; t.release()
        AppLogger.i(TAG, "mouth closed")
    }

    /**
     * The telephony TX output. This host has no Context, so the AudioManager instance method is out of
     * reach; the hidden static twin does the same lookup (frameworks/base AudioManager#getDevicesStatic).
     */
    private fun telephonyOutput(): AudioDeviceInfo? = runCatching {
        @Suppress("UNCHECKED_CAST")
        val all = AudioManager::class.java.getMethod("getDevicesStatic", Int::class.javaPrimitiveType)
            .invoke(null, AudioManager.GET_DEVICES_OUTPUTS) as Array<AudioDeviceInfo>
        all.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }.onFailure { AppLogger.w(TAG, "getDevicesStatic failed: ${it.message}") }.getOrNull()

    companion object {
        private const val TAG = "CV:SecretaryAudio"
    }
}
