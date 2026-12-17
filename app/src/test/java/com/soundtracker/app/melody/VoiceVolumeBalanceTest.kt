package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceVolumeBalanceTest {

    private fun note(
        id: String,
        midi: Int,
        startTick: Int,
        durTicks: Int = TICKS_PER_BEAT,
        velocity: Float = 0.85f,
        slot: Int = 0,
        staff: StaffPart? = null,
        accent: NoteAccent? = null,
        volumeScale: Float? = null,
        isRest: Boolean = false
    ) = MelodyScoreNote(
        id = id,
        midiNote = midi,
        startBeat = startTick.toFloat() / TICKS_PER_BEAT.toFloat(),
        durationBeats = durTicks.toFloat() / TICKS_PER_BEAT.toFloat(),
        velocity = velocity,
        keyboardSlot = slot,
        isRest = isRest,
        startTickExact = startTick,
        durationTicksExact = durTicks,
        accent = accent,
        targetStaff = staff,
        volumeScale = volumeScale
    )

    @Test
    fun singleNoteIsSoloAndUnaffectedByGlobalBalance() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.30f,
            lowerVoiceVolume = 0.40f,
            notes = listOf(note("solo", 64, 0))
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(melody)
        val state = resolved.getValue("solo")
        assertEquals(VoiceBalanceRole.SOLO, state.role)
        assertEquals(1.00f, state.effectiveScale, 0.0001f)
        assertFalse(state.isManualOverride)
        assertFalse(state.isMuted)

        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(melody)
        assertEquals(1, compiled.notes.size)
        assertEquals(0.85f, compiled.notes[0].velocity, 0.001f)
    }

    @Test
    fun twoNoteIntervalSplitsUpperAndLowerVoices() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.20f,
            lowerVoiceVolume = 0.50f,
            notes = listOf(
                note("low", 60, 0),
                note("high", 67, 0)
            )
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(melody)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("high").role)
        assertEquals(1.20f, resolved.getValue("high").effectiveScale, 0.0001f)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("low").role)
        assertEquals(0.50f, resolved.getValue("low").effectiveScale, 0.0001f)

        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(melody)
        assertEquals(2, compiled.notes.size)
        val byMidi = compiled.notes.associateBy { it.midiNote }
        assertEquals(0.85f * 1.20f, byMidi.getValue(67).velocity, 0.002f)
        assertEquals(0.85f * 0.50f, byMidi.getValue(60).velocity, 0.002f)
    }

    @Test
    fun threeNoteChordHighlightsTopAndGroupsRestAsLower() {
        val notes = listOf(
            note("root", 60, 0),
            note("third", 64, 0),
            note("fifth", 67, 0)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.15f, 0.60f)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("fifth").role)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("third").role)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("root").role)
        assertEquals(1.15f, resolved.getValue("fifth").effectiveScale, 0.0001f)
        assertEquals(0.60f, resolved.getValue("third").effectiveScale, 0.0001f)
        assertEquals(0.60f, resolved.getValue("root").effectiveScale, 0.0001f)
    }

    @Test
    fun heldNoteOverlappingLaterNotesCountsAsSameInterval() {
        val notes = listOf(
            note("bassHold", 48, startTick = 0, durTicks = TICKS_PER_BEAT * 2),
            note("mel1", 72, startTick = 0, durTicks = TICKS_PER_BEAT),
            note("mel2", 76, startTick = TICKS_PER_BEAT, durTicks = TICKS_PER_BEAT)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.20f, 0.55f)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("bassHold").role)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("mel1").role)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("mel2").role)
    }

    @Test
    fun contiguousNotesAndTinyLiveGrazeDoNotOverlap() {
        val notes = listOf(
            note("n1", 60, startTick = 0, durTicks = TICKS_PER_BEAT),
            note("n2", 72, startTick = TICKS_PER_BEAT, durTicks = TICKS_PER_BEAT),
            // 8-tick unquantized finger graze below 15-tick threshold
            note("n3", 64, startTick = TICKS_PER_BEAT * 2 - 8, durTicks = TICKS_PER_BEAT)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.25f, 0.50f)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("n1").role)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("n2").role)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("n3").role)
    }

    @Test
    fun exactUnisonRemainsSolo() {
        val notes = listOf(
            note("s0", 60, startTick = 0, slot = 0),
            note("s1", 60, startTick = 0, slot = 1)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.30f, 0.40f)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("s0").role)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("s1").role)
    }

    @Test
    fun grandStaffMergesAcrossStavesByPitchWithoutDoubleDucking() {
        val notes = listOf(
            // Beat 1: treble dyad E5+C5 and bass C3 -> only E5 is UPPER; C5 and C3 share identical lowerVoiceVolume
            note("rhTop", 76, 0, staff = StaffPart.TREBLE),
            note("rhInner", 72, 0, staff = StaffPart.TREBLE),
            note("lhBass", 48, 0, staff = StaffPart.BASS),
            // Beat 2: bass solo while treble rests -> SOLO (100%)
            note("lhSolo", 48, TICKS_PER_BEAT, staff = StaffPart.BASS)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.15f, 0.60f)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("rhTop").role)
        assertEquals(1.15f, resolved.getValue("rhTop").effectiveScale, 0.0001f)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("rhInner").role)
        assertEquals(0.60f, resolved.getValue("rhInner").effectiveScale, 0.0001f)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("lhBass").role)
        assertEquals(0.60f, resolved.getValue("lhBass").effectiveScale, 0.0001f)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("lhSolo").role)
        assertEquals(1.00f, resolved.getValue("lhSolo").effectiveScale, 0.0001f)
    }

    @Test
    fun mutedLowerVoiceIsOmittedFromScheduleAndPreservesUpperVoiceRole() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.25f,
            lowerVoiceVolume = 0.0f,
            notes = listOf(
                note("low", 60, 0),
                note("high", 67, 0),
                note("prevLow", 60, 0, durTicks = TICKS_PER_BEAT, isRest = true)
            )
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(melody)
        assertTrue(resolved.getValue("low").isMuted)
        assertEquals(VoiceBalanceRole.UPPER, resolved.getValue("high").role)
        assertEquals(1.25f, resolved.getValue("high").effectiveScale, 0.0001f)

        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(melody)
        assertEquals(1, compiled.notes.size)
        assertEquals(67, compiled.notes[0].midiNote)
        assertEquals(0.85f * 1.25f, compiled.notes[0].velocity, 0.002f)
        assertEquals(0f, ScoreExpressionCompiler.resolveEffectivePreviewVelocity(melody, "low"), 0.0001f)
    }

    @Test
    fun manualOverrideReplacesGlobalAndResetRestoresGlobal() {
        val notes = listOf(
            note("low", 60, 0, volumeScale = 1.35f),
            note("high", 67, 0, volumeScale = null)
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(notes, 1.10f, 0.50f)
        assertEquals(VoiceBalanceRole.LOWER, resolved.getValue("low").role)
        assertTrue(resolved.getValue("low").isManualOverride)
        assertEquals(0.50f, resolved.getValue("low").globalScale, 0.0001f)
        assertEquals(1.35f, resolved.getValue("low").effectiveScale, 0.0001f)

        assertFalse(resolved.getValue("high").isManualOverride)
        assertNull(resolved.getValue("high").manualScale)
        assertEquals(1.10f, resolved.getValue("high").effectiveScale, 0.0001f)
    }

    @Test
    fun voiceVolumeMultipliesOnTopOfSectionalDynamicsWithoutSquashing() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.20f,
            lowerVoiceVolume = 0.50f,
            dynamicMarks = listOf(ScoreDynamicMark(tick = 0, level = DynamicLevel.P)),
            notes = listOf(
                note("low", 60, 0),
                note("high", 67, 0)
            )
        )
        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(melody)
        val byMidi = compiled.notes.associateBy { it.midiNote }
        val pVel = DynamicLevel.P.targetVelocity
        assertEquals(pVel * 1.20f, byMidi.getValue(67).velocity, 0.002f)
        assertEquals(pVel * 0.50f, byMidi.getValue(60).velocity, 0.002f)
    }

    @Test
    fun boostAbove100SuppressesSpuriousCrispUnlessAccented() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.50f,
            lowerVoiceVolume = 0.60f,
            notes = listOf(
                note("plainLow", 60, 0),
                note("plainHigh", 67, 0),
                note("accLow", 60, TICKS_PER_BEAT),
                note("accHigh", 67, TICKS_PER_BEAT, accent = NoteAccent.ACCENT)
            )
        )
        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(melody)
        val plainHigh = compiled.notes.first { it.midiNote == 67 && it.startFrame == 0L }
        val accHigh = compiled.notes.first { it.midiNote == 67 && it.startFrame > 0L }

        assertEquals(0.85f * 1.50f, plainHigh.velocity, 0.002f)
        assertTrue((plainHigh.flags and NoteSynthFlags.SUPPRESS_VELOCITY_CRISP) != 0)
        assertEquals(0, accHigh.flags and NoteSynthFlags.SUPPRESS_VELOCITY_CRISP)
    }

    @Test
    fun overlappingNoteGroupOrdersHighToLowAndPreviewShiftsWhenEarliestMuted() {
        val melody = MelodyStudioUiState(
            bpm = 120,
            notes = listOf(
                note("bassHold", 48, 0, TICKS_PER_BEAT * 2, volumeScale = 0.0f),
                note("mel1", 72, 0, TICKS_PER_BEAT, volumeScale = 0.0f),
                note("mel2", 76, TICKS_PER_BEAT, TICKS_PER_BEAT, volumeScale = 1.20f)
            )
        )
        val group = ScoreExpressionCompiler.resolveOverlappingNoteGroup(melody.notes, "bassHold")
        assertEquals(listOf("mel2", "mel1", "bassHold"), group.map { it.id })

        val preview = ScoreExpressionCompiler.buildVoiceGroupPreviewEvents(melody, group.map { it.id })
        assertEquals(1, preview.size)
        assertEquals("mel2", preview[0].noteId)
        assertEquals(0L, preview[0].relativeStartMs)
        assertEquals(0.85f * 1.20f, preview[0].velocity, 0.002f)
    }

    @Test
    fun sanitizeVoiceVolumeScaleClampsRoundsAndHandlesNonFinite() {
        assertEquals(0.00f, sanitizeVoiceVolumeScale(-0.3f), 0.0001f)
        assertEquals(1.50f, sanitizeVoiceVolumeScale(2.4f), 0.0001f)
        assertEquals(0.67f, sanitizeVoiceVolumeScale(0.666f), 0.0001f)
        assertEquals(1.00f, sanitizeVoiceVolumeScale(Float.NaN), 0.0001f)
        assertEquals(1.00f, sanitizeVoiceVolumeScale(Float.POSITIVE_INFINITY), 0.0001f)
    }

    @Test
    fun chordSymbolAccompanimentDoesNotAffectScoreNoteVoiceRoles() {
        val melody = MelodyStudioUiState(
            upperVoiceVolume = 1.30f,
            lowerVoiceVolume = 0.40f,
            chordPlaybackEnabled = true,
            chordSymbols = listOf(ScoreChordSymbol(tick = 0, symbol = "C")),
            notes = listOf(note("soloLow", 48, 0))
        )
        val resolved = ScoreExpressionCompiler.resolveNoteVoiceVolumes(melody)
        assertEquals(VoiceBalanceRole.SOLO, resolved.getValue("soloLow").role)
        assertEquals(1.00f, resolved.getValue("soloLow").effectiveScale, 0.0001f)
    }
}
