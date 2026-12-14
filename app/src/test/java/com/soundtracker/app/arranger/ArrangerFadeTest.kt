package com.soundtracker.app.arranger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArrangerFadeTest {

    @Test
    fun defaultFadeDurationIsLongerThanLegacy800ms() {
        assertTrue(DEFAULT_CLIP_FADE_MS > 800L)
        assertEquals(2_000L, DEFAULT_CLIP_FADE_MS)
    }

    @Test
    fun singleSidedFadeSupportsLongerThanHalfClipDuration() {
        val (inMs, outMs) = normalizeClipFades(
            fadeInMs = 0L,
            fadeOutMs = 3_000L,
            durationMs = 4_000L
        )
        assertEquals(0L, inMs)
        assertEquals(3_000L, outMs)

        val (fullIn, fullOut) = normalizeClipFades(
            fadeInMs = 4_000L,
            fadeOutMs = 0L,
            durationMs = 4_000L
        )
        assertEquals(4_000L, fullIn)
        assertEquals(0L, fullOut)
    }

    @Test
    fun overlappingFadesScaleProportionallyWithinDuration() {
        val (inMs, outMs) = normalizeClipFades(
            fadeInMs = 3_000L,
            fadeOutMs = 6_000L,
            durationMs = 6_000L
        )
        assertEquals(2_000L, inMs)
        assertEquals(4_000L, outMs)
        assertTrue(inMs + outMs <= 6_000L)
    }

    @Test
    fun updateSingleFadeRespectsOppositeFadeBudget() {
        val (inShorter, outKept) = updateSingleClipFade(
            isFadeIn = true,
            newFadeMs = 400L,
            currentInMs = 2_000L,
            currentOutMs = 1_500L,
            durationMs = 10_000L
        )
        assertEquals(400L, inShorter)
        assertEquals(1_500L, outKept)

        val (inLonger, outPreserved) = updateSingleClipFade(
            isFadeIn = true,
            newFadeMs = 5_000L,
            currentInMs = 2_000L,
            currentOutMs = 1_500L,
            durationMs = 10_000L
        )
        assertEquals(5_000L, inLonger)
        assertEquals(1_500L, outPreserved)

        val (inCapped, outIntact) = updateSingleClipFade(
            isFadeIn = true,
            newFadeMs = 9_500L,
            currentInMs = 2_000L,
            currentOutMs = 1_500L,
            durationMs = 10_000L
        )
        assertEquals(8_500L, inCapped)
        assertEquals(1_500L, outIntact)
    }

    @Test
    fun toggleSingleFadeUsesDefaultAndYieldsWhenOppositeOccupiesFullClip() {
        val (in1, out1) = toggleSingleClipFade(
            isFadeIn = true,
            currentInMs = 0L,
            currentOutMs = 0L,
            durationMs = 10_000L
        )
        assertEquals(DEFAULT_CLIP_FADE_MS, in1)
        assertEquals(0L, out1)

        val (in2, out2) = toggleSingleClipFade(
            isFadeIn = false,
            currentInMs = in1,
            currentOutMs = out1,
            durationMs = 10_000L
        )
        assertEquals(DEFAULT_CLIP_FADE_MS, in2)
        assertEquals(DEFAULT_CLIP_FADE_MS, out2)

        // When fade-in occupies 100% of a 4s clip, enabling fade-out yields space cleanly
        val (yieldIn, yieldOut) = toggleSingleClipFade(
            isFadeIn = false,
            currentInMs = 4_000L,
            currentOutMs = 0L,
            durationMs = 4_000L
        )
        assertEquals(2_000L, yieldIn)
        assertEquals(2_000L, yieldOut)
    }

    @Test
    fun toggleBothFadesEnablesSymmetricallyAndTurnsOffCleanly() {
        val (inOn, outOn) = toggleBothClipFades(0L, 0L, 10_000L)
        assertEquals(DEFAULT_CLIP_FADE_MS, inOn)
        assertEquals(DEFAULT_CLIP_FADE_MS, outOn)

        val (inOff, outOff) = toggleBothClipFades(inOn, outOn, 10_000L)
        assertEquals(0L, inOff)
        assertEquals(0L, outOff)

        // Short 3s clip clamps symmetric fades to half (1.5s each)
        val (shortIn, shortOut) = toggleBothClipFades(0L, 0L, 3_000L)
        assertEquals(1_500L, shortIn)
        assertEquals(1_500L, shortOut)
    }

    @Test
    fun sliderMaxAndStepperSupportBothShorterAndLongerCustomDurations() {
        // Long clip starts slider at 10s for fine control, expands if user sets 14s
        assertEquals(MAX_FADE_SLIDER_MS, computeFadeSliderMaxMs(60_000L, 2_000L))
        assertEquals(14_000L, computeFadeSliderMaxMs(60_000L, 14_000L))
        // Short clip caps slider at available duration
        assertEquals(4_000L, computeFadeSliderMaxMs(4_000L, 2_000L))

        // Stepping down & up aligns to 100ms grid cleanly
        assertEquals(1_900L, stepFadeDurationMs(2_000L, increase = false, maxMs = 10_000L))
        assertEquals(2_100L, stepFadeDurationMs(2_000L, increase = true, maxMs = 10_000L))
        assertEquals(2_000L, stepFadeDurationMs(2_050L, increase = false, maxMs = 10_000L))
        assertEquals(2_100L, stepFadeDurationMs(2_050L, increase = true, maxMs = 10_000L))
        assertEquals(2_050L, stepFadeDurationMs(2_000L, increase = true, maxMs = 2_050L))
        assertEquals(0L, stepFadeDurationMs(50L, increase = false, maxMs = 2_050L))
    }

    @Test
    fun buildNativeSchedulePreservesAdjustableSingleSidedFadeFrames() {
        val tmpWav = File.createTempFile("arranger_fade_test_", ".wav")
        try {
            val clip = ArrangerClip(
                sourceTrackId = "src1",
                sourceTitle = "Test Clip",
                wavFile = tmpWav,
                sourceDurationMs = 10_000L,
                timelineStartMs = 0L,
                sourceInMs = 0L,
                sourceOutMs = 4_000L,
                fadeInMs = 0L,
                fadeOutMs = 3_000L
            )
            val uiState = ArrangerUiState(
                tracks = listOf(ArrangerTrack(name = "音轨 1", clips = listOf(clip)))
            )
            val (nativeClips, totalFrames) = uiState.buildNativeSchedule(ARRANGER_SAMPLE_RATE)
            assertEquals(1, nativeClips.size)
            assertEquals(4 * ARRANGER_SAMPLE_RATE.toLong(), totalFrames)
            assertEquals(0L, nativeClips[0].fadeInFrames)
            assertEquals(3 * ARRANGER_SAMPLE_RATE.toLong(), nativeClips[0].fadeOutFrames)
        } finally {
            tmpWav.delete()
        }
    }
}
