/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Where the secretary hears the customer and where its voice goes ("audio source" setting).
 *
 *  SPEAKER_TEST          microphone in, loudspeaker out: try the conversation without a call.
 *  IN_CALL_DIRECT        customer side of the call (VOICE_DOWNLINK) in, the call's uplink out
 *                        (voice-communication track on the telephony device). The method of
 *                        sparkcyf/android-voice-sip-agent; capture needs the shell-level
 *                        CAPTURE_AUDIO_OUTPUT grant. Tested on Samsung A15 by that project, A56 pending.
 *  IN_CALL_SPEAKERPHONE  fallback for any phone: speakerphone on, the microphone hears the customer
 *                        and the customer hears the secretary through the microphone. Echo-prone.
 */
enum class AudioRoute(val key: String, val inCall: Boolean, val ttsSampleRate: Int) {
    SPEAKER_TEST("speaker_test", inCall = false, ttsSampleRate = 24_000),
    IN_CALL_DIRECT("in_call_direct", inCall = true, ttsSampleRate = 16_000),
    IN_CALL_SPEAKERPHONE("in_call_speakerphone", inCall = true, ttsSampleRate = 16_000);

    companion object {
        fun fromKey(k: String?) = entries.firstOrNull { it.key == k } ?: SPEAKER_TEST
    }
}

/** 16 kHz mono 16-bit PCM from the chosen source, for speech-to-text. */
internal open class AudioCapture(private val route: AudioRoute) {   // open: the debug emulator test feeds synthetic speech
    val sampleRate = 16_000
    private var record: AudioRecord? = null
    private var hostPipe: ParcelFileDescriptor? = null
    private var hostIn: FileInputStream? = null

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested by the screen before start
    open fun open() {
        // In a carrier call the far party is only reachable with CAPTURE_AUDIO_OUTPUT, which the
        // shell-uid recorder host holds and this app never can: ask the host first.
        if (route == AudioRoute.IN_CALL_DIRECT) {
            ShellCallAudio.openCapture(sampleRate)?.let { pfd ->
                hostPipe = pfd
                hostIn = FileInputStream(pfd.fileDescriptor)
                return
            }
        }
        val source = when (route) {
            AudioRoute.SPEAKER_TEST -> MediaRecorder.AudioSource.VOICE_COMMUNICATION   // echo-cancelled mic
            AudioRoute.IN_CALL_DIRECT -> MediaRecorder.AudioSource.VOICE_DOWNLINK
            AudioRoute.IN_CALL_SPEAKERPHONE -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, sampleRate))
        } catch (e: Exception) {
            throw IllegalStateException(failText(e.message), e)
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            throw IllegalStateException(failText(null))
        }
        r.startRecording()
        record = r
    }

    private fun failText(detail: String?) = when (route) {
        AudioRoute.IN_CALL_DIRECT -> "این گوشی صدای طرف مقابل تماس (VOICE_DOWNLINK) را به اپ نمی‌دهد ${detail.orEmpty()}"
        else -> "میکروفون باز نشد ${detail.orEmpty()}"
    }.trim()

    /** Blocking read of up to [buf].size bytes; returns bytes read, or -1 when closed. */
    open fun read(buf: ByteArray): Int {
        hostIn?.let { return runCatching { it.read(buf) }.getOrDefault(-1) }
        return record?.read(buf, 0, buf.size) ?: -1
    }

    open fun close() {
        // Closing our end is the stop signal: the host sees the broken pipe and releases its record.
        hostPipe?.let { runCatching { it.close() } }
        hostPipe = null; hostIn = null
        record?.let { runCatching { it.stop() }; it.release() }
        record = null
    }
}

/** Plays the secretary's PCM (16-bit mono) where [route] says. */
internal open class AudioPlayback(private val context: Context, private val route: AudioRoute) {   // open: the debug test records instead
    val sampleRate = route.ttsSampleRate
    private var track: AudioTrack? = null
    private var framesWritten = 0L
    private var hostPipe: ParcelFileDescriptor? = null
    private var hostOut: FileOutputStream? = null
    /** Host path: when the audio written so far will have finished playing (wall clock). */
    private var hostPlayedBy = 0L
    /**
     * Host path: also play the secretary's voice on this phone, so whoever is near it hears both sides
     * (the caller already comes out of the call's own route). The microphone is muted meanwhile, so
     * this local copy cannot leak back to the caller.
     */
    @Volatile var monitor = false
    /** Loudspeaker (the room hears) instead of the earpiece (only whoever holds the phone). */
    @Volatile var loud = false
    private var monitorTrack: AudioTrack? = null
    private var speakerOn = false
    private val audio = context.getSystemService(AudioManager::class.java)

    @Synchronized
    open fun begin() {
        if (route == AudioRoute.IN_CALL_DIRECT && track == null) {
            if (hostOut == null) ShellCallAudio.openPlayback(sampleRate)?.let { pfd ->
                hostPipe = pfd
                hostOut = FileOutputStream(pfd.fileDescriptor)
            }
            if (hostOut != null) {
                framesWritten = 0; hostPlayedBy = 0
                if (loud) speakerphone(true)
                return
            }
        }
        if (track == null) {
            val usage = if (route.inCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
            val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, sampleRate))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            when (route) {
                AudioRoute.IN_CALL_DIRECT -> audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }?.let { t.setPreferredDevice(it) }
                AudioRoute.IN_CALL_SPEAKERPHONE -> speakerphone(true)
                AudioRoute.SPEAKER_TEST -> Unit
            }
            track = t
        }
        track!!.play()
        framesWritten = 0
    }

    @Synchronized
    open fun write(pcm: ByteArray) {
        hostOut?.let { out ->
            runCatching { out.write(pcm) }.onFailure { AppLogger.w("CV:SecretaryAudio", "host pipe write: ${it.message}") }
            val ms = pcm.size / 2 * 1000L / sampleRate
            hostPlayedBy = maxOf(hostPlayedBy, SystemClock.elapsedRealtime()) + ms
            if (monitor) runCatching { monitorTrack().write(pcm, 0, pcm.size) }
            return
        }
        val t = track ?: return
        t.write(pcm, 0, pcm.size)
        framesWritten += pcm.size / 2
    }

    /** Waits (max [timeoutMs]) until everything written has been played. */
    open fun drain(timeoutMs: Long = 30_000) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        if (synchronized(this) { hostOut } != null) {
            // The host plays it; we know only how much we sent, so wait for its playing time.
            val wait = synchronized(this) { hostPlayedBy } - SystemClock.elapsedRealtime()
            if (wait > 0) SystemClock.sleep(minOf(wait + 150, timeoutMs))
            return
        }
        while (SystemClock.elapsedRealtime() < until) {
            val t = synchronized(this) { track } ?: return
            val played = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(framesWritten)
            if (played >= framesWritten) return
            SystemClock.sleep(40)
        }
    }

    /** Barge-in: drop what is queued, at once. */
    @Synchronized
    open fun stopNow() {
        if (hostOut != null) {
            ShellCallAudio.flush(); hostPlayedBy = 0
            monitorTrack?.let { runCatching { it.pause(); it.flush(); it.play() } }
        }
        track?.let { runCatching { it.pause(); it.flush() } }
        framesWritten = 0
    }

    @Synchronized
    open fun close() {
        // End of stream tells the host to play out what is queued, then release its track.
        hostPipe?.let { runCatching { it.close() } }
        hostPipe = null; hostOut = null
        monitorTrack?.let { runCatching { it.stop() }; it.release() }
        monitorTrack = null
        if (speakerOn && route != AudioRoute.IN_CALL_SPEAKERPHONE) speakerphone(false)
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
        if (route == AudioRoute.IN_CALL_SPEAKERPHONE) speakerphone(false)
    }

    private fun monitorTrack(): AudioTrack = monitorTrack ?: AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), sampleRate))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build().also { it.play(); monitorTrack = it }

    /** Loudspeaker for the call's audio on this phone (used by the in-call speaker toggle too). */
    @Suppress("DEPRECATION")
    fun speakerphone(on: Boolean) {
        speakerOn = on
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { audio.setCommunicationDevice(it) }
            else audio.clearCommunicationDevice()
        } else {
            audio.isSpeakerphoneOn = on
        }
    }
}

/**
 * The shell-uid recorder host's secretary audio (see server.SecretaryCallAudio). Every call tolerates
 * a host without these methods (an older build left running) or no host at all: null / no-op, and the
 * caller falls back to the app's own path.
 */
internal object ShellCallAudio {
    private const val TAG = "CV:SecretaryAudio"

    fun openCapture(rate: Int): ParcelFileDescriptor? = call("openCapture") { it.openSecretaryCapture(rate) }

    fun openPlayback(rate: Int): ParcelFileDescriptor? = call("openPlayback") { it.openSecretaryPlayback(rate) }

    fun flush() { call("flush") { it.flushSecretaryPlayback() } }

    fun reset() { call("reset") { it.closeSecretaryAudio() } }

    private fun <T> call(what: String, block: (com.baba.callvault.server.IRecorderService) -> T?): T? {
        val svc = RecorderConnection.service ?: run { AppLogger.w(TAG, "$what: recorder host not connected"); return null }
        return runCatching { block(svc) }
            .onSuccess { if (it == null && what.startsWith("open")) AppLogger.w(TAG, "$what: the host refused") }
            .onFailure { AppLogger.w(TAG, "$what: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }
}
