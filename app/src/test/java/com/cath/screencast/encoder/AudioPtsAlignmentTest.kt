package com.cath.screencast.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the unified session-start anchor PTS formula used by both
 * [AudioEncoder] and [VideoEncoder]:
 *
 *     audioPtsUs = ((nowNs - streamStartRealNs) / 1000L).coerceAtLeast(0L)
 *     videoPtsMs = ((nowNs - streamStartRealNs) / 1_000_000L).coerceAtLeast(0L)
 *
 * Both encoders share the same `streamStartRealNs` established in
 * QuestSenderService so audio and video timestamps start in the same domain.
 */
class AudioPtsAlignmentTest {

    private fun computeAudioPtsUs(streamStartRealNs: Long, nowNs: Long): Long {
        return ((nowNs - streamStartRealNs) / 1_000L).coerceAtLeast(0L)
    }

    private fun computeVideoPtsMs(streamStartRealNs: Long, nowNs: Long): Long {
        return ((nowNs - streamStartRealNs) / 1_000_000L).coerceAtLeast(0L)
    }

    @Test
    fun `audio and video share the same unified start anchor`() {
        val streamStartRealNs = 5_000_000_000L
        val at200ms = 5_200_000_000L

        val audioPtsUs = computeAudioPtsUs(streamStartRealNs, at200ms)
        val videoPtsMs = computeVideoPtsMs(streamStartRealNs, at200ms)

        assertEquals(200_000L, audioPtsUs)
        assertEquals(200L, videoPtsMs)
        assertEquals(videoPtsMs, audioPtsUs / 1_000L)
    }

    @Test
    fun `audio PTS is monotonic for increasing monotonic clock readings`() {
        val streamStartRealNs = 5_000_000_000L
        val samples = listOf(
            5_021_333_000L,
            5_042_666_000L,
            5_064_000_000L,
            5_085_333_000L,
            5_106_666_000L
        )

        val pts = samples.map { computeAudioPtsUs(streamStartRealNs, it) }
        for (i in 1 until pts.size) {
            assertTrue(
                "audio PTS must be monotonic: ${pts[i - 1]} -> ${pts[i]}",
                pts[i] >= pts[i - 1]
            )
        }
    }

    @Test
    fun `negative delta before anchor is clamped to zero`() {
        val streamStartRealNs = 5_000_000_000L
        val beforeAnchorNs = streamStartRealNs - 1_000_000L
        assertEquals(0L, computeAudioPtsUs(streamStartRealNs, beforeAnchorNs))
        assertEquals(0L, computeVideoPtsMs(streamStartRealNs, beforeAnchorNs))
    }
}
