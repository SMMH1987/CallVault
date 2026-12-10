/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.audio

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.server.DualTrackRecorderSession

/**
 * The bit rate a recording is actually encoded at, as opposed to the one stored in the settings.
 *
 * The two differ for dual-track capture: [DualTrackRecorderSession] raises any request below
 * [DualTrackRecorderSession.MIN_STEREO_BIT_RATE] so each side of the call keeps enough of it. Before
 * this existed, Settings and the details file both showed the stored request (e.g. 16 kbps) while the
 * file was encoded at 64 kbps (measured on an A56, 6 Dec 2026). Everything that shows or records a bit
 * rate goes through here, so the number shown is the number used.
 */
object EffectiveBitRate {

    /** Whether [sourceCliKey] records each side of the call on its own channel. */
    fun isDualTrack(sourceCliKey: String?): Boolean = sourceCliKey == ScrcpyAudioSource.VOICE_CALL_DUAL.cliKey

    /**
     * The floor a company may set for two-channel files (phone_setup.dual_min_bitrate), kept within
     * what still gives each side a usable voice: never below [DualTrackRecorderSession.ABSOLUTE_MIN_STEREO_BIT_RATE].
     */
    fun clampFloor(floor: Int): Int = maxOf(floor, DualTrackRecorderSession.ABSOLUTE_MIN_STEREO_BIT_RATE)

    /** The rate the encoder is asked for, given the stored request, the channels encoded and the floor. */
    fun forChannels(requested: Int, channels: Int, floor: Int = DualTrackRecorderSession.MIN_STEREO_BIT_RATE): Int =
        if (channels >= 2) maxOf(requested, clampFloor(floor)) else requested

    /** Same, from the configured source, for screens that show the setting before any recording exists. */
    fun forSource(sourceCliKey: String?, requested: Int, floor: Int = DualTrackRecorderSession.MIN_STEREO_BIT_RATE): Int =
        forChannels(requested, if (isDualTrack(sourceCliKey)) 2 else 1, floor)
}
