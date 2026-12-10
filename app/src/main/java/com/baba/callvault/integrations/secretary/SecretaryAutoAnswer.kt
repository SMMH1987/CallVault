/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.modules.AppModule
import com.baba.callvault.system.modules.FeatureFlags
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wires [SecretaryPolicy] to real calls: while a call rings it asks the policy once a second, answers
 * through Telecom when a mode matches, and starts [LiveSecretary] in the call once the line is up.
 *
 * Why a clock and not the ring tone: Android reports RINGING once, not each ring. One ring cycle is
 * counted as [RING_CYCLE_MS] (1 s tone + 4 s pause, the ITU-T E.180 cadence used by Iranian networks),
 * so "after 4 rings" means 4 cycles after the call started ringing.
 *
 * Safety: nothing happens unless the secretary module is on, the cached agent profile says
 * secretary_enabled, and the user granted ANSWER_PHONE_CALLS. Numbers in never_answer are never answered.
 */
internal object SecretaryAutoAnswer {
    private const val TAG = "CV:SecAuto"
    const val RING_CYCLE_MS = 5_000L

    /** Pure helpers, unit-tested without Android. */
    fun ringsAfter(elapsedMs: Long): Int = 1 + (elapsedMs.coerceAtLeast(0) / RING_CYCLE_MS).toInt()

    /** New "unanswered in a row" after a call: reset when answered (by anyone), +1 when it rang out. */
    fun nextUnanswered(current: Int, answered: Boolean): Int = if (answered) 0 else current + 1

    fun config(profileJson: String?): SecretaryConfig? = profileJson?.let {
        runCatching { JSONObject(it) }.getOrNull()?.let { o -> SecretaryConfig.fromFlat { k ->
            // org.json arrays are not Iterable: turn never_answer into a List so the policy reads it.
            when (val v = o.opt(k)) {
                null, JSONObject.NULL -> null
                is JSONArray -> List(v.length()) { i -> v.opt(i) }
                is JSONObject -> v.keys().asSequence().associateWith { v.opt(it) }   // day_hours
                else -> v
            }
        } }
    }

    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "secretary-ring") }
    private var poll: ScheduledFuture<*>? = null
    private var ringing = false
    private var offhook = false
    private var weAnswered = false
    /** The policy said answer; the hub session is being opened before we pick up. */
    private var preparing = false
    private var number: String? = null

    /** The number to keep when RINGING arrives again: the first broadcast often has none. */
    internal fun laterNumber(current: String?, incoming: String?): String? =
        if (current.isNullOrBlank() && !incoming.isNullOrBlank()) incoming else current

    @Synchronized
    fun onState(context: Context, state: Int, phoneNumber: String?) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                // Android sends RINGING twice: first without the number, then (with READ_CALL_LOG) with it.
                // Keep the number from the second one; otherwise leave a ringing or busy line alone.
                if (ringing || offhook) { if (ringing) number = laterNumber(number, phoneNumber); return }
                ringing = true; weAnswered = false; number = phoneNumber
                val app = context.applicationContext
                val cfg = activeConfig(app) ?: return
                val started = System.currentTimeMillis()
                poll = timer.scheduleWithFixedDelay({ tick(app, cfg, started) }, 0, 1, TimeUnit.SECONDS)
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                poll?.cancel(false)
                if (ringing && !offhook) {
                    offhook = true
                    if (weAnswered) LiveSecretary.onLineUp()
                    // A person picked up while the session was still opening: the call is theirs.
                    else if (preparing) LiveSecretary.onCallEnded()
                }
                preparing = false
                ringing = false
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                poll?.cancel(false)
                if (weAnswered || preparing) LiveSecretary.onCallEnded()
                preparing = false
                if (ringing || offhook) {
                    val prefs = AppPreferences(context)
                    prefs.setSecretaryUnansweredInARow(nextUnanswered(prefs.getSecretaryUnansweredInARow(), answered = offhook))
                }
                ringing = false; offhook = false; weAnswered = false; number = null
            }
        }
    }

    private fun activeConfig(app: Context): SecretaryConfig? {
        if (!FeatureFlags.isEnabled(AppModule.SECRETARY)) return null
        val cfg = config(AppPreferences(app).getSecretaryProfileCache()) ?: return null
        if (!cfg.enabled || cfg.modes.isEmpty() || cfg.modes == setOf(ActivationMode.MANUAL)) return null
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.w(TAG, "Secretary would answer, but ANSWER_PHONE_CALLS is not granted")
            return null
        }
        return cfg
    }

    private fun tick(app: Context, cfg: SecretaryConfig, started: Long) {
        val now = cfg.now()                    // the business's clock (hub timezone), not the phone's
        // Read each tick: the number may arrive with the second RINGING broadcast (never_answer and
        // known-contact rules must see it).
        val known = isKnownContact(app, number)
        val ctx = CallContext(
            number = number, ringCount = ringsAfter(System.currentTimeMillis() - started),
            unansweredInARow = AppPreferences(app).getSecretaryUnansweredInARow(),
            day = now.dayOfWeek, time = now.toLocalTime(), isKnownContact = known, lineBusy = false,
        )
        val d = SecretaryPolicy.decide(cfg, ctx)
        if (d is Decision.Answer) {
            poll?.cancel(false)
            AppLogger.i(TAG, "Secretary will answer: mode=${d.reason.key}, rings=${ctx.ringCount}; opening the session first")
            synchronized(this) { preparing = true }
            SecretaryTiming.stage("decided")
            // The session (hub + speech keys) opens WHILE it still rings, and we pick up only when it
            // is ready: no 8 s of silence after answering, and no answer at all if it cannot start.
            startSecretary(app, number) {
                synchronized(this) { if (preparing && ringing) answer(app) }
            }
        }
    }

    @SuppressLint("MissingPermission")   // checked in activeConfig
    private fun answer(app: Context) {
        synchronized(this) { weAnswered = true }
        runCatching { app.getSystemService(TelecomManager::class.java)?.acceptRingingCall() }
            .onFailure { synchronized(this) { weAnswered = false }; AppLogger.w(TAG, "acceptRingingCall failed: ${it.message}") }
    }

    private fun startSecretary(app: Context, phone: String?, answer: () -> Unit) {
        val prefs = AppPreferences(app)
        // In a carrier call only the in-call routes make sense; the speaker test is for trying voices.
        val route = AudioRoute.fromKey(prefs.getSecretaryAudioRoute()).takeIf { it.inCall } ?: AudioRoute.IN_CALL_DIRECT
        LiveSecretary.start(app, route, prefs.getSecretaryVoice().ifBlank { null }, phone, answer)
    }

    private fun isKnownContact(app: Context, phone: String?): Boolean {
        if (phone.isNullOrBlank() ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        return runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phone))
            app.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }
}
