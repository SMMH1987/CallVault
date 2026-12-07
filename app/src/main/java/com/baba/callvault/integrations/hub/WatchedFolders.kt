/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Folders of past recordings the employee picked (Samsung's own call recorder, or a folder made for
 * Hamdabir), and what became of each file in them.
 *
 * The company decides the network and how often the folders are scanned (hub settings
 * phone_setup.import_network / import_scan_hours, the single source of settings); the folders
 * themselves can only be chosen on the phone, because Android grants a folder only to a user's tap.
 */
object WatchedFolders {

    data class Folder(val uri: String, val fromMs: Long)

    /** any = Wi-Fi or mobile data; wifi = unmetered only; wifi_charging = unmetered and charging. */
    enum class Network(val key: String) { ANY("any"), WIFI("wifi"), WIFI_CHARGING("wifi_charging") }

    val SCAN_HOURS = listOf(1, 3, 6, 12, 24)

    private const val PREFS = "watched_folders"
    private const val LEDGER = "watched_ledger"
    private const val K_FOLDERS = "folders"
    private const val K_NETWORK = "network"
    private const val K_HOURS = "scan_hours"
    private const val WORK_PERIODIC = "watched_folders_scan"
    private const val WORK_NOW = "watched_folders_scan_now"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun folders(c: Context): List<Folder> = runCatching {
        val a = JSONArray(prefs(c).getString(K_FOLDERS, "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> Folder(o.getString("uri"), o.optLong("from", 0)) } }
    }.getOrDefault(emptyList())

    private fun save(c: Context, list: List<Folder>) = prefs(c).edit {
        putString(K_FOLDERS, JSONArray(list.map { JSONObject().put("uri", it.uri).put("from", it.fromMs) }).toString())
    }

    fun add(c: Context, uri: Uri, fromMs: Long = 0) {
        // Kept across restarts: without this, Android forgets the folder at the next reboot.
        if (uri.scheme != "file") {
            runCatching { c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        save(c, folders(c).filter { it.uri != uri.toString() } + Folder(uri.toString(), fromMs))
        scanNow(c)
    }

    fun remove(c: Context, uri: String) {
        runCatching { c.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        save(c, folders(c).filter { it.uri != uri })
        schedule(c)
    }

    fun setFrom(c: Context, uri: String, fromMs: Long) {
        save(c, folders(c).map { if (it.uri == uri) it.copy(fromMs = fromMs) else it })
        scanNow(c)
    }

    fun network(c: Context): Network =
        Network.entries.firstOrNull { it.key == prefs(c).getString(K_NETWORK, null) } ?: Network.ANY

    fun scanHours(c: Context): Int = prefs(c).getInt(K_HOURS, 6).takeIf { it in SCAN_HOURS } ?: 6

    fun setNetwork(c: Context, n: Network) { prefs(c).edit { putString(K_NETWORK, n.key) }; schedule(c, replace = true) }

    fun setScanHours(c: Context, h: Int) {
        if (h !in SCAN_HOURS) return
        prefs(c).edit { putInt(K_HOURS, h) }
        schedule(c, replace = true)
    }

    /** From the hub's phone setup. Unknown values are ignored, so an old app never breaks on a new hub. */
    fun applySetup(c: Context, network: String?, hours: Int?) {
        val n = Network.entries.firstOrNull { it.key == network }
        val h = hours?.takeIf { it in SCAN_HOURS }
        if (n == null && h == null) return
        val changed = (n != null && n != network(c)) || (h != null && h != scanHours(c))
        prefs(c).edit { n?.let { putString(K_NETWORK, it.key) }; h?.let { putInt(K_HOURS, it) } }
        if (changed) schedule(c, replace = true)
    }

    fun constraints(c: Context): Constraints = when (network(c)) {
        Network.ANY -> Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        Network.WIFI -> Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        Network.WIFI_CHARGING -> Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresCharging(true).build()
    }

    fun schedule(c: Context, replace: Boolean = false) {
        val wm = WorkManager.getInstance(c)
        if (folders(c).isEmpty()) {
            wm.cancelUniqueWork(WORK_PERIODIC)
            return
        }
        val req = PeriodicWorkRequestBuilder<WatchedFolderWorker>(scanHours(c).toLong(), TimeUnit.HOURS)
            .setConstraints(constraints(c)).build()
        wm.enqueueUniquePeriodicWork(
            WORK_PERIODIC,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
    }

    /** Right after a folder is added, and to continue a long first scan in the next run. */
    fun scanNow(c: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        schedule(c)
        if (folders(c).isEmpty()) return
        WorkManager.getInstance(c).enqueueUniqueWork(
            WORK_NOW, policy,
            OneTimeWorkRequestBuilder<WatchedFolderWorker>().setConstraints(constraints(c)).build(),
        )
    }

    // ---- ledger: what happened to each file, so nothing is hashed or sent twice ----

    enum class State { SENT, DUPLICATE, EXISTS_OTHER, PERSONAL, NO_DATE, FAILED }

    data class Entry(val size: Long, val modified: Long, val sha256: String, val state: State)

    private fun ledger(c: Context) = c.getSharedPreferences(LEDGER, Context.MODE_PRIVATE)

    fun entry(c: Context, fileUri: String): Entry? = ledger(c).getString(fileUri, null)?.let(::decode)

    fun record(c: Context, fileUri: String, e: Entry) = ledger(c).edit { putString(fileUri, encode(e)) }

    internal fun encode(e: Entry) = "${e.size}|${e.modified}|${e.sha256}|${e.state.name}"

    internal fun decode(v: String): Entry? = v.split('|').let {
        runCatching { Entry(it[0].toLong(), it[1].toLong(), it[2], State.valueOf(it[3])) }.getOrNull()
    }

    /** Counts per state, for the settings row. */
    fun counts(c: Context): Map<State, Int> =
        ledger(c).all.values.mapNotNull { (it as? String)?.let(::decode)?.state }.groupingBy { it }.eachCount()
}
