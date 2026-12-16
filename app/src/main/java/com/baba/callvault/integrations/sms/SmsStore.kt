/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * The gateway's small on-phone state: the hub config, today's send times, the ids already sent (so a
 * re-leased message never goes twice), and results waiting for the network. Results are queued here
 * first and sent later, so nothing is lost when the phone is offline.
 */
internal class SmsStore private constructor(context: Context, @Suppress("UNUSED_PARAMETER") shared: Unit) {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun configJson(): String? = prefs.getString(CONFIG, null)
    fun config(): SmsConfig? = SmsConfig.parse(configJson())
    fun saveConfig(json: String) = prefs.edit { putString(CONFIG, json) }

    /**
     * Send times of one SIM. Times from before the per-SIM count (the plain [SENT_AT] list) count for
     * every SIM until they are a day old, so an app update never resets a cap.
     */
    fun sentAt(slot: Int): List<Long> = longs(SENT_AT) + longs(SENT_AT + "_" + slot)

    /** All SIMs together, for the settings screen. */
    fun sentToday(now: Long = System.currentTimeMillis()): Int =
        prefs.all.keys.filter { it.startsWith(SENT_AT) }.sumOf { SmsRules.prune(longs(it), now).size }

    fun wasSent(id: String): Boolean = strings(SENT_IDS).contains(id)

    /** Records a message as handed to the radio: counts toward the cap and is never sent again. */
    @Synchronized
    fun markSending(id: String, slot: Int, now: Long) {
        val key = SENT_AT + "_" + slot
        val times = SmsRules.prune(longs(key), now) + now
        val ids = (strings(SENT_IDS) + id).takeLast(MAX_IDS)
        prefs.edit {
            putString(key, JSONArray(times).toString())
            putString(SENT_IDS, JSONArray(ids).toString())
        }
    }

    /** Queues one status line for POST /v1/sms/status. */
    @Synchronized
    fun queueStatus(id: String, status: String, error: String? = null, at: Long = System.currentTimeMillis()) {
        val line = JSONObject().put("id", id).put("status", status).put("at_ms", at)
        if (error != null) line.put("error", error)
        append(STATUS_QUEUE, line)
    }

    /** Queues one incoming SMS for POST /v1/sms/inbound. */
    @Synchronized
    fun queueInbound(message: JSONObject) = append(INBOUND_QUEUE, message)

    /** Takes everything queued under [key]; [putBack] restores it when the upload failed. */
    @Synchronized
    fun drain(key: String): JSONArray {
        val arr = array(key)
        prefs.edit { remove(key) }
        return arr
    }

    @Synchronized
    fun putBack(key: String, items: JSONArray) {
        val merged = JSONArray()
        for (i in 0 until items.length()) merged.put(items.get(i))
        val newer = array(key)
        for (i in 0 until newer.length()) merged.put(newer.get(i))
        prefs.edit { putString(key, trimmed(merged).toString()) }
    }

    /**
     * One part of a multipart SMS came back from the radio. Returns the final result once every part
     * has: "sent" when all went out, otherwise the first error. Null while parts are still pending.
     */
    @Synchronized
    fun partResult(id: String, kind: String, total: Int, ok: Boolean, error: String?): Pair<String, String?>? {
        val all = runCatching { JSONObject(prefs.getString(PARTS, "{}")!!) }.getOrDefault(JSONObject())
        val key = "$kind:$id"
        val p = all.optJSONObject(key) ?: JSONObject().put("done", 0)
        p.put("done", p.optInt("done") + 1)
        if (!ok && !p.has("error")) p.put("error", error ?: "unknown")
        val finished = p.optInt("done") >= total
        if (finished) all.remove(key) else all.put(key, p)
        prefs.edit { putString(PARTS, all.toString()) }
        if (!finished) return null
        return if (p.has("error")) "failed" to p.optString("error") else (if (kind == "delivered") "delivered" else "sent") to null
    }

    private fun append(key: String, item: JSONObject) {
        val arr = array(key)
        arr.put(item)
        prefs.edit { putString(key, trimmed(arr).toString()) }
    }

    /** Keeps the newest [MAX_QUEUE] entries, so a phone offline for weeks cannot grow without bound. */
    private fun trimmed(arr: JSONArray): JSONArray {
        if (arr.length() <= MAX_QUEUE) return arr
        val out = JSONArray()
        for (i in arr.length() - MAX_QUEUE until arr.length()) out.put(arr.get(i))
        return out
    }

    private fun array(key: String): JSONArray =
        runCatching { JSONArray(prefs.getString(key, "[]")!!) }.getOrDefault(JSONArray())

    private fun longs(key: String): List<Long> = array(key).let { a -> (0 until a.length()).map { a.optLong(it) } }
    private fun strings(key: String): List<String> = array(key).strings()

    companion object {
        @Volatile private var instance: SmsStore? = null

        /** One shared store: its @Synchronized only protects the queues when every caller uses the same object. */
        operator fun invoke(context: Context): SmsStore =
            instance ?: synchronized(this) { instance ?: SmsStore(context.applicationContext, Unit).also { instance = it } }

        private const val FILE = "sms_gateway"
        private const val CONFIG = "config"
        private const val SENT_AT = "sent_at"
        private const val SENT_IDS = "sent_ids"
        private const val PARTS = "parts"
        const val STATUS_QUEUE = "status_queue"
        const val INBOUND_QUEUE = "inbound_queue"
        private const val MAX_IDS = 500
        private const val MAX_QUEUE = 1000
    }
}
