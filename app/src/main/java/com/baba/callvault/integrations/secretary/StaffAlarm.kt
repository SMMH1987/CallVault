/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.baba.callvault.utils.AppLogger

/**
 * Calls the staff to the phone when the secretary hands a call over: the alarm sound on the
 * phone's own loudspeaker plus vibration, until someone presses «جواب می‌دهم» or the wait ends.
 *
 * Why the alarm stream (USAGE_ALARM): during a call the ringer stream is held back, while an alarm
 * still plays out loud; the caller does not hear it because the microphone stays muted until the
 * button is pressed. Loudness follows the phone's alarm volume.
 */
internal object StaffAlarm {
    private var tone: Ringtone? = null
    private var buzzing: Vibrator? = null

    @Synchronized
    fun ring(context: Context, on: Boolean) {
        if (!on) { stop(); return }
        if (tone != null || buzzing != null) return
        runCatching {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            tone = RingtoneManager.getRingtone(context, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                isLooping = true
                play()
            }
        }.onFailure { AppLogger.w(TAG, "alarm sound: ${it.message}") }
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
            // 0.6 s on, 0.4 s off, repeated from index 0 until cancelled.
            buzzing = v?.apply { vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0)) }
        }.onFailure { AppLogger.w(TAG, "vibration: ${it.message}") }
        AppLogger.i(TAG, "staff called to the phone")
    }

    /** A single 300 ms buzz, no sound. */
    fun nudge(context: Context) {
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
        }.onFailure { AppLogger.w(TAG, "nudge: ${it.message}") }
    }

    @Synchronized
    private fun stop() {
        runCatching { tone?.stop() }
        runCatching { buzzing?.cancel() }
        tone = null; buzzing = null
    }

    private const val TAG = "CV:StaffAlarm"
}
