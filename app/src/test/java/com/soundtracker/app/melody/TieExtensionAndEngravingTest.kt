package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TieExtensionAndEngravingTest {

    private fun note(
        id: String,
        midi: Int,
        startTick: Int,
        durTicks: Int,
        staff: StaffPart? = null
    ): MelodyScoreNote = MelodyScoreNote(
        id = id,
        midiNote = midi,
        startBeat = startTick / TICKS_PER_BEAT.toFloat(),
        durationBeats = durTicks / TICKS_PER_BEAT.toFloat(),
        startTickExact = startTick,
        durationTicksExact = durTicks,
        targetStaff = staff
    )

    @Test
    fun selectedNoteTakesPriorityOverPrecedingNoteEndingAtCursor() {
        // Bar 4 in 4/4: 4:4 (3600..3720) Ab4+Eb5, 4:4.5 (3720..3840) Bb4+F5
        val ab4 = note("ab4", 68, 3600, 120)
        val eb5 = note("eb5", 75, 3600, 120)
        val bb4 = note("bb4", 70, 3720, 120)
        val f5 = note("f5", 77, 3720, 120)
        val notes = listOf(ab4, eb5, bb4, f5)

        val state = MelodyStudioUiState(
            notes = notes,
            selectedNoteId = "f5",
            cursorTick = 3720 // Selecting F5 (or entering under 同拍叠音:开) pins cursor at its start
        )

        val (targets, nextCursor) = state.resolveTieExtendTargets(notes, TICKS_PER_WHOLE_NOTE)
        assertEquals(setOf("f5"), targets)
        assertEquals(3840 + TICKS_PER_WHOLE_NOTE, nextCursor)
    }

    @Test
    fun chordNotesCanBeExtendedIndividuallyToSameEndTick() {
        val ab4 = note("ab4", 68, 3600, 120)
        val bb4 = note("bb4", 70, 3720, 120)
        val f5Extended = note("f5", 77, 3720, 120 + TICKS_PER_WHOLE_NOTE)
        val notesAfterFirst = listOf(ab4, bb4, f5Extended)

        // Repeated tap while F5 stays selected keeps extending only F5
        val keepF5 = MelodyStudioUiState(
            notes = notesAfterFirst,
            selectedNoteId = "f5",
            cursorTick = 4800
        )
        assertEquals(setOf("f5") to 5760, keepF5.resolveTieExtendTargets(notesAfterFirst, TICKS_PER_WHOLE_NOTE))

        // Selecting chord mate Bb4 extends only Bb4 to match F5's 6:1 end tick
        val selectBb4 = MelodyStudioUiState(
            notes = notesAfterFirst,
            selectedNoteId = "bb4",
            cursorTick = 3720
        )
        assertEquals(setOf("bb4") to 4800, selectBb4.resolveTieExtendTargets(notesAfterFirst, TICKS_PER_WHOLE_NOTE))
    }

    @Test
    fun unselectedCursorAfterChordExtendsWholeChordWithinTolerance() {
        val bb4 = note("bb4", 70, 3720, 120)
        val f5 = note("f5", 77, 3720, 118) // 2 ticks short (within 12-tick tolerance)
        val notes = listOf(bb4, f5)

        val state = MelodyStudioUiState(
            notes = notes,
            selectedNoteId = null,
            cursorTick = 3840
        )

        val (targets, nextCursor) = state.resolveTieExtendTargets(notes, TICKS_PER_WHOLE_NOTE)
        assertEquals(setOf("bb4", "f5"), targets)
        assertEquals(4800, nextCursor)
    }

    @Test
    fun unselectedCursorAwayFromNotesAndCrossStaffSelectionFallBackCleanly() {
        val trebleNote = note("t1", 72, 0, 240, StaffPart.TREBLE)
        val bass1 = note("b1", 48, 0, 240, StaffPart.BASS)
        val bass2 = note("b2", 55, 480, 240, StaffPart.BASS)
        val bassNotes = listOf(bass1, bass2)

        val state = MelodyStudioUiState(
            grandStaffEnabled = true,
            activeStaff = StaffPart.BASS,
            notes = listOf(trebleNote, bass1, bass2),
            selectedNoteId = "t1", // Not on active bass staff
            cursorTick = 960       // No bass note ends at 960
        )

        val (targets, nextCursor) = state.resolveTieExtendTargets(bassNotes, TICKS_PER_BEAT)
        assertEquals(setOf("b2"), targets)
        assertEquals(720 + TICKS_PER_BEAT, nextCursor)
    }

    @Test
    fun incomingSystemTieSpanClearsKeySignatureAndAccidental() {
        val s = 11f
        val headRx = s * 0.62f
        val originX = 96.75f

        val normal = StaffScoreEngraver.computeIncomingSystemTieSpan(
            noteOriginX = originX,
            headX = originX,
            headRx = headRx,
            lineSpacing = s,
            hasAccidental = false
        )
        assertNotNull(normal)
        val (nx1, nx2) = normal!!
        assertTrue(nx1 >= originX - s * 1.60f - 0.001f)
        assertTrue(nx2 < originX)
        assertTrue(nx2 - nx1 > s)

        // Whole note is 1.14x wider so its incoming tie stops slightly further left
        val whole = StaffScoreEngraver.computeIncomingSystemTieSpan(
            noteOriginX = originX,
            headX = originX,
            headRx = headRx,
            lineSpacing = s,
            hasAccidental = false,
            isWhole = true
        )
        assertNotNull(whole)
        assertTrue(whole!!.second < nx2)

        // Courtesy accidental at cx - 2.25 * headRx stays strictly to the left of the incoming arc
        val withAcc = StaffScoreEngraver.computeIncomingSystemTieSpan(
            noteOriginX = originX,
            headX = originX,
            headRx = headRx,
            lineSpacing = s,
            hasAccidental = true
        )
        assertNotNull(withAcc)
        assertTrue(withAcc!!.first >= originX - s * 1.02f - 0.001f)
        assertTrue(withAcc.second - withAcc.first >= s * 0.8f)

        // Right-shifted second-interval note caps arc span at 1.35 * s
        val rightShiftedHead = originX + headRx * 1.82f
        val rightSpan = StaffScoreEngraver.computeIncomingSystemTieSpan(
            noteOriginX = originX,
            headX = rightShiftedHead,
            headRx = headRx,
            lineSpacing = s,
            hasAccidental = false
        )
        assertNotNull(rightSpan)
        assertEquals(s * 1.35f, rightSpan!!.second - rightSpan.first, 0.01f)

        // Left-shifted second-interval note with no room returns null instead of crossing the key signature
        val leftShiftedHead = originX - headRx * 1.82f
        val leftSpan = StaffScoreEngraver.computeIncomingSystemTieSpan(
            noteOriginX = originX,
            headX = leftShiftedHead,
            headRx = headRx,
            lineSpacing = s,
            hasAccidental = false
        )
        assertNull(leftSpan)
    }

    @Test
    fun outgoingInBarShortTieDoesNotOvershootTargetNotehead() {
        val s = 11f
        val headRx = s * 0.62f
        val headX = 200f

        // Tight 16th-note in-bar tie (`13.5px` spacing): stays within target notehead rather than forcing 1.4*s
        val nextTightX = headX + 13.5f
        val (tx1, tx2) = StaffScoreEngraver.computeOutgoingTieSpan(
            headX = headX,
            nextX = nextTightX,
            headRx = headRx,
            lineSpacing = s,
            isCrossBarTie = false
        )
        assertTrue(tx2 > tx1 + 2.5f)
        assertTrue(tx2 <= nextTightX + headRx * 0.15f + 0.001f)

        // Normal 8th-note or longer in-bar tie connects outer edges cleanly
        val nextWideX = headX + 32f
        val (wx1, wx2) = StaffScoreEngraver.computeOutgoingTieSpan(
            headX = headX,
            nextX = nextWideX,
            headRx = headRx,
            lineSpacing = s,
            isCrossBarTie = false
        )
        assertEquals(headX + headRx * 0.85f, wx1, 0.01f)
        assertEquals(nextWideX - headRx * 0.7f, wx2, 0.01f)

        // Cross-bar tie preserves minimum 1.4*s visible outgoing arc length
        val (cx1, cx2) = StaffScoreEngraver.computeOutgoingTieSpan(
            headX = headX,
            nextX = headX + 13.5f,
            headRx = headRx,
            lineSpacing = s,
            isCrossBarTie = true
        )
        assertTrue(cx2 - cx1 >= s * 1.4f - 0.01f)
    }
}
