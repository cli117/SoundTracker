package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RhythmicNotationSplitterTest {

    private val validSliceSteps = setOf(16, 12, 8, 6, 4, 3, 2, 1)

    @Test
    fun fourFourSplitsTiedHalfAfterEighthByMetricalHierarchy() {
        val ts = TimeSignature.FOUR_FOUR

        // Video target rhythm after dotted quarter (0..6): eighth at Beat 2.5 + tied half -> 8th ⌒ half, NOT half ⌒ 8th!
        assertEquals(listOf(2, 8), RhythmicNotationSplitter.decomposeNoteSteps(6, 10, ts))

        // Video exact cursor (Beat 2.0..4.5, steps 4..14): splits across Beat-3 half-bar -> quarter ⌒ dotted quarter
        assertEquals(listOf(4, 6), RhythmicNotationSplitter.decomposeNoteSteps(4, 10, ts))

        // Starting on Beat 1 (steps 0..10): half ⌒ eighth
        assertEquals(listOf(8, 2), RhythmicNotationSplitter.decomposeNoteSteps(0, 10, ts))

        // Starting on Beat 1.5 (steps 2..12): eighth ⌒ quarter ⌒ quarter
        assertEquals(listOf(2, 4, 4), RhythmicNotationSplitter.decomposeNoteSteps(2, 10, ts))
    }

    @Test
    fun fourFourCoversKeyBeatAndHalfBarSubdivisions() {
        val ts = TimeSignature.FOUR_FOUR

        // Full bar & Beat-1 anchored spans
        assertEquals(listOf(16), RhythmicNotationSplitter.decomposeNoteSteps(0, 16, ts))
        assertEquals(listOf(12, 3), RhythmicNotationSplitter.decomposeNoteSteps(0, 15, ts))
        assertEquals(listOf(12, 2), RhythmicNotationSplitter.decomposeNoteSteps(0, 14, ts))
        assertEquals(listOf(12, 1), RhythmicNotationSplitter.decomposeNoteSteps(0, 13, ts))
        assertEquals(listOf(12), RhythmicNotationSplitter.decomposeNoteSteps(0, 12, ts))
        assertEquals(listOf(8, 3), RhythmicNotationSplitter.decomposeNoteSteps(0, 11, ts))
        assertEquals(listOf(8, 1), RhythmicNotationSplitter.decomposeNoteSteps(0, 9, ts))
        assertEquals(listOf(8), RhythmicNotationSplitter.decomposeNoteSteps(0, 8, ts))
        assertEquals(listOf(4, 3), RhythmicNotationSplitter.decomposeNoteSteps(0, 7, ts))
        assertEquals(listOf(6), RhythmicNotationSplitter.decomposeNoteSteps(0, 6, ts))
        assertEquals(listOf(4, 1), RhythmicNotationSplitter.decomposeNoteSteps(0, 5, ts))

        // Half-bar crossings from Beat 2 / Beat 2.5 / Beat 2.75 / Beat 1.5 / Beat 1.75
        assertEquals(listOf(4, 8), RhythmicNotationSplitter.decomposeNoteSteps(4, 12, ts))
        assertEquals(listOf(4, 2), RhythmicNotationSplitter.decomposeNoteSteps(4, 6, ts))
        assertEquals(listOf(2, 2), RhythmicNotationSplitter.decomposeNoteSteps(6, 4, ts))
        assertEquals(listOf(2, 4), RhythmicNotationSplitter.decomposeNoteSteps(6, 6, ts))
        assertEquals(listOf(2, 6), RhythmicNotationSplitter.decomposeNoteSteps(6, 8, ts))
        assertEquals(listOf(1, 8), RhythmicNotationSplitter.decomposeNoteSteps(7, 9, ts))
        assertEquals(listOf(3, 8), RhythmicNotationSplitter.decomposeNoteSteps(5, 11, ts))
        assertEquals(listOf(1, 4, 8), RhythmicNotationSplitter.decomposeNoteSteps(3, 13, ts))
        assertEquals(listOf(2, 4, 8), RhythmicNotationSplitter.decomposeNoteSteps(2, 14, ts))
        assertEquals(listOf(2, 4, 2), RhythmicNotationSplitter.decomposeNoteSteps(2, 8, ts))
        assertEquals(listOf(2, 4), RhythmicNotationSplitter.decomposeNoteSteps(2, 6, ts))
        assertEquals(listOf(2, 3), RhythmicNotationSplitter.decomposeNoteSteps(2, 5, ts))
        assertEquals(listOf(1, 4), RhythmicNotationSplitter.decomposeNoteSteps(3, 5, ts))
        assertEquals(listOf(1, 1), RhythmicNotationSplitter.decomposeNoteSteps(7, 2, ts))
        assertEquals(listOf(1, 2), RhythmicNotationSplitter.decomposeNoteSteps(7, 3, ts))
        assertEquals(listOf(2, 1), RhythmicNotationSplitter.decomposeNoteSteps(6, 3, ts))
    }

    @Test
    fun fourFourPreservesIdiomaticClassicalAndPopSyncopations() {
        val ts = TimeSignature.FOUR_FOUR

        // Classic symmetric syncopations (`♩ 𝅗𝅥 ♩`, `♪ ♩ ♪`, `♬ ♪ ♬`)
        assertEquals(listOf(8), RhythmicNotationSplitter.decomposeNoteSteps(4, 8, ts))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeNoteSteps(2, 4, ts))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeNoteSteps(10, 4, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(1, 2, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(5, 2, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(9, 2, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(13, 2, ts))

        // Modern pop `3+3+2` (`♪. ♪. ♪`) within either half-bar
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(0, 3, ts))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(3, 3, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(6, 2, ts))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(8, 3, ts))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(11, 3, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(14, 2, ts))

        // Modern pop `2+1+2+3` (`♪ ♬ ♪ ♪.`) within either half-bar
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(3, 2, ts))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(5, 3, ts))
        assertEquals(listOf(2), RhythmicNotationSplitter.decomposeNoteSteps(11, 2, ts))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(13, 3, ts))
    }

    @Test
    fun tripleAndCompoundAndAsymmetricMetersRespectBeatGrouping() {
        // 3/4: half on Beat 1 or Beat 2, dotted quarter on Beat 1 or Beat 2, off-beat 8th + half -> [2, 8]
        val ts34 = TimeSignature(3, 4)
        assertEquals(listOf(12), RhythmicNotationSplitter.decomposeNoteSteps(0, 12, ts34))
        assertEquals(listOf(8), RhythmicNotationSplitter.decomposeNoteSteps(0, 8, ts34))
        assertEquals(listOf(8), RhythmicNotationSplitter.decomposeNoteSteps(4, 8, ts34))
        assertEquals(listOf(6), RhythmicNotationSplitter.decomposeNoteSteps(4, 6, ts34))
        assertEquals(listOf(2, 8), RhythmicNotationSplitter.decomposeNoteSteps(2, 10, ts34))
        assertEquals(listOf(8, 2), RhythmicNotationSplitter.decomposeNoteSteps(0, 10, ts34))
        assertEquals(listOf(1, 8), RhythmicNotationSplitter.decomposeNoteSteps(3, 9, ts34))
        assertEquals(listOf(2, 6), RhythmicNotationSplitter.decomposeNoteSteps(2, 8, ts34))
        assertEquals(listOf(2, 4), RhythmicNotationSplitter.decomposeNoteSteps(6, 6, ts34))

        // 2/4: off-beat 8th + quarter -> [2, 4], syncopated quarter [2..6] -> [4]
        val ts24 = TimeSignature(2, 4)
        assertEquals(listOf(2, 4), RhythmicNotationSplitter.decomposeNoteSteps(2, 6, ts24))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeNoteSteps(2, 4, ts24))
        assertEquals(listOf(4, 3), RhythmicNotationSplitter.decomposeNoteSteps(0, 7, ts24))

        // 6/8: never emits an illegal half note across the middle of the bar
        val ts68 = TimeSignature(6, 8)
        assertEquals(listOf(12), RhythmicNotationSplitter.decomposeNoteSteps(0, 12, ts68))
        assertEquals(listOf(6, 2), RhythmicNotationSplitter.decomposeNoteSteps(0, 8, ts68))
        assertEquals(listOf(4, 4), RhythmicNotationSplitter.decomposeNoteSteps(2, 8, ts68))
        assertEquals(listOf(2, 6), RhythmicNotationSplitter.decomposeNoteSteps(4, 8, ts68))
        assertEquals(listOf(6, 4), RhythmicNotationSplitter.decomposeNoteSteps(0, 10, ts68))
        assertEquals(listOf(4, 6), RhythmicNotationSplitter.decomposeNoteSteps(2, 10, ts68))
        assertEquals(listOf(2, 2), RhythmicNotationSplitter.decomposeNoteSteps(4, 4, ts68))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeNoteSteps(0, 4, ts68))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeNoteSteps(2, 4, ts68))
        assertEquals(listOf(3), RhythmicNotationSplitter.decomposeNoteSteps(3, 3, ts68)) // duple hemiola `♪. ♪.`

        // 9/8 & 12/8: compound beat boundaries respected (never whole + 8th or whole + half!)
        val ts98 = TimeSignature(9, 8)
        assertEquals(listOf(12, 6), RhythmicNotationSplitter.decomposeNoteSteps(0, 18, ts98))
        assertEquals(listOf(2, 12), RhythmicNotationSplitter.decomposeNoteSteps(4, 14, ts98))

        val ts128 = TimeSignature(12, 8)
        assertEquals(listOf(12, 12), RhythmicNotationSplitter.decomposeNoteSteps(0, 24, ts128))
        assertEquals(listOf(12), RhythmicNotationSplitter.decomposeNoteSteps(6, 12, ts128))
        assertEquals(listOf(2, 6, 12), RhythmicNotationSplitter.decomposeNoteSteps(4, 20, ts128))

        // Asymmetric meters: 5/4 (3+2), 5/8 (3+2), 7/8 (3+2+2)
        assertEquals(listOf(12, 8), RhythmicNotationSplitter.decomposeNoteSteps(0, 20, TimeSignature(5, 4)))
        assertEquals(listOf(2, 8), RhythmicNotationSplitter.decomposeNoteSteps(10, 10, TimeSignature(5, 4)))
        assertEquals(listOf(6, 4), RhythmicNotationSplitter.decomposeNoteSteps(0, 10, TimeSignature(5, 8)))
        assertEquals(listOf(2, 4), RhythmicNotationSplitter.decomposeNoteSteps(4, 6, TimeSignature(5, 8)))
        assertEquals(listOf(6, 8), RhythmicNotationSplitter.decomposeNoteSteps(0, 14, TimeSignature(7, 8)))
        assertEquals(listOf(2, 8), RhythmicNotationSplitter.decomposeNoteSteps(4, 10, TimeSignature(7, 8)))
    }

    @Test
    fun restDecompositionAvoidsSyncopatedAndOffBeatDottedRests() {
        val ts44 = TimeSignature.FOUR_FOUR
        // Never syncopate rests across beats or half-bar
        assertEquals(listOf(4, 4), RhythmicNotationSplitter.decomposeRestSteps(4, 8, ts44, allowOnBeatDotted = true))
        assertEquals(listOf(2, 2), RhythmicNotationSplitter.decomposeRestSteps(2, 4, ts44, allowOnBeatDotted = true))
        assertEquals(listOf(1, 2), RhythmicNotationSplitter.decomposeRestSteps(1, 3, ts44, allowOnBeatDotted = true))
        assertEquals(listOf(2, 8), RhythmicNotationSplitter.decomposeRestSteps(6, 10, ts44, allowOnBeatDotted = true))
        assertEquals(listOf(4, 4, 2), RhythmicNotationSplitter.decomposeRestSteps(4, 10, ts44, allowOnBeatDotted = false))

        // Auto-rests in 4/4 avoid dotted rests, while explicit on-beat dotted rests are preserved
        assertEquals(listOf(4, 2), RhythmicNotationSplitter.decomposeRestSteps(0, 6, ts44, allowOnBeatDotted = false))
        assertEquals(listOf(6), RhythmicNotationSplitter.decomposeRestSteps(0, 6, ts44, allowOnBeatDotted = true))
        assertEquals(listOf(8), RhythmicNotationSplitter.decomposeRestSteps(0, 8, ts44, allowOnBeatDotted = false))

        // 6/8 rests: full compound beat is dotted quarter; beats 1-2 is quarter, beats 2-3 splits to two eighths
        val ts68 = TimeSignature(6, 8)
        assertEquals(listOf(6), RhythmicNotationSplitter.decomposeRestSteps(0, 6, ts68, allowOnBeatDotted = false))
        assertEquals(listOf(4), RhythmicNotationSplitter.decomposeRestSteps(0, 4, ts68, allowOnBeatDotted = false))
        assertEquals(listOf(2, 2), RhythmicNotationSplitter.decomposeRestSteps(2, 4, ts68, allowOnBeatDotted = false))

        // 3/4 rests: two-beat gaps always split into two quarter rests
        val ts34 = TimeSignature(3, 4)
        assertEquals(listOf(4, 4), RhythmicNotationSplitter.decomposeRestSteps(0, 8, ts34, allowOnBeatDotted = false))
        assertEquals(listOf(4, 4), RhythmicNotationSplitter.decomposeRestSteps(4, 8, ts34, allowOnBeatDotted = true))
    }

    @Test
    fun exhaustiveInvariantCheckAcrossAllPresetsAndCustomMeters() {
        val meters = TimeSignature.PRESETS.map { it.timeSignature } + listOf(
            TimeSignature(1, 4),
            TimeSignature(6, 4),
            TimeSignature(7, 4),
            TimeSignature(3, 2),
            TimeSignature(4, 2),
            TimeSignature(5, 8),
            TimeSignature(11, 8),
            TimeSignature(6, 16),
            TimeSignature(9, 16),
            TimeSignature(12, 16),
            TimeSignature(5, 16)
        )

        for (ts in meters) {
            val stepsPerBar = ts.stepsPerBar
            for (start in 0 until stepsPerBar) {
                for (end in (start + 1)..stepsPerBar) {
                    val dur = end - start
                    val noteSlices = RhythmicNotationSplitter.decomposeNoteSteps(start, dur, ts)
                    assertTrue("$ts note [$start,$end) empty", noteSlices.isNotEmpty())
                    assertEquals("$ts note [$start,$end) sum", dur, noteSlices.sum())
                    assertTrue(
                        "$ts note [$start,$end) invalid slice in $noteSlices",
                        noteSlices.all { it in validSliceSteps }
                    )

                    for (allowDotted in listOf(false, true)) {
                        val restSlices = RhythmicNotationSplitter.decomposeRestSteps(start, dur, ts, allowDotted)
                        assertTrue("$ts rest [$start,$end) empty", restSlices.isNotEmpty())
                        assertEquals("$ts rest [$start,$end) sum", dur, restSlices.sum())
                        assertTrue(
                            "$ts rest [$start,$end) invalid slice in $restSlices",
                            restSlices.all { it in validSliceSteps }
                        )
                    }
                }
            }
        }
    }
}
