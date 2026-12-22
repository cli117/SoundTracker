package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CelestaIntegrationTest {

    @Test
    fun celestaEnumHasExpectedPresetAndTimbreConfig() {
        val celesta = StudioInstrument.CELESTA
        assertEquals("钢片琴", celesta.displayName)
        assertEquals("钢片琴", celesta.shortName)
        assertEquals(0, celesta.bank)
        assertEquals(8, celesta.presetNumber)
        assertEquals(5, celesta.defaultOctave)
        assertEquals(2.6f, celesta.gainDb, 0.001f)
        assertEquals(0.30f, celesta.defaultReverb, 0.001f)
        assertEquals(0.00f, celesta.chorusDepth, 0.0001f)

        val previewMidi = ((celesta.defaultOctave + 1) * 12).coerceIn(PIANO_MIN_MIDI, 96)
        assertEquals(72, previewMidi) // C5 signature celesta sweet spot
    }

    @Test
    fun celestaUsesTrebleClefAndRoutesLowChordsCleanly() {
        val singleCelesta = MelodyStudioUiState(
            grandStaffEnabled = false,
            dualKeyboardEnabled = false,
            instrument = StudioInstrument.CELESTA,
            secondaryInstrument = StudioInstrument.GRAND_PIANO,
            bpm = 108,
            totalBars = 2,
            chordPlaybackEnabled = true,
            chordSymbols = listOf(ScoreChordSymbol(tick = 0, symbol = "Em")),
            notes = listOf(
                MelodyScoreNote(
                    id = "cel_1",
                    midiNote = 79, // G5
                    startBeat = 0f,
                    durationBeats = 1f,
                    startTickExact = 0,
                    durationTicksExact = TICKS_PER_BEAT,
                    keyboardSlot = 0
                ),
                MelodyScoreNote(
                    id = "cel_2",
                    midiNote = 76, // E5
                    startBeat = 1f,
                    durationBeats = 1f,
                    startTickExact = TICKS_PER_BEAT,
                    durationTicksExact = TICKS_PER_BEAT,
                    keyboardSlot = 0
                ),
                MelodyScoreNote(
                    id = "cel_3",
                    midiNote = 79, // G5
                    startBeat = 2f,
                    durationBeats = 1f,
                    startTickExact = TICKS_PER_BEAT * 2,
                    durationTicksExact = TICKS_PER_BEAT,
                    keyboardSlot = 0
                )
            )
        )

        assertFalse(singleCelesta.singleStaffUsesBassClef)
        assertEquals(1, singleCelesta.resolveChordAccompanimentSlot())

        val compiled = ScoreExpressionCompiler.compilePlaybackSchedule(singleCelesta, MELODY_SAMPLE_RATE)
        val melodyEvents = compiled.notes.filter { it.slot == 0 }
        val chordEvents = compiled.notes.filter { it.slot == 1 }
        assertEquals(listOf(79, 76, 79), melodyEvents.map { it.midiNote })
        assertTrue(chordEvents.isNotEmpty())

        // Dual keyboard Piano (slot 0) + Celesta (slot 1): low G2..E4 chord pads route to Piano slot 0
        val pianoPlusCelesta = MelodyStudioUiState(
            dualKeyboardEnabled = true,
            instrument = StudioInstrument.GRAND_PIANO,
            secondaryInstrument = StudioInstrument.CELESTA
        )
        assertEquals(0, pianoPlusCelesta.resolveChordAccompanimentSlot())

        // Dual keyboard Celesta on both decks: chords still fall back cleanly to slot 1
        val dualCelesta = MelodyStudioUiState(
            dualKeyboardEnabled = true,
            instrument = StudioInstrument.CELESTA,
            secondaryInstrument = StudioInstrument.CELESTA
        )
        assertEquals(1, dualCelesta.resolveChordAccompanimentSlot())
    }

    @Test
    fun fingerprintAndUndoSnapshotTrackCelestaSelection() {
        val base = MelodyStudioUiState()
        val withCelestaPrimary = base.copy(instrument = StudioInstrument.CELESTA)
        val withCelestaSecondary = base.copy(secondaryInstrument = StudioInstrument.CELESTA)

        assertNotEquals(
            MelodyProjectRepository.computeContentFingerprint(base),
            MelodyProjectRepository.computeContentFingerprint(withCelestaPrimary)
        )
        assertNotEquals(
            MelodyProjectRepository.computeContentFingerprint(base),
            MelodyProjectRepository.computeContentFingerprint(withCelestaSecondary)
        )

        val snapshot = MelodySnapshot(
            notes = base.notes,
            cursorTick = 0,
            totalBars = 4,
            scoreTitle = "Sugar Plum",
            grandStaffEnabled = false,
            activeStaff = StaffPart.TREBLE,
            dualKeyboardStaffRouting = DualKeyboardStaffRouting.SPLIT_BY_DECK,
            timeSignature = TimeSignature.FOUR_FOUR,
            initialKeySignature = KeySignature.C_MAJOR,
            keySignatureEvents = emptyList(),
            bpm = 100,
            swingPreset = SwingPreset.OFF,
            instrument = StudioInstrument.CELESTA,
            secondaryInstrument = StudioInstrument.GRAND_PIANO,
            dualKeyboardEnabled = false,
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
        assertEquals(StudioInstrument.CELESTA, snapshot.instrument)
    }

    @Test
    fun bundledSoundFontContainsAllStudioInstrumentPresetsIncludingCelesta() {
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

        var phdrOffset = -1
        var phdrSize = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = buf.getInt(pos + 4)
            if (id == "LIST" && pos + 12 <= bytes.size) {
                val listType = String(bytes, pos + 8, 4, Charsets.US_ASCII)
                if (listType == "pdta") {
                    var sub = pos + 12
                    val end = pos + 8 + sz
                    while (sub + 8 <= end) {
                        val subId = String(bytes, sub, 4, Charsets.US_ASCII)
                        val subSz = buf.getInt(sub + 4)
                        if (subId == "phdr") {
                            phdrOffset = sub + 8
                            phdrSize = subSz
                            break
                        }
                        sub += 8 + subSz + (subSz and 1)
                    }
                    break
                }
            }
            pos += 8 + sz + (sz and 1)
        }

        assertTrue("SF2 pdta/phdr chunk must be present", phdrOffset > 0 && phdrSize >= 38 * 2)
        val presetCount = (phdrSize / 38) - 1 // exclude terminal EOP record
        val availablePresets = HashSet<Pair<Int, Int>>()
        for (i in 0 until presetCount) {
            val recOff = phdrOffset + i * 38
            val presetNum = buf.getShort(recOff + 20).toInt() and 0xFFFF
            val bankNum = buf.getShort(recOff + 22).toInt() and 0xFFFF
            availablePresets.add(bankNum to presetNum)
        }

        assertFalse(
            "Old GeneralUser GS Grand Piano (0:0) must be removed from studio_instruments.sf2",
            availablePresets.contains(0 to 0)
        )
        for (inst in StudioInstrument.entries) {
            if (inst == StudioInstrument.GRAND_PIANO) continue
            assertTrue(
                "Missing SF2 preset bank=${inst.bank}, program=${inst.presetNumber} for ${inst.name}",
                availablePresets.contains(inst.bank to inst.presetNumber)
            )
        }
        assertTrue(availablePresets.contains(0 to 8))
    }
}
