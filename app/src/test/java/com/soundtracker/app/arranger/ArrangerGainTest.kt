package com.soundtracker.app.arranger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

class ArrangerGainTest {

    @Test
    fun gainRangeExpandsBeyondLegacyBoundsInBothDirections() {
        assertTrue(MIN_ARRANGER_GAIN_DB < -18f)
        assertTrue(MAX_ARRANGER_GAIN_DB > 12f)
        assertEquals(-48f, MIN_ARRANGER_GAIN_DB, 1e-6f)
        assertEquals(24f, MAX_ARRANGER_GAIN_DB, 1e-6f)
        assertEquals(-96f, MIN_ARRANGER_TOTAL_GAIN_DB, 1e-6f)
        assertEquals(48f, MAX_ARRANGER_TOTAL_GAIN_DB, 1e-6f)
    }

    @Test
    fun clampAndSnapGainDbHandleExpandedBoundsHalfDbGridAndNonFiniteValues() {
        assertEquals(-48f, clampArrangerGainDb(-60f), 1e-6f)
        assertEquals(24f, clampArrangerGainDb(36f), 1e-6f)
        assertEquals(-36.5f, clampArrangerGainDb(-36.5f), 1e-6f)
        assertEquals(18.5f, clampArrangerGainDb(18.5f), 1e-6f)
        assertEquals(0f, clampArrangerGainDb(Float.NaN), 1e-6f)
        assertEquals(0f, clampArrangerGainDb(Float.POSITIVE_INFINITY), 1e-6f)

        assertEquals(-48f, snapArrangerGainDb(-52.3f), 1e-6f)
        assertEquals(-36.5f, snapArrangerGainDb(-36.3f), 1e-6f)
        assertEquals(0f, snapArrangerGainDb(-0.2f), 1e-6f)
        assertEquals(18.5f, snapArrangerGainDb(18.6f), 1e-6f)
        assertEquals(24f, snapArrangerGainDb(29.9f), 1e-6f)
    }

    @Test
    fun buildNativeSchedulePreservesExpandedTrackAndClipGainsAndCombinedStacking() {
        val tmpWav = File.createTempFile("arranger_gain_test_", ".wav")
        try {
            val quietClip = ArrangerClip(
                id = "quiet",
                sourceTrackId = "src1",
                sourceTitle = "Quiet",
                wavFile = tmpWav,
                sourceDurationMs = 10_000L,
                timelineStartMs = 0L,
                sourceInMs = 0L,
                sourceOutMs = 4_000L,
                gainDb = -24f
            )
            val loudClip = ArrangerClip(
                id = "loud",
                sourceTrackId = "src2",
                sourceTitle = "Loud",
                wavFile = tmpWav,
                sourceDurationMs = 10_000L,
                timelineStartMs = 0L,
                sourceInMs = 0L,
                sourceOutMs = 4_000L,
                gainDb = 18f
            )
            val extremeLowClip = quietClip.copy(id = "extreme_low", gainDb = -48f)
            val extremeHighClip = loudClip.copy(id = "extreme_high", gainDb = 24f)

            val uiState = ArrangerUiState(
                tracks = listOf(
                    ArrangerTrack(id = "t1", name = "音轨 1", volumeDb = -48f, clips = listOf(quietClip, extremeLowClip)),
                    ArrangerTrack(id = "t2", name = "音轨 2", volumeDb = 24f, clips = listOf(loudClip, extremeHighClip))
                )
            )
            val (nativeClips, _) = uiState.buildNativeSchedule(ARRANGER_SAMPLE_RATE)
            assertEquals(4, nativeClips.size)

            // -48 + -24 = -72 dB
            assertEquals(10.0.pow(-72.0 / 20.0).toFloat(), nativeClips[0].linearGain, 1e-7f)
            // -48 + -48 = -96 dB (remains above native 1e-5f threshold so clip is never falsely treated as muted)
            val expectedExtremeLow = 10.0.pow(-96.0 / 20.0).toFloat()
            assertEquals(expectedExtremeLow, nativeClips[1].linearGain, 1e-8f)
            assertTrue(nativeClips[1].linearGain > 1e-5f)

            // +24 + +18 = +42 dB
            assertEquals(10.0.pow(42.0 / 20.0).toFloat(), nativeClips[2].linearGain, 1e-3f)
            // +24 + +24 = +48 dB
            assertEquals(10.0.pow(48.0 / 20.0).toFloat(), nativeClips[3].linearGain, 1e-3f)
        } finally {
            tmpWav.delete()
        }
    }

    @Test
    fun repositoryTracksExpandedVolumeChangesInMeaningfulStateAndFingerprint() {
        val baseTrack = ArrangerTrack(id = "t1", name = "音轨 1", volumeDb = 0f)
        val base = ArrangerUiState(tracks = listOf(baseTrack), selectedTrackId = "t1")
        val veryQuiet = base.copy(tracks = listOf(baseTrack.copy(volumeDb = -42.5f)))
        val veryLoud = base.copy(tracks = listOf(baseTrack.copy(volumeDb = 22.0f)))

        assertTrue(ArrangerProjectRepository.hasMeaningfulState(veryQuiet))
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(veryLoud))
        assertNotEquals(
            ArrangerProjectRepository.computeContentFingerprint(base),
            ArrangerProjectRepository.computeContentFingerprint(veryQuiet)
        )
        assertNotEquals(
            ArrangerProjectRepository.computeContentFingerprint(veryQuiet),
            ArrangerProjectRepository.computeContentFingerprint(veryLoud)
        )
    }
}
