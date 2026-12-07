/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import org.json.JSONObject

/**
 * «سنجش اینترنت»: is this phone's internet good enough for the live secretary?
 *
 * The secretary streams the caller's voice at 8 KB/s (64 kbit/s); A56, 7 Dec 2026: one Wi-Fi uploaded
 * 9-12 KB/s and the text came 12-56 s late, the other uploaded 440-550 KB/s. Results carry LABELS only:
 * network kind, a 4-character id that tells two networks apart, VPN on/off, numbers. Never a host,
 * IP or Wi-Fi name (Siax, 7 Dec 2026), so they are safe on screen and on the hub.
 */
internal object NetCheck {

    data class Result(
        val network: String, val netId: String, val vpn: Boolean,
        val upKbps: Int?, val hubRttMs: Int?, val speechRttMs: Int?,
    ) {
        /** good: enough for a live call with room to spare; slow: works only when nothing else uses the line. */
        val verdict: String get() = when {
            network == "none" -> "bad"
            upKbps == null -> if ((hubRttMs ?: 9_999) < 800) "good" else "slow"
            upKbps >= GOOD_KBPS -> "good"
            upKbps >= MIN_KBPS -> "slow"
            else -> "bad"
        }

        fun toJson(source: String): JSONObject = JSONObject()
            .put("network", network).put("net_id", netId).put("vpn", vpn)
            .put("verdict", verdict).put("source", source)
            .also { j -> upKbps?.let { j.put("up_kbps", it) }; hubRttMs?.let { j.put("hub_rtt_ms", it) }; speechRttMs?.let { j.put("speech_rtt_ms", it) } }
    }

    /** Network kind, a short id and VPN, read without any permission beyond ACCESS_NETWORK_STATE. */
    fun network(context: Context): Triple<String, String, Boolean> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return Triple("other", "", false)
        val n = cm.activeNetwork ?: return Triple("none", "", false)
        val caps = cm.getNetworkCapabilities(n) ?: return Triple("other", "", false)
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        // The default gateway tells two Wi-Fi apart (192.168.12.1 vs 192.168.8.1) without the Wi-Fi name,
        // which would need the location permission. Only a 4-character hash of it leaves the phone.
        val gw = runCatching {
            cm.getLinkProperties(n)?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress
        }.getOrNull().orEmpty()
        return Triple(kind, if (gw.isEmpty()) "" else shortHash(kind + gw), vpn)
    }

    /** Full check (button, and after each secretary call): network, hub round trip, upload, speech-service connect. */
    fun run(context: Context, hub: SecretaryHubClient?, speechUrl: String?): Result {
        val (kind, id, vpn) = network(context)
        var rtt: Int? = null
        var up: Int? = null
        if (hub != null && kind != "none") {
            rtt = runCatching { hub.netProbe(0).toInt() }.getOrNull()
            val ms = runCatching { hub.netProbe(PROBE_BYTES) }.getOrNull()
            if (ms != null && ms > 0) {
                // The round trip of an empty post is taken out, so the number is the upload itself.
                val pure = (ms - (rtt ?: 0)).coerceAtLeast(ms / 4)
                up = (PROBE_BYTES * 8L / pure).toInt()       // bits per ms = kbit/s
            }
        }
        return Result(kind, id, vpn, up, rtt, speechUrl?.let { connectMs(it) })
    }

    /** TCP connect time to the speech service: no data, no key; the host never leaves this function. */
    fun connectMs(url: String): Int? = runCatching {
        val u = URI(url)
        val port = if (u.port > 0) u.port else 443
        Socket().use { s ->
            val t0 = android.os.SystemClock.elapsedRealtime()
            s.connect(InetSocketAddress(u.host, port), 5_000)
            (android.os.SystemClock.elapsedRealtime() - t0).toInt()
        }
    }.getOrNull()

    private fun shortHash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(2).joinToString("") { "%02x".format(it) }

    /** Upload needed: 64 kbit/s for the caller's voice (8 kHz G.711); 256+ leaves room for anything else. */
    const val MIN_KBPS = 96
    const val GOOD_KBPS = 256
    private const val PROBE_BYTES = 128 * 1024
}
