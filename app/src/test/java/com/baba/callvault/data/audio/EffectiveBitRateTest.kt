package com.baba.callvault.data.audio

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.server.DualTrackRecorderSession
import org.junit.Assert.assertEquals
import org.junit.Test

class EffectiveBitRateTest {
    private val floor = DualTrackRecorderSession.MIN_STEREO_BIT_RATE
    private val dual = ScrcpyAudioSource.VOICE_CALL_DUAL.cliKey

    @Test fun `dual track raises a low request to the stereo floor`() =
        assertEquals(floor, EffectiveBitRate.forSource(dual, 16_000))

    @Test fun `dual track keeps a request above the floor`() =
        assertEquals(128_000, EffectiveBitRate.forSource(dual, 128_000))

    @Test fun `single channel keeps the request`() =
        assertEquals(16_000, EffectiveBitRate.forChannels(16_000, 1))

    @Test fun `a company floor of 48 kbps is used for two channels`() =
        assertEquals(48_000, EffectiveBitRate.forSource(dual, 24_000, 48_000))

    @Test fun `a floor below the safety minimum is raised to it`() =
        assertEquals(DualTrackRecorderSession.ABSOLUTE_MIN_STEREO_BIT_RATE, EffectiveBitRate.forSource(dual, 8_000, 8_000))

    @Test fun `two channels in a file raise the request`() =
        assertEquals(floor, EffectiveBitRate.forChannels(24_000, 2))
}
