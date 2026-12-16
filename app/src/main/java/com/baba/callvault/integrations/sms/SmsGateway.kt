/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.hub.Hub
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * The SIM gateway: this phone sends the hub's queued SMS with its own SIM card and forwards incoming
 * SMS from allowed senders (bank deposits). It replaces the separate gateway phone, the sms-gate.app
 * app and the modem worker on server 7. Off by default; it runs only when the hub sync is on, the
 * switch in Settings is on, the hub's config says enabled, and the SMS permissions are granted.
 */
internal object SmsGateway {

    const val TAG = "CV:SmsGateway"

    val PERMISSIONS = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE)

    fun hasPermissions(context: Context) = PERMISSIONS.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    /** The hub client when every local condition holds; the hub's own switch is checked by the workers. */
    fun client(context: Context): SmsHubClient? {
        if (!com.baba.callvault.system.modules.FeatureFlags.isEnabled(com.baba.callvault.system.modules.AppModule.SMS_GATEWAY)) return null
        if (!AppPreferences(context).isSmsGatewayEnabled() || !Hub.isOn(context) || !hasPermissions(context)) return null
        val prefs = AppPreferences(context)
        return SmsHubClient(prefs.getAvanegarServerUrl(), prefs.getAvanegarDeviceKey())
    }

    fun apply(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (client(context) == null) {
            wm.cancelUniqueWork(PERIODIC)
            return
        }
        val request = PeriodicWorkRequestBuilder<SmsOutboxWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        runNow(context)
    }

    fun runNow(context: Context) {
        if (client(context) == null) return
        val request = OneTimeWorkRequestBuilder<SmsOutboxWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
    }

    /** Sends the queued results and incoming SMS; retried with backoff until the hub has them. */
    fun flushReports(context: Context) {
        val request = OneTimeWorkRequestBuilder<SmsReportWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(REPORT, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Hands one message to the radio. The result comes back to [SmsResultReceiver]. */
    @SuppressLint("MissingPermission")
    private fun send(context: Context, item: OutboxItem, slot: Int) {
        val manager = managerFor(context, slot)
        val parts = manager.divideMessage(item.text)
        val sent = ArrayList<PendingIntent>()
        val delivered = ArrayList<PendingIntent>()
        parts.indices.forEach { i ->
            sent += resultIntent(context, item.id, KIND_SENT, parts.size, i)
            delivered += resultIntent(context, item.id, KIND_DELIVERED, parts.size, i)
        }
        manager.sendMultipartTextMessage(item.to, null, parts, sent, delivered)
    }

    @SuppressLint("MissingPermission")
    private fun managerFor(context: Context, slot: Int?): SmsManager {
        val subId = slot?.let {
            context.getSystemService(SubscriptionManager::class.java)
                ?.getActiveSubscriptionInfoForSimSlotIndex(it)?.subscriptionId
        } ?: SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(subId) else base
        } else {
            @Suppress("DEPRECATION")
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) SmsManager.getSmsManagerForSubscriptionId(subId)
            else SmsManager.getDefault()
        }
    }

    private fun resultIntent(context: Context, id: String, kind: String, total: Int, part: Int): PendingIntent {
        val intent = Intent(context, SmsResultReceiver::class.java).apply {
            action = "com.baba.callvault.SMS_$kind"
            // A distinct data URI per part keeps the PendingIntents from replacing each other.
            data = android.net.Uri.parse("callvault-sms://$kind/${android.net.Uri.encode(id)}/$part")
            putExtra(EXTRA_ID, id)
            putExtra(EXTRA_KIND, kind)
            putExtra(EXTRA_TOTAL, total)
        }
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }


    /** One send at a time across the periodic worker and the live poller, so the SIM gap and cap hold. */
    private val sendLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Sends leased [items] within the SIM limits (gap, daily cap, test mode), then uploads the results.
     * Shared by [SmsOutboxWorker] (every 15 minutes) and [SmsLivePoller] (within about a second).
     */
    suspend fun process(context: Context, config: SmsConfig, items: List<OutboxItem>, budgetMs: Long) {
        if (items.isEmpty()) return
        sendLock.withLock {
            withCpuAwake(context, budgetMs) {
                coroutineScope {   // each SIM has its own gap and cap, so two SIMs send side by side
                    items.groupBy { slotFor(context, it.simSlot ?: config.defaultSimSlot) }
                        .forEach { (slot, lane) -> launch { sendLane(context, config.forSlot(slot), slot, lane, budgetMs) } }
                }
            }
        }
        flushReports(context)
    }

    private suspend fun sendLane(context: Context, config: SmsConfig, slot: Int, items: List<OutboxItem>, budgetMs: Long) {
        val store = SmsStore(context)
        val started = System.currentTimeMillis()
        for (item in items) {
            if (System.currentTimeMillis() - started > budgetMs) break
            if (store.wasSent(item.id)) continue   // leased again before our result reached the hub
            var decision = SmsRules.decide(item, config, store.sentAt(slot), System.currentTimeMillis(), BuildConfig.DEBUG)
            if (decision is SendDecision.Wait) {
                delay(decision.millis)
                decision = SmsRules.decide(item, config, store.sentAt(slot), System.currentTimeMillis(), BuildConfig.DEBUG)
            }
            when (decision) {
                SendDecision.Send -> {
                    awaitAndroidLimit(managerFor(context, slot).divideMessage(item.text).size)
                    store.markSending(item.id, slot, System.currentTimeMillis())
                    try {
                        send(context, item, slot)
                        store.queueStatus(item.id, "queued")
                        AppLogger.i(TAG, "Handed ${item.id} (${item.kind}) to SIM ${slot + 1}")
                    } catch (e: Exception) {
                        store.queueStatus(item.id, "failed", "send_error: ${e.javaClass.simpleName}")
                        AppLogger.e(TAG, "Send ${item.id} failed: ${e.message}")
                    }
                }
                is SendDecision.Refuse -> store.queueStatus(item.id, "failed", decision.reason)
                SendDecision.CapReached -> { AppLogger.w(TAG, "Daily cap of SIM ${slot + 1} reached"); break }
                is SendDecision.Wait -> break
            }
        }
    }

    /**
     * The SIM that will really send: the wanted slot when a SIM is in it, else the phone's default SMS
     * SIM. Resolved before counting, so a message is always counted on the SIM it leaves from.
     */
    private fun slotFor(context: Context, wanted: Int?): Int {
        val active = SimSlots.active(context)
        return wanted?.takeIf { w -> active.any { it.slot == w } }
            ?: SimSlots.slotForSubscription(context, SubscriptionManager.getDefaultSmsSubscriptionId())
            ?: active.firstOrNull()?.slot ?: 0
    }

    /** Until some SIM may send again under its cap; 0 = one may now. Checked before leasing. */
    fun capWaitMs(context: Context, config: SmsConfig): Long {
        val slots = config.simLimits.keys.ifEmpty { setOf(config.defaultSimSlot) }.map { slotFor(context, it) }
        val now = System.currentTimeMillis()
        return slots.minOf { SmsRules.capWaitMs(SmsStore(context).sentAt(it), config.forSlot(it).dailyCap, now) }
    }

    private val partTimes = ArrayList<Long>()
    private val partLock = kotlinx.coroutines.sync.Mutex()

    /** Holds [parts] places in Android's own per-minute limit, waiting for room when it is full. */
    private suspend fun awaitAndroidLimit(parts: Int) = partLock.withLock {
        val wait = SmsRules.androidWaitMs(partTimes, parts, System.currentTimeMillis())
        if (wait > 0) delay(wait)
        val now = System.currentTimeMillis()
        partTimes.removeAll { now - it > SmsRules.ANDROID_WINDOW_MS }
        repeat(parts) { partTimes += now }
    }

    /**
     * delay() does not advance while the CPU sleeps, and with the screen off the CPU sleeps between
     * two sends: a 20 s gap took 34-49 s on the A56. The lock is held only while a batch is being sent.
     */
    private suspend fun withCpuAwake(context: Context, budgetMs: Long, block: suspend () -> Unit) {
        val lock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callvault:sms")
        lock.acquire(budgetMs + 60_000L)
        try { block() } finally { if (lock.isHeld) lock.release() }
    }

    private const val PERIODIC = "sms_outbox"
    private const val NOW = "sms_outbox_now"
    private const val REPORT = "sms_report"
    const val KIND_SENT = "sent"
    const val KIND_DELIVERED = "delivered"
    const val EXTRA_ID = "id"
    const val EXTRA_KIND = "kind"
    const val EXTRA_TOTAL = "total"
}

/**
 * Pulls the hub's queue and sends it, one message at a time, within the SIM limits. Outgoing
 * connections only: the phone opens no port. A run stops after [BUDGET_MS] so it fits WorkManager's
 * ten-minute window; whatever is left is leased again on the next run.
 */
class SmsOutboxWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val client = SmsGateway.client(context) ?: return Result.success()
        val store = SmsStore(context)
        val config = try {
            client.config().also { store.saveConfig(it) }.let { SmsConfig.parse(it) }
        } catch (e: IOException) {
            AppLogger.w(SmsGateway.TAG, "Config fetch failed: ${e.message}")
            return Result.retry()
        } ?: return Result.success()
        if (!config.enabled) return Result.success()

        if (SmsGateway.capWaitMs(context, config) > 0) return Result.success()
        val items = try { client.outbox(BATCH) } catch (e: IOException) {
            AppLogger.w(SmsGateway.TAG, "Outbox fetch failed: ${e.message}")
            return Result.retry()
        }
        SmsGateway.process(context, config, items, BUDGET_MS)
        return Result.success()
    }

    private companion object {
        const val BATCH = 10
        const val BUDGET_MS = 8L * 60 * 1000
    }
}

/** Sends queued status lines and incoming SMS to the hub; puts them back if the hub cannot be reached. */
class SmsReportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val prefs = AppPreferences(applicationContext)
        if (!Hub.isOn(applicationContext)) return Result.success()
        val client = SmsHubClient(prefs.getAvanegarServerUrl(), prefs.getAvanegarDeviceKey())
        val store = SmsStore(applicationContext)
        var failed = false
        for ((key, upload) in listOf<Pair<String, (org.json.JSONArray) -> Unit>>(
            SmsStore.STATUS_QUEUE to client::reportStatus,
            SmsStore.INBOUND_QUEUE to client::inbound,
        )) {
            val items = store.drain(key)
            if (items.length() == 0) continue
            try {
                upload(items)
            } catch (e: IOException) {
                store.putBack(key, items)
                AppLogger.w(SmsGateway.TAG, "Report upload failed, will retry: ${e.message}")
                failed = true
            }
        }
        return if (failed) Result.retry() else Result.success()
    }
}

/** The radio's answer for one part of a message we sent: sent or failed, then delivered or not. */
class SmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(SmsGateway.EXTRA_ID) ?: return
        val kind = intent.getStringExtra(SmsGateway.EXTRA_KIND) ?: return
        val total = intent.getIntExtra(SmsGateway.EXTRA_TOTAL, 1)
        val ok = resultCode == Activity.RESULT_OK
        val error = if (ok) null else "${kind}_error_$resultCode"
        val final = SmsStore(context).partResult(id, kind, total, ok, error) ?: return
        SmsStore(context).queueStatus(id, final.first, final.second)
        SmsGateway.flushReports(context)
    }
}

/**
 * Incoming SMS. Forwarded only when (a) the sender is on the hub's allow-list (the bank's deposit
 * messages), or (b) customer SMS is on and a customer's mobile wrote to a WORK SIM and is not a
 * private number. Everything else stays private on the phone and is never read further.
 */
class SmsInboundReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!AppPreferences(context).isSmsGatewayEnabled()) return
        val config = SmsStore(context).config() ?: return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = messages.firstOrNull()?.displayOriginatingAddress
        val subId = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val slot = SimSlots.slotForSubscription(context, subId)
        val kind = SmsRules.classifyInbound(sender, slot, config)
        if (kind == SmsRules.Inbound.Keep) return
        val body = messages.joinToString("") { it.displayMessageBody.orEmpty() }
        val receivedAt = messages.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()
        SmsStore(context).queueInbound(
            JSONObject()
                .put("sender", sender)
                .put("body", body)
                .put("received_at", Hub.isoTime(receivedAt))
                .put("subscription_id", subId)
                .put("sim_slot", slot ?: JSONObject.NULL)
                // Stable per message, so the hub can drop a duplicate if the phone sends it twice.
                .put("device_sms_id", "in-$receivedAt-${(sender + body).hashCode()}")
        )
        SmsGateway.flushReports(context)
        AppLogger.i(SmsGateway.TAG, if (kind == SmsRules.Inbound.Bank) "Forwarding a bank SMS" else "Forwarding a customer SMS to the inbox")
    }
}

