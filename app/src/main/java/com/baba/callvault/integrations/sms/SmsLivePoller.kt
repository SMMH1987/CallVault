/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import android.content.Context
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Near-instant SMS: while the app's permanent foreground service is up, this loop keeps one
 * long-poll request open to the hub (GET /v1/sms/outbox?wait=50). The hub answers the moment a
 * message is queued, so a message reaches the SIM in about a second instead of waiting for
 * WorkManager's 15-minute minimum period. Why this is allowed: the 15-minute floor applies only
 * to scheduled background work; a visible foreground service may hold a network connection.
 * The periodic worker stays as the safety net when the service is not running.
 */
internal object SmsLivePoller {

    private const val WAIT_SECONDS = 50          // hub caps at 55; the Cloudflare tunnel cuts idle at ~100 s
    private const val CONFIG_EVERY_MS = 5L * 60 * 1000
    private const val IDLE_MS = 60_000L          // gateway off: look again in a minute
    private const val MAX_BACKOFF_MS = 60_000L
    private const val BATCH = 10
    private const val OLD_HUB_PAUSE_MS = 30_000L
    private const val BUDGET_MS = 8L * 60 * 1000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null

    /** Idempotent: a second start while running does nothing. */
    @Synchronized
    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = scope.launch { loop(app) }
        AppLogger.i(SmsGateway.TAG, "Live SMS poller started")
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.loop(context: Context) {
        var config: SmsConfig? = null
        var configAt = 0L
        var backoff = 5_000L
        while (isActive) {
            val client = SmsGateway.client(context)
            if (client == null) { config = null; delay(IDLE_MS); continue }
            try {
                if (config == null || System.currentTimeMillis() - configAt > CONFIG_EVERY_MS) {
                    val raw = client.config()
                    SmsStore(context).saveConfig(raw)
                    config = SmsConfig.parse(raw)
                    configAt = System.currentTimeMillis()
                }
                val cfg = config
                if (cfg == null || !cfg.enabled) { delay(IDLE_MS); continue }
                val capWait = SmsRules.capWaitMs(SmsStore(context).sentAt(), cfg.dailyCap, System.currentTimeMillis())
                if (capWait > 0) { delay(capWait.coerceAtMost(IDLE_MS * 10)); continue }   // don't lease what we can't send
                val asked = System.currentTimeMillis()
                val items = client.outboxWait(BATCH, WAIT_SECONDS)
                SmsGateway.process(context, cfg, items, BUDGET_MS)
                // An older hub ignores `wait` and answers an empty queue at once. Without this pause
                // the loop would hit it non-stop; with it, such a hub is simply polled every 30 s.
                if (items.isEmpty() && System.currentTimeMillis() - asked < 5_000) delay(OLD_HUB_PAUSE_MS)
                backoff = 5_000L
            } catch (e: IOException) {
                // No network, hub restarting, or a proxy cut the open request: wait, then try again,
                // doubling the wait up to a minute so a long outage does not drain the battery.
                AppLogger.w(SmsGateway.TAG, "Live poll failed, retry in ${backoff / 1000} s: ${e.message}")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }
}
