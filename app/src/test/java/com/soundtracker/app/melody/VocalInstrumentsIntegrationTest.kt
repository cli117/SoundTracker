package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VocalInstrumentsIntegrationTest {

    @Test
    fun choirAahsEnumHasExpectedPresetFlagsAndTimbreConfig() {
        val choir = StudioInstrument.CHOIR_AAHS
        assertEquals("人声合唱·啊", choir.displayName)
        assertEquals("合唱·啊", choir.shortName)
        assertEquals(0, choir.bank)
        assertEquals(52, choir.presetNumber)
        assertEquals(4, choir.defaultOctave)
        assertEquals(-4.0f, choir.gainDb, 0.001f)
        assertEquals(0.46f, choir.defaultReverb, 0.001f)
        assertEquals(0.14f, choir.chorusDepth, 0.0001f)

        assertTrue(choir.isChoir)
        assertTrue(choir.isSustainingExpressive)
        assertTrue(StudioInstrument.STRINGS_ENSEMBLE.isSustainingExpressive)
        assertFalse(StudioInstrument.STRINGS_ENSEMBLE.isChoir)
        assertFalse(StudioInstrument.GRAND_PIANO.isChoir)
        assertFalse(StudioInstrument.GRAND_PIANO.isSustainingExpressive)

        assertEquals(12, StudioInstrument.entries.size)
        val uniquePairs = StudioInstrument.entries.map { it.bank to it.presetNumber }.toSet()
        assertEquals(StudioInstrument.entries.size, uniquePairs.size)
    }

    @Test
    fun choirAahsUsesTrebleClefAndPlaysPolyphonicChordPads() {
        val choirSingle = MelodyStudioUiState(
            grandStaffEnabled = false,
            dualKeyboardEnabled = false,
            instrument = StudioInstrument.CHOIR_AAHS,
            secondaryInstrument = StudioInstrument.GRAND_PIANO
        )
        assertFalse(choirSingle.singleStaffUsesBassClef)
        assertEquals(0, choirSingle.resolveChordAccompanimentSlot())

        // Dual keyboard Piano (0) + Choir (1): chords route to Choir (1) as polyphonic pad
        val pianoPlusChoir = MelodyStudioUiState(
            dualKeyboardEnabled = true,
            instrument = StudioInstrument.GRAND_PIANO,
            secondaryInstrument = StudioInstrument.CHOIR_AAHS
        )
        assertEquals(1, pianoPlusChoir.resolveChordAccompanimentSlot())

        // Dual keyboard Choir (0) + Flute (1): chords stay on Choir (0) rather than solo flute
        val choirPlusFlute = MelodyStudioUiState(
            dualKeyboardEnabled = true,
            instrument = StudioInstrument.CHOIR_AAHS,
            secondaryInstrument = StudioInstrument.SOLO_FLUTE
        )
        assertEquals(0, choirPlusFlute.resolveChordAccompanimentSlot())
    }

    @Test
    fun expressionCompilerHandlesChoirLegatoAndContiguousPads() {
        val state = MelodyStudioUiState(
            dualKeyboardEnabled = true,
            instrument = StudioInstrument.SOLO_FLUTE,
            secondaryInstrument = StudioInstrument.CHOIR_AAHS,
            bpm = 84,
            totalBars = 2,
            chordPlaybackEnabled = true,
            chordSymbols = listOf(
                ScoreChordSymbol(tick = 0, symbol = "C"),
                ScoreChordSymbol(tick = TICKS_PER_BEAT * 4, symbol = "Am")
            ),
            notes = listOf(
                MelodyScoreNote(
                    id = "c1",
                    midiNote = 64,
                    startBeat = 0f,
                    durationBeats = 1f,
                    startTickExact = 0,
                    durationTicksExact = TICKS_PER_BEAT,
                    keyboardSlot = 1,
                    slurGroupId = "s1"
                ),
                MelodyScoreNote(
                    id = "c2",
                    midiNote = 67,
                    startBeat = 1f,
                    durationBeats = 1f,
                    startTickExact = TICKS_PER_BEAT,
                    durationTicksExact = TICKS_PER_BEAT,
                    keyboardSlot = 1,
                    slurGroupId = "s1"
                )
            )
        )

        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(state, MELODY_SAMPLE_RATE)
        val explicitChoir = compiled.notes.filter { it.slot == 1 && (it.midiNote == 64 || it.midiNote == 67) }
        val phraseEnd = explicitChoir.first { it.midiNote == 67 && it.startFrame > 0L }
        assertEquals(0, phraseEnd.flags and NoteSynthFlags.PORTATO_RELEASE)

        val firstBarChords = compiled.notes.filter { it.slot == 1 && it.startFrame == 0L && it.midiNote != 64 }
        assertTrue(firstBarChords.isNotEmpty())
        for (ev in firstBarChords) {
            assertTrue((ev.flags and NoteSynthFlags.CONTIGUOUS_NEXT) != 0)
            assertEquals(0, ev.flags and NoteSynthFlags.PORTATO_RELEASE)
        }
    }

    @Test
    fun fingerprintAndUndoSnapshotTrackChoirSelection() {
        val base = MelodyStudioUiState()
        assertNotEquals(
            MelodyProjectRepository.computeContentFingerprint(base),
            MelodyProjectRepository.computeContentFingerprint(base.copy(instrument = StudioInstrument.CHOIR_AAHS))
        )
        assertNotEquals(
            MelodyProjectRepository.computeContentFingerprint(base),
            MelodyProjectRepository.computeContentFingerprint(base.copy(secondaryInstrument = StudioInstrument.CHOIR_AAHS))
        )

        val snapshot = MelodySnapshot(
            notes = emptyList(),
            cursorTick = 0,
            totalBars = 4,
            scoreTitle = "Choir Sketch",
            grandStaffEnabled = false,
            activeStaff = StaffPart.TREBLE,
            dualKeyboardStaffRouting = DualKeyboardStaffRouting.SPLIT_BY_DECK,
            timeSignature = TimeSignature.FOUR_FOUR,
            initialKeySignature = KeySignature.C_MAJOR,
            keySignatureEvents = emptyList(),
            bpm = 84,
            swingPreset = SwingPreset.OFF,
            instrument = StudioInstrument.GRAND_PIANO,
            secondaryInstrument = StudioInstrument.CHOIR_AAHS,
            dualKeyboardEnabled = true,
            reverbPreset = ReverbPreset.HALL,
            sustainPedal = false,
            secondarySustainPedal = false,
            sustainDurationSec = DEFAULT_SUSTAIN_DURATION_SEC,
            secondarySustainDurationSec = DEFAULT_SUSTAIN_DURATION_SEC,
            chordSymbols = emptyList(),
            showChordSymbols = true,
            chordPlaybackEnabled = true,
            dynamicMarks = emptyList(),
            hairpins = emptyList(),
            tempoEvents = emptyList()
        )
        assertEquals(StudioInstrument.CHOIR_AAHS, snapshot.secondaryInstrument)
    }

    @Test
    fun bundledSoundFontContainsTwelvePresetsIncludingConcertChoirOnly() {
        val candidates = listOf(
            File("src/main/assets/soundfonts/studio_instruments.sf2"),
            File("app/src/main/assets/soundfonts/studio_instruments.sf2")
        )
        val sf2File = candidates.firstOrNull { it.isFile }
        assertTrue("studio_instruments.sf2 should exist in assets", sf2File != null)

        val bytes = sf2File!!.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("sfbk", String(bytes, 8, 4, Charsets.US_ASCII))

        var icmtText = ""
        var phdrOffset = -1
        var phdrSize = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = buf.getInt(pos + 4)
            if (id == "LIST" && pos + 12 <= bytes.size) {
                val listType = String(bytes, pos + 8, 4, Charsets.US_ASCII)
                var sub = pos + 12
                val end = pos + 8 + sz
                while (sub + 8 <= end) {
                    val subId = String(bytes, sub, 4, Charsets.US_ASCII)
                    val subSz = buf.getInt(sub + 4)
                    if (listType == "INFO" && subId == "ICMT") {
                        icmtText = String(bytes, sub + 8, subSz, Charsets.UTF_8).trimEnd('\u0000')
                    } else if (listType == "pdta" && subId == "phdr") {
                        phdrOffset = sub + 8
                        phdrSize = subSz
                    }
                    sub += 8 + subSz + (subSz and 1)
                }
            }
            pos += 8 + sz + (sz and 1)
        }

        assertFalse("Removed VocalSet notice should not linger in INFO/ICMT", icmtText.contains("VocalSet"))
        assertTrue("SF2 pdta/phdr chunk must be present", phdrOffset > 0 && phdrSize >= 38 * 2)

        val presetCount = (phdrSize / 38) - 1
        assertEquals(11, presetCount)
        val availablePresets = HashSet<Pair<Int, Int>>()
        for (i in 0 until presetCount) {
            val recOff = phdrOffset + i * 38
            val presetNum = buf.getShort(recOff + 20).toInt() and 0xFFFF
            val bankNum = buf.getShort(recOff + 22).toInt() and 0xFFFF
            availablePresets.add(bankNum to presetNum)
        }

        assertFalse(availablePresets.contains(0 to 0))
        assertTrue(availablePresets.contains(0 to 52))
        assertFalse(availablePresets.contains(0 to 53))
        assertFalse(availablePresets.contains(0 to 54))
        assertFalse(availablePresets.contains(1 to 52))
        assertFalse(availablePresets.contains(1 to 53))
    }
}
