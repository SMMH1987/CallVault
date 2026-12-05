/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import java.net.URI
import java.net.URLDecoder

/**
 * The pairing link the hub prints as a QR when a phone is added:
 * `hamdabir://pair?url=https://hub.example&code=hdp_...` (current: a single-use, short-lived code the
 * app trades for its own key at POST /v1/pair/claim), or the older `...&key=hdv_...` (the key itself).
 *
 * Plain JVM code (no android.net.Uri) so it is unit-tested without a device. It is strict on purpose:
 * any app or web page can open a `hamdabir://` link, so a link that would point the phone's recordings
 * at a plain-HTTP server, or carry something that is not a device key, is refused before the user is
 * even asked. Plain HTTP is allowed only for the emulator's and the phone's own loopback addresses.
 */
object PairLink {
    /** Exactly one of [key] and [code] is set. */
    data class Pair(val url: String, val key: String?, val code: String? = null) {
        val host: String get() = URI(url).host.orEmpty()
    }

    private val KEY = Regex("^hdv_[A-Za-z0-9_-]{16,200}$")
    private val CODE = Regex("^hdp_[A-Za-z0-9_-]{16,200}$")
    private val LOCAL = setOf("10.0.2.2", "127.0.0.1", "localhost")

    fun parse(link: String?): Pair? {
        val uri = runCatching { URI(link ?: return null) }.getOrNull() ?: return null
        if (!uri.scheme.equals("hamdabir", true) || !uri.host.equals("pair", true)) return null
        val q = uri.rawQuery?.split('&')?.mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }?.toMap() ?: return null
        val key = q["key"]?.trim().orEmpty()
        val code = q["code"]?.trim().orEmpty()
        val url = q["url"]?.trim()?.trimEnd('/').orEmpty()
        val hasKey = KEY.matches(key)
        val hasCode = CODE.matches(code)
        if (hasKey == hasCode) return null   // neither, or both: not a link the hub makes
        val server = runCatching { URI(url) }.getOrNull() ?: return null
        val host = server.host ?: return null
        val ok = when (server.scheme?.lowercase()) {
            "https" -> true
            "http" -> host in LOCAL
            else -> false
        }
        if (!ok || server.userInfo != null || server.rawQuery != null || server.rawFragment != null) return null
        return if (hasCode) Pair(url, key = null, code = code) else Pair(url, key = key)
    }
}
