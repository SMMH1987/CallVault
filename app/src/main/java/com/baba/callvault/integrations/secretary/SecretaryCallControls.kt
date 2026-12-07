/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.R

/**
 * The controls while the secretary holds a carrier call. The phone is usually on a desk or in a
 * pocket, so the controls live in a notification (lock screen too), like Google's Call Screen and
 * Samsung's Bixby text call, which both let the owner take the call over with one tap:
 *
 *  «من ادامه می‌دهم»  the secretary says the hand-over sentence, then the phone's microphone opens.
 *  «بلندگو روشن/خاموش» hear the caller and the secretary in the room. The microphone stays muted.
 */
class SecretaryCallControls : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TAKEOVER -> { LiveSecretary.takeover(); hide(context) }
            ACTION_SPEAKER -> LiveSecretary.setSpeaker(intent.getBooleanExtra(EXTRA_ON, false))
        }
    }

    companion object {
        private const val CHANNEL = "secretary_call"
        private const val ID = 7301
        private const val ACTION_TAKEOVER = "ir.hamdabir.secretary.TAKEOVER"
        private const val ACTION_SPEAKER = "ir.hamdabir.secretary.SPEAKER"
        private const val EXTRA_ON = "on"

        @SuppressLint("MissingPermission")   // without POST_NOTIFICATIONS notify throws; runCatching keeps the call going
        internal fun show(context: Context, speaker: Boolean) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "منشی در تماس", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null); enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                })
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("منشی هوشمند پشت خط است")
                .setContentText("میکروفون گوشی بسته است. برای صحبت «من ادامه می‌دهم» را بزنید.")
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(0, "من ادامه می‌دهم", pending(context, 1, Intent(ACTION_TAKEOVER)))
                .addAction(0, if (speaker) "پخش روی گوشی" else "پخش روی بلندگو",
                    pending(context, 2, Intent(ACTION_SPEAKER).putExtra(EXTRA_ON, !speaker)))
                .build()
            runCatching { NotificationManagerCompat.from(context).notify(ID, n) }   // no POST_NOTIFICATIONS: no controls
        }

        internal fun hide(context: Context) {
            runCatching { NotificationManagerCompat.from(context).cancel(ID) }
        }

        private fun pending(context: Context, code: Int, intent: Intent) = PendingIntent.getBroadcast(
            context, code, intent.setClass(context, SecretaryCallControls::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}
