package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JianpuScoreEngraverTest {

    private fun note(
        id: String,
        midi: Int,
        startTick: Int,
        durTicks: Int,
        staff: StaffPart? = null,
        isRest: Boolean = false,
        tuplet: NoteTupletTag? = null,
        slurGroupId: String? = null,
        hasFermata: Boolean = false
    ): MelodyScoreNote = MelodyScoreNote(
        id = id,
        midiNote = midi,
        startBeat = startTick / TICKS_PER_BEAT.toFloat(),
        durationBeats = durTicks / TICKS_PER_BEAT.toFloat(),
        startTickExact = startTick,
        durationTicksExact = durTicks,
        isRest = isRest,
        tuplet = tuplet,
        slurGroupId = slurGroupId,
        hasFermata = hasFermata,
        targetStaff = staff
    )

    @Test
    fun exportFileBaseNameAppendsSuffixOnlyForJianpuWhenMissing() {
        assertEquals("小星星", ScorePdfNotation.STAFF.resolveExportFileBaseName("小星星"))
        assertEquals("小星星_简谱", ScorePdfNotation.JIANPU.resolveExportFileBaseName("小星星"))
        assertEquals("小星星简谱", ScorePdfNotation.JIANPU.resolveExportFileBaseName("小星星简谱"))
        assertEquals("未命名乐谱_简谱", ScorePdfNotation.JIANPU.resolveExportFileBaseName("   "))
    }

    @Test
    fun movableDoPitchSpellingCoversAll15KeySignaturesAndEnharmonicBoundaries() {
        // C Major
        val cMaj = KeySignature(0, false)
        assertEquals(JianpuPitch(1, 0, 0, 28), JianpuKeyNotation.spellMidi(60, cMaj)) // C4 -> 1
        assertEquals(JianpuPitch(7, -1, 0, 27), JianpuKeyNotation.spellMidi(59, cMaj)) // B3 -> 7.
        assertEquals(JianpuPitch(1, 1, 0, 35), JianpuKeyNotation.spellMidi(72, cMaj)) // C5 -> 1'
        assertEquals(JianpuPitch(4, 0, 1, 31), JianpuKeyNotation.spellMidi(66, cMaj)) // F#4 -> #4
        assertEquals(JianpuPitch(1, -2, 0, 14), JianpuKeyNotation.spellMidi(36, cMaj)) // C2 -> 1..

        // G Major (1=G, F# is in-key `7`, natural F is `b7`)
        val gMaj = KeySignature(1, false)
        assertEquals("1=G", JianpuKeyNotation.compactKeyText(gMaj))
        assertEquals(JianpuPitch(1, 0, 0, 32), JianpuKeyNotation.spellMidi(67, gMaj)) // G4 -> 1
        assertEquals(JianpuPitch(7, -1, 0, 31), JianpuKeyNotation.spellMidi(66, gMaj)) // F#4 -> 7.
        assertEquals(JianpuPitch(7, -1, -1, 31), JianpuKeyNotation.spellMidi(65, gMaj)) // F4 -> b7.
        assertEquals(JianpuPitch(4, 0, 0, 35), JianpuKeyNotation.spellMidi(72, gMaj)) // C5 -> 4

        // F Major (1=F, Bb is in-key `4`, natural B is `#4`)
        val fMaj = KeySignature(-1, false)
        assertEquals("1=F", JianpuKeyNotation.compactKeyText(fMaj))
        assertEquals(JianpuPitch(1, 0, 0, 31), JianpuKeyNotation.spellMidi(65, fMaj)) // F4 -> 1
        assertEquals(JianpuPitch(4, 0, 0, 34), JianpuKeyNotation.spellMidi(70, fMaj)) // Bb4 -> 4
        assertEquals(JianpuPitch(4, 0, 1, 34), JianpuKeyNotation.spellMidi(71, fMaj)) // B4 -> #4
        assertEquals(JianpuPitch(7, 0, -1, 37), JianpuKeyNotation.spellMidi(75, fMaj)) // Eb5 -> b7

        // Relative minor shares relative major `1=X` with explicit minor suffix
        val aMin = KeySignature(0, true)
        assertEquals("1=C (a小调)", JianpuKeyNotation.compactKeyText(aMin))
        assertEquals(JianpuPitch(6, 0, 0, 33), JianpuKeyNotation.spellMidi(69, aMin)) // A4 -> 6
        assertEquals(JianpuPitch(5, 0, 1, 32), JianpuKeyNotation.spellMidi(68, aMin)) // G#4 -> #5

        val gMin = KeySignature(-2, true)
        assertEquals("1=B♭ (g小调)", JianpuKeyNotation.compactKeyText(gMin))
        assertEquals(JianpuPitch(1, 0, 0, 34), JianpuKeyNotation.spellMidi(70, gMin)) // Bb4 -> 1
        assertEquals(JianpuPitch(6, -1, 0, 32), JianpuKeyNotation.spellMidi(67, gMin)) // G4 -> 6.

        // Extreme enharmonic keys: C# major (+7) and Cb major (-7)
        val cSharpMaj = KeySignature(7, false)
        assertEquals("1=C♯", JianpuKeyNotation.compactKeyText(cSharpMaj))
        assertEquals(JianpuPitch(1, 0, 0, 28), JianpuKeyNotation.spellMidi(61, cSharpMaj)) // C#4 -> 1
        assertEquals(JianpuPitch(7, -1, 0, 27), JianpuKeyNotation.spellMidi(60, cSharpMaj)) // B#3 -> 7.
        assertEquals(JianpuPitch(7, 0, 0, 34), JianpuKeyNotation.spellMidi(72, cSharpMaj)) // B#4 -> 7

        val cFlatMaj = KeySignature(-7, false)
        assertEquals("1=C♭", JianpuKeyNotation.compactKeyText(cFlatMaj))
        assertEquals(JianpuPitch(1, 0, 0, 28), JianpuKeyNotation.spellMidi(59, cFlatMaj)) // Cb4 -> 1
        assertEquals(JianpuPitch(1, 1, 0, 35), JianpuKeyNotation.spellMidi(71, cFlatMaj)) // Cb5 -> 1'
        assertEquals(JianpuPitch(1, 0, 1, 28), JianpuKeyNotation.spellMidi(60, cFlatMaj)) // C4 -> #1

        // Every key signature must map its 7 diatonic major-scale semitones to digits 1..7 with relAlt=0
        val majorIntervals = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        val tonicBaseMidi = intArrayOf(59, 66, 61, 68, 63, 70, 65, 60, 67, 62, 69, 64, 71, 66, 61)
        for (fifths in -7..7) {
            val key = KeySignature(fifths, false)
            val root = tonicBaseMidi[fifths + 7]
            for ((degIdx, semi) in majorIntervals.withIndex()) {
                val p = JianpuKeyNotation.spellMidi(root + semi, key)
                assertEquals("fifths=$fifths deg=${degIdx + 1}", degIdx + 1, p.digit)
                assertEquals("fifths=$fifths deg=${degIdx + 1}", 0, p.octaveOffset)
                assertEquals("fifths=$fifths deg=${degIdx + 1}", 0, p.relativeAlteration)
            }
        }
    }

    @Test
    fun measureAccidentalTrackerCancelsWithinBarAndHandlesTies() {
        val gMaj = KeySignature(1, false)
        val tracker = JianpuMeasureAccidentalTracker(gMaj)

        // F4 in G major -> b7
        assertEquals(AccidentalSign.FLAT, tracker.resolveNote(65, false, 0).second)
        // Repeated F4 in same bar -> suppressed
        assertEquals(AccidentalSign.NONE, tracker.resolveNote(65, false, 240).second)
        // Return to in-key F#4 -> natural cancellation
        assertEquals(AccidentalSign.NATURAL, tracker.resolveNote(66, false, 480).second)
        // Repeated F#4 -> suppressed
        assertEquals(AccidentalSign.NONE, tracker.resolveNote(66, false, 720).second)

        // New bar resets; tied-over F4 suppressed unless starting a new PDF system
        val bar2Normal = JianpuMeasureAccidentalTracker(gMaj)
        assertEquals(AccidentalSign.NONE, bar2Normal.resolveNote(65, true, 0, atNewSystemStart = false).second)
        val bar2NewSys = JianpuMeasureAccidentalTracker(gMaj)
        assertEquals(AccidentalSign.FLAT, bar2NewSys.resolveNote(65, true, 0, atNewSystemStart = true).second)
    }

    @Test
    fun pitchedDurationsMapToExactJianpuDashesDotsAndUnderlines() {
        val state = MelodyStudioUiState(
            totalBars = 4,
            timeSignature = TimeSignature.FOUR_FOUR,
            notes = listOf(
                // Bar 0: Whole note C4 -> 1 - - -
                note("w", 60, 0, 960),
                // Bar 1: Dotted half D4 (720) + quarter E4 (240) -> 2 - - 3 (no dot on dotted half!)
                note("dh", 62, 960, 720),
                note("q", 64, 1680, 240),
                // Bar 2: Half F4 (480) + dotted quarter G4 (360) + eighth A4 (120) -> 4 - 5· 6_
                note("h", 65, 1920, 480),
                note("dq", 67, 2400, 360),
                note("e", 69, 2760, 120),
                // Bar 3: Dotted eighth B4 (180) + sixteenth C5 (60) + eighth rest + eighth + quarter
                note("de", 71, 2880, 180),
                note("s", 72, 3060, 60),
                note("e2", 74, 3240, 120)
            )
        )
        val doc = JianpuNotationBuilder.buildScore(state)
        assertEquals(4, doc.totalBars)

        // Bar 0: Chord(dashCount=3, isDotted=false) + 3 Dashes
        val b0 = doc.measures[0].treble.items
        assertEquals(4, b0.size)
        val wChord = b0[0] as JianpuItem.Chord
        assertEquals(3, wChord.dashCount)
        assertFalse(wChord.isDotted)
        assertEquals(0, wChord.underlineCount)
        assertEquals(listOf(240, 480, 720), b0.drop(1).map { (it as JianpuItem.Dash).tickInBar })

        // Bar 1: Dotted half has 2 dashes and NO augmentation dot
        val b1 = doc.measures[1].treble.items
        assertEquals(4, b1.size)
        val dhChord = b1[0] as JianpuItem.Chord
        assertEquals(2, dhChord.dashCount)
        assertFalse(dhChord.isDotted)
        assertTrue(b1[1] is JianpuItem.Dash)
        assertTrue(b1[2] is JianpuItem.Dash)
        assertTrue(b1[3] is JianpuItem.Chord)

        // Bar 2: Half + Dash + dotted quarter + eighth
        val b2 = doc.measures[2].treble.items
        assertEquals(4, b2.size)
        assertEquals(1, (b2[0] as JianpuItem.Chord).dashCount)
        assertTrue(b2[1] is JianpuItem.Dash)
        val dqChord = b2[2] as JianpuItem.Chord
        assertTrue(dqChord.isDotted)
        assertEquals(0, dqChord.dashCount)
        val eChord = b2[3] as JianpuItem.Chord
        assertEquals(1, eChord.underlineCount)

        // Bar 3: Beat 1 dotted eighth (1 underline, dotted) + sixteenth (2 underlines) share level-1 underline
        val b3 = doc.measures[3].treble
        val de = b3.items[0] as JianpuItem.Chord
        val s = b3.items[1] as JianpuItem.Chord
        assertEquals(1, de.underlineCount)
        assertTrue(de.isDotted)
        assertEquals(2, s.underlineCount)
        assertTrue(JianpuUnderlineSpan(level = 1, startItemIndex = 0, endItemIndex = 1) in b3.underlines)
        assertTrue(JianpuUnderlineSpan(level = 2, startItemIndex = 1, endItemIndex = 1) in b3.underlines)
        // Beat 2: auto eighth rest + eighth note share level-1 underline
        val r2 = b3.items[2] as JianpuItem.Rest
        assertEquals(1, r2.underlineCount)
        assertTrue(JianpuUnderlineSpan(level = 1, startItemIndex = 2, endItemIndex = 3) in b3.underlines)
    }

    @Test
    fun restsNeverEmitProlongationDashesAcrossTimeSignatures() {
        fun fullBarRests(ts: TimeSignature): List<JianpuItem> {
            val doc = JianpuNotationBuilder.buildScore(
                MelodyStudioUiState(totalBars = 1, timeSignature = ts, notes = emptyList())
            )
            return doc.measures[0].treble.items
        }

        val r44 = fullBarRests(TimeSignature(4, 4))
        assertEquals(4, r44.size)
        assertTrue(r44.all { it is JianpuItem.Rest && it.underlineCount == 0 && !it.isDotted })
        assertTrue(r44.none { it is JianpuItem.Dash })

        val r34 = fullBarRests(TimeSignature(3, 4))
        assertEquals(3, r34.size)
        assertTrue(r34.all { it is JianpuItem.Rest && it.underlineCount == 0 })

        val r24 = fullBarRests(TimeSignature(2, 4))
        assertEquals(2, r24.size)

        val r68 = fullBarRests(TimeSignature(6, 8))
        assertEquals(2, r68.size)
        assertTrue(r68.all { it is JianpuItem.Rest && it.isDotted && it.durTicks == 360 })

        val r58 = fullBarRests(TimeSignature(5, 8))
        assertEquals(listOf(360, 240), r58.map { (it as JianpuItem.Rest).durTicks })

        val r78 = fullBarRests(TimeSignature(7, 8))
        assertEquals(listOf(360, 240, 240), r78.map { (it as JianpuItem.Rest).durTicks })

        // Explicit whole rest also becomes four `0`s with zero dashes
        val explicit = JianpuNotationBuilder.buildScore(
            MelodyStudioUiState(
                totalBars = 1,
                notes = listOf(note("er", DEFAULT_REST_MIDI, 0, 960, isRest = true, hasFermata = true))
            )
        ).measures[0].treble.items
        assertEquals(4, explicit.size)
        assertTrue(explicit.none { it is JianpuItem.Dash })
        assertTrue((explicit.last() as JianpuItem.Rest).hasFermata)
    }

    @Test
    fun demoShowcaseGrandStaffHasZeroOverlapsAndExactBeatCoverage() {
        val bundle = MusicalNotationHelper.buildDemoShowcaseBundle()
        val state = MelodyStudioUiState(
            grandStaffEnabled = true,
            totalBars = 4,
            timeSignature = TimeSignature.FOUR_FOUR,
            notes = bundle.notes,
            dynamicMarks = bundle.dynamicMarks,
            hairpins = bundle.hairpins,
            tempoEvents = bundle.tempoEvents,
            chordSymbols = bundle.chordSymbols
        )
        val doc = JianpuNotationBuilder.buildScore(state)
        assertTrue(doc.grandStaff)
        assertEquals(4, doc.totalBars)

        for (ms in doc.measures) {
            assertNotNull(ms.bass)
            for (voice in listOf(ms.treble, ms.bass!!)) {
                var cursor = 0
                for (item in voice.items) {
                    assertEquals(
                        "bar=${ms.barIndex} bass=${voice.isBass} gap/overlap before $item",
                        cursor,
                        item.tickInBar
                    )
                    assertTrue(item.durTicks > 0)
                    cursor += item.durTicks
                }
                assertEquals("bar=${ms.barIndex} bass=${voice.isBass} total ticks", 960, cursor)
            }
        }

        // Bar 0 bass arpeggio (C3 0..480, G3 120..480, C4 240..600):
        // clipped to 8th, 8th, then C4 across Beat 3 splits cleanly as quarter ⌒ 8th, followed by 8th rest + quarter rest
        val b0Bass = doc.measures[0].bass!!.items
        assertEquals(6, b0Bass.size)
        assertEquals(listOf(120, 120, 240, 120, 120, 240), b0Bass.map { it.durTicks })
        assertTrue(b0Bass[0] is JianpuItem.Chord && b0Bass[0].underlineCount == 1)
        assertTrue(b0Bass[1] is JianpuItem.Chord && b0Bass[1].underlineCount == 1)
        val c4Beat2 = b0Bass[2] as JianpuItem.Chord
        val c4Beat3 = b0Bass[3] as JianpuItem.Chord
        assertTrue(c4Beat2.notes.single().tiedToNext && !c4Beat2.notes.single().tiedFromPrev)
        assertTrue(c4Beat3.notes.single().tiedFromPrev && !c4Beat3.notes.single().tiedToNext)
        assertEquals(1, c4Beat3.underlineCount)
        assertTrue(b0Bass[4] is JianpuItem.Rest && b0Bass[5] is JianpuItem.Rest)

        // Bar 3 treble preserves the 8th-note triplet group & final fermata chord [E4, C5]
        val b3Treble = doc.measures[3].treble
        assertEquals(1, b3Treble.tuplets.size)
        assertEquals(3, b3Treble.tuplets[0].count)
        val finalChord = b3Treble.items.filterIsInstance<JianpuItem.Chord>().last()
        assertEquals(listOf(64, 72), finalChord.notes.map { it.midiNote })
        assertTrue(finalChord.hasFermata)
    }

    @Test
    fun midScoreModulationAndCrossBarTiesAreResolvedAccurately() {
        val state = MelodyStudioUiState(
            totalBars = 2,
            initialKeySignature = KeySignature.C_MAJOR,
            keySignatureEvents = listOf(
                ScoreKeySignatureEvent(id = "mod_g", barIndex = 1, keySignature = KeySignature(1, false))
            ),
            notes = listOf(
                // G4 tied across barline from Bar 0 beat 4 into Bar 1 beat 1 (becomes `5` in C -> `1` in G!)
                note("tie_g", 67, 720, 480),
                // F#4 in Bar 1 -> `7.` in G major with no accidental
                note("fs", 66, 1200, 240)
            )
        )
        val doc = JianpuNotationBuilder.buildScore(state)
        assertNull(doc.measures[0].modulationEvent)
        assertNotNull(doc.measures[1].modulationEvent)

        val endBar0 = doc.measures[0].treble.items.filterIsInstance<JianpuItem.Chord>().single()
        assertEquals(5, endBar0.notes[0].pitch.digit)
        assertTrue(endBar0.notes[0].tiedToNext)

        val startBar1 = doc.measures[1].treble.items.filterIsInstance<JianpuItem.Chord>().first()
        assertEquals(1, startBar1.notes[0].pitch.digit)
        assertTrue(startBar1.notes[0].tiedFromPrev)

        val fsNote = doc.measures[1].treble.items.filterIsInstance<JianpuItem.Chord>()[1].notes[0]
        assertEquals(7, fsNote.pitch.digit)
        assertEquals(-1, fsNote.pitch.octaveOffset)
        assertEquals(AccidentalSign.NONE, fsNote.accidental)
    }

    @Test
    fun systemPackingWrapsDenseMeasuresWithoutOverflow() {
        val normal = JianpuNotationBuilder.packBarsIntoSystems(
            minBarWidths = listOf(110f, 110f, 110f, 110f, 110f),
            availableWidth = 515f,
            maxBarsPerSystem = 4
        )
        assertEquals(2, normal.size)
        assertEquals(JianpuSystemSlice(0, 4, false), normal[0])
        assertEquals(JianpuSystemSlice(4, 1, true), normal[1])

        val dense = JianpuNotationBuilder.packBarsIntoSystems(
            minBarWidths = listOf(220f, 220f, 220f, 110f),
            availableWidth = 515f,
            maxBarsPerSystem = 4
        )
        assertEquals(2, dense.size)
        assertEquals(JianpuSystemSlice(0, 2, false), dense[0])
        assertEquals(JianpuSystemSlice(2, 2, true), dense[1])
    }

    @Test
    fun clippedCrossBarNoteDropsDanglingIncomingTieAndRestRespectsBeatBoundary() {
        // C4 spans tick 480..1200 across barline, but E4 enters at tick 720 and clips C4 inside bar 0
        val clippedDoc = JianpuNotationBuilder.buildScore(
            MelodyStudioUiState(
                totalBars = 2,
                notes = listOf(
                    note("c_long", 60, 480, 720),
                    note("e_cut", 64, 720, 240)
                )
            )
        )
        val cBar0 = clippedDoc.measures[0].treble.items.filterIsInstance<JianpuItem.Chord>().first { it.tickInBar == 480 }
        assertFalse(cBar0.notes.single().tiedToNext)
        val cBar1 = clippedDoc.measures[1].treble.items.filterIsInstance<JianpuItem.Chord>().first { it.tickInBar == 0 }
        assertFalse(cBar1.notes.single().tiedFromPrev)

        // 3-step gap at steps 2..5 (crossing beat boundary 4) splits into 2 + 1 instead of dotted eighth
        val restDoc = JianpuNotationBuilder.buildScore(
            MelodyStudioUiState(
                totalBars = 1,
                notes = listOf(
                    note("n1", 60, 0, 120),
                    note("n2", 62, 300, 60)
                )
            )
        )
        val gapRests = restDoc.measures[0].treble.items.filterIsInstance<JianpuItem.Rest>()
            .filter { it.tickInBar in 120 until 300 }
        assertEquals(listOf(120, 60), gapRests.map { it.durTicks })
    }

    @Test
    fun jianpuSplitsOffBeatTiedNotesByMetricalHierarchy() {
        // Bar 0: D4 dotted quarter (0..360) + C4 eighth tied to half (360..960) -> 2· 1_ ⌒ 1 -
        // Bar 1: C4 starting at Beat 2 lasting 2.5 beats (240..840) -> 0 1 ⌒ 1· 0_
        val doc = JianpuNotationBuilder.buildScore(
            MelodyStudioUiState(
                totalBars = 2,
                timeSignature = TimeSignature.FOUR_FOUR,
                notes = listOf(
                    note("d4", 62, 0, 360),
                    note("c4_offbeat", 60, 360, 600),
                    note("c4_beat2", 60, 960 + 240, 600)
                )
            )
        )

        val b0 = doc.measures[0].treble.items
        assertEquals(4, b0.size) // 2· (360), 1_ (120), 1 (240), - (240)
        val c4Eighth = b0[1] as JianpuItem.Chord
        val c4Half = b0[2] as JianpuItem.Chord
        val c4Dash = b0[3] as JianpuItem.Dash
        assertEquals(360, c4Eighth.tickInBar)
        assertEquals(120, c4Eighth.durTicks)
        assertEquals(1, c4Eighth.underlineCount)
        assertTrue(c4Eighth.notes.single().tiedToNext && !c4Eighth.notes.single().tiedFromPrev)
        assertEquals(480, c4Half.tickInBar)
        assertEquals(1, c4Half.dashCount)
        assertTrue(c4Half.notes.single().tiedFromPrev && !c4Half.notes.single().tiedToNext)
        assertEquals(720, c4Dash.tickInBar)

        val b1 = doc.measures[1].treble.items
        assertEquals(4, b1.size) // 0 (240), 1 (240), 1· (360), 0_ (120)
        val b1Quarter = b1[1] as JianpuItem.Chord
        val b1DottedQuarter = b1[2] as JianpuItem.Chord
        assertEquals(240, b1Quarter.tickInBar)
        assertEquals(240, b1Quarter.durTicks)
        assertTrue(b1Quarter.notes.single().tiedToNext)
        assertEquals(480, b1DottedQuarter.tickInBar)
        assertEquals(360, b1DottedQuarter.durTicks)
        assertTrue(b1DottedQuarter.isDotted)
        assertTrue(b1DottedQuarter.notes.single().tiedFromPrev)
    }
}
