/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.modules

/**
 * Every switchable part of the app. Each one has exactly one flag key, the same key that
 * hamdabir.yaml and the signed remote config use under "features". [demo] marks the modules
 * that the demo edition may contain at all; anything else is off there whatever the config says.
 */
enum class AppModule(val key: String, val demo: Boolean, val defaultOn: Boolean) {
    RECORDING("recording", demo = false, defaultOn = true),
    TRANSCRIPTION("transcription", demo = true, defaultOn = true),
    SUMMARY("summary", demo = false, defaultOn = true),
    SECRETARY("secretary", demo = true, defaultOn = true),
    SECRETARY_TAKEOVER("secretary_takeover", demo = true, defaultOn = true),
    SMS_GATEWAY("sms_gateway", demo = false, defaultOn = true),
    AUTO_SMS("auto_sms", demo = false, defaultOn = false),
    HUB_SYNC("hub_sync", demo = false, defaultOn = true),
    QR_PAIRING("qr_pairing", demo = false, defaultOn = true),
    BANK_SMS("bank_sms", demo = false, defaultOn = false),
    REMOTE_UPDATE("remote_update", demo = true, defaultOn = true),

    /** Recording notice before the secretary records and SMS opt-out; each part has its own switch in [ConsentConfig]. */
    CONSENT("consent", demo = true, defaultOn = true),

    /** Sends call-minute and SMS counts to the hub for per-company billing. */
    USAGE("usage", demo = false, defaultOn = true);

    companion object {
        fun fromKey(key: String): AppModule? = entries.firstOrNull { it.key == key }
    }
}
