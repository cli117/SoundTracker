package com.soundtracker.app.melody

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Target notation style when exporting a Melody Studio score to vector A4 PDF.
 */
enum class ScorePdfNotation(val displayLabel: String) {
    STAFF("五线谱"),
    JIANPU("简谱");

    fun resolveExportFileBaseName(cleanTitle: String): String {
        val base = cleanTitle.trim().ifBlank { "未命名乐谱" }
        return when (this) {
            STAFF -> base
            JIANPU -> if (base.endsWith("简谱")) base else "${base}_简谱"
        }
    }
}

/**
 * Structured Movable-Do (`首调`) Jianpu key header / modulation label.
 * Keeps [tonicAccidental] separate so PDF renderers can draw vector `♯`/`♭` without font-tofu risk.
 */
data class JianpuKeyLabelParts(
    val tonicLetter: String,
    val tonicAccidental: AccidentalSign,
    val minorSuffix: String?
) {
    val compactText: String
        get() {
            val acc = when (tonicAccidental) {
                AccidentalSign.SHARP -> "♯"
                AccidentalSign.FLAT -> "♭"
                else -> ""
            }
            val core = "1=$tonicLetter$acc"
            return if (minorSuffix != null) "$core ($minorSuffix)" else core
        }
}

/**
 * Movable-Do (`首调唱名法`) Jianpu pitch relative to the active [KeySignature]'s major tonic (`1`)
 * anchored in written octave 4 (`小字一组`, matching standard Chinese Jianpu notation).
 *
 * @param digit Scale degree `1..7`
 * @param octaveOffset `0` = middle octave, `+n` = `n` dots above, `-n` = `n` dots below
 * @param relativeAlteration Chromatic alteration relative to the active key signature (`-1`, `0`, `+1`)
 * @param diatonicStep Written staff diatonic step (`octave * 7 + degree`) for intra-measure accidental tracking
 */
data class JianpuPitch(
    val digit: Int,
    val octaveOffset: Int,
    val relativeAlteration: Int,
    val diatonicStep: Int
)

/**
 * Pure-Kotlin Movable-Do Jianpu key & pitch conversion helpers (zero Android dependencies).
 */
object JianpuKeyNotation {

    private val DIATONIC_LETTERS = arrayOf("C", "D", "E", "F", "G", "A", "B")

    /** Diatonic letter index (`0=C..6=B`) of the relative major tonic `1` for [key]. */
    fun majorTonicDegree(key: KeySignature): Int = (key.safeFifths * 4).mod(7)

    /** Builds the `1=X` (and optional `(x小调)`) parts for [key]. */
    fun labelParts(key: KeySignature): JianpuKeyLabelParts {
        val deg = majorTonicDegree(key)
        val letter = DIATONIC_LETTERS[deg]
        val acc = when (key.degreeAlteration(deg)) {
            1 -> AccidentalSign.SHARP
            -1 -> AccidentalSign.FLAT
            else -> AccidentalSign.NONE
        }
        val minorSuffix = if (key.isMinor) "${key.minorTonicName}小调" else null
        return JianpuKeyLabelParts(
            tonicLetter = letter,
            tonicAccidental = acc,
            minorSuffix = minorSuffix
        )
    }

    /** Compact display label, e.g. `"1=C"`, `"1=B♭"`, `"1=C (a小调)"`. */
    fun compactKeyText(key: KeySignature): String = labelParts(key).compactText

    /**
     * Spells [midiNote] (`12..108`) into Movable-Do Jianpu under [key].
     * Reuses [KeySignature.spellMidi] so all 7 diatonic scale tones map cleanly with `relativeAlteration == 0`
     * and enharmonic boundaries (`B♯3`, `C♭4`, `E♯4`, `F♭4`) stay exact.
     */
    fun spellMidi(midiNote: Int, key: KeySignature): JianpuPitch {
        val spelled = key.spellMidi(midiNote)
        val tonicDegree = majorTonicDegree(key)
        val refTonicStep = 4 * 7 + tonicDegree // Written octave 4 (`小字一组`)
        val relStep = spelled.diatonicStep - refTonicStep
        val digit = relStep.mod(7) + 1
        val octaveOffset = Math.floorDiv(relStep, 7)
        val relAlt = (spelled.alteration - key.degreeAlteration(spelled.degree)).coerceIn(-1, 1)
        return JianpuPitch(
            digit = digit,
            octaveOffset = octaveOffset,
            relativeAlteration = relAlt,
            diatonicStep = spelled.diatonicStep
        )
    }
}

/**
 * Intra-measure temporary accidental tracker for Movable-Do Jianpu (`♯ / ♭ / ♮`).
 * Every scale degree `1..7` defaults to `0` (in-key) at the start of each measure.
 */
class JianpuMeasureAccidentalTracker(
    val keySignature: KeySignature
) {
    private val activeStepRelAlt = HashMap<Int, Int>()

    fun resolveNote(
        midiNote: Int,
        tiedFromPrev: Boolean,
        tickInBar: Int,
        atNewSystemStart: Boolean = false
    ): Pair<JianpuPitch, AccidentalSign> {
        val pitch = JianpuKeyNotation.spellMidi(midiNote, keySignature)
        val prevRelAlt = activeStepRelAlt[pitch.diatonicStep] ?: 0

        if (tiedFromPrev && tickInBar > 0) {
            return pitch to AccidentalSign.NONE
        }
        if (tiedFromPrev && tickInBar == 0 && !atNewSystemStart) {
            return pitch to AccidentalSign.NONE
        }

        val needSign = if (tiedFromPrev && tickInBar == 0 && atNewSystemStart) {
            pitch.relativeAlteration != 0
        } else {
            pitch.relativeAlteration != prevRelAlt
        }

        if (!needSign) {
            return pitch to AccidentalSign.NONE
        }

        activeStepRelAlt[pitch.diatonicStep] = pitch.relativeAlteration
        val sign = when (pitch.relativeAlteration) {
            1 -> AccidentalSign.SHARP
            -1 -> AccidentalSign.FLAT
            else -> AccidentalSign.NATURAL
        }
        return pitch to sign
    }
}

/**
 * One resolved pitched notehead inside a [JianpuItem.Chord] (stacked vertically low -> high).
 */
data class JianpuPitchedNote(
    val sourceNoteId: String?,
    val midiNote: Int,
    val pitch: JianpuPitch,
    val accidental: AccidentalSign,
    val tiedFromPrev: Boolean,
    val tiedToNext: Boolean,
    val slurGroupId: String?
)

/**
 * A single horizontal visual element on one Jianpu voice line inside a measure.
 */
sealed class JianpuItem {
    abstract val tickInBar: Int
    abstract val durTicks: Int
    abstract val underlineCount: Int // 0 = quarter+, 1 = eighth, 2 = sixteenth
    abstract val tuplet: NoteTupletTag?

    /** Single note or vertical chord column (`notes` sorted low -> high `midiNote`). */
    data class Chord(
        override val tickInBar: Int,
        override val durTicks: Int,
        override val underlineCount: Int,
        val isDotted: Boolean,
        val dashCount: Int,
        val notes: List<JianpuPitchedNote>,
        override val tuplet: NoteTupletTag? = null,
        val articulation: NoteArticulation? = null,
        val accent: NoteAccent? = null,
        val hasFermata: Boolean = false
    ) : JianpuItem()

    /** Prolongation dash (`—`) representing one additional quarter beat after a half/dotted-half/whole note. */
    data class Dash(
        override val tickInBar: Int,
        override val durTicks: Int = TICKS_PER_BEAT,
        val ownerStartTick: Int,
        val ownerSourceNoteIds: Set<String>
    ) : JianpuItem() {
        override val underlineCount: Int get() = 0
        override val tuplet: NoteTupletTag? get() = null
    }

    /** Rest digit (`0`), never prolonged with `-` in standard Jianpu. */
    data class Rest(
        override val tickInBar: Int,
        override val durTicks: Int,
        override val underlineCount: Int,
        val isDotted: Boolean,
        val isAutoRest: Boolean,
        override val tuplet: NoteTupletTag? = null,
        val hasFermata: Boolean = false
    ) : JianpuItem()
}

/**
 * Contiguous horizontal underline (`减时线`) spanning [startItemIndex]..[endItemIndex] inclusive
 * within a [JianpuVoiceMeasure.items] list.
 *
 * @param level `1` = first (eighth) underline, `2` = second (sixteenth) underline
 */
data class JianpuUnderlineSpan(
    val level: Int,
    val startItemIndex: Int,
    val endItemIndex: Int
)

/**
 * Tuplet bracket grouping within a [JianpuVoiceMeasure.items] list.
 */
data class JianpuTupletSpan(
    val count: Int,
    val groupKey: String,
    val startItemIndex: Int,
    val endItemIndex: Int
)

/**
 * All resolved items, underlines, and tuplets for a single voice (`TREBLE` or `BASS`) in one measure.
 */
data class JianpuVoiceMeasure(
    val barIndex: Int,
    val isBass: Boolean,
    val items: List<JianpuItem>,
    val underlines: List<JianpuUnderlineSpan>,
    val tuplets: List<JianpuTupletSpan>
)

/**
 * Complete Jianpu measure containing treble (always) and optional bass (when `grandStaff` is true).
 */
data class JianpuMeasure(
    val barIndex: Int,
    val keySignature: KeySignature,
    val modulationEvent: ScoreKeySignatureEvent?,
    val treble: JianpuVoiceMeasure,
    val bass: JianpuVoiceMeasure?
)

/**
 * A prepared Jianpu score ready for system packing and vector PDF engraving.
 */
data class JianpuScoreDocument(
    val totalBars: Int,
    val timeSignature: TimeSignature,
    val grandStaff: Boolean,
    val initialKeySignature: KeySignature,
    val measures: List<JianpuMeasure>
) {
    /**
     * Returns a copy of [measure] with accidental tracking recomputed using [atNewSystemStart]
     * (so tied-over out-of-key accidentals display a courtesy reminder at the start of a new PDF line).
     */
    fun resolveMeasureAccidentals(measure: JianpuMeasure, atNewSystemStart: Boolean): JianpuMeasure {
        if (!atNewSystemStart) return measure
        return measure.copy(
            treble = JianpuNotationBuilder.recomputeVoiceAccidentals(measure.treble, measure.keySignature, true),
            bass = measure.bass?.let {
                JianpuNotationBuilder.recomputeVoiceAccidentals(it, measure.keySignature, true)
            }
        )
    }
}

/**
 * Packed horizontal system of bars (`startBar ..< startBar + barCount`) and whether it is the final system.
 */
data class JianpuSystemSlice(
    val startBar: Int,
    val barCount: Int,
    val isFinalSystem: Boolean
) {
    val endBar: Int get() = startBar + barCount - 1
}

/**
 * Pure-Kotlin compiler transforming [MelodyStudioUiState] into rhythmically exact, overlap-free
 * Jianpu measures and PDF system slices.
 */
object JianpuNotationBuilder {

    private val STANDARD_SLICE_STEPS = intArrayOf(16, 12, 8, 6, 4, 3, 2, 1)

    private data class RawSlice(
        val sourceNoteId: String?,
        val barIndex: Int,
        val tickInBar: Int,
        val durTicks: Int,
        val baseDenom: Int,
        val isDotted: Boolean,
        val isRest: Boolean,
        val useBassStaff: Boolean,
        val midiNote: Int,
        val tiedFromPrev: Boolean,
        val tiedToNext: Boolean,
        val tuplet: NoteTupletTag?,
        val slurGroupId: String?,
        val articulation: NoteArticulation?,
        val accent: NoteAccent?,
        val hasFermata: Boolean
    )

    private data class TieKey(val sourceNoteId: String, val midiNote: Int)

    fun computeTotalBars(melody: MelodyStudioUiState): Int {
        val timeSig = melody.timeSignature
        val ticksPerBar = timeSig.ticksPerBar.coerceAtLeast(TICKS_PER_STEP)
        val quarterBeatsPerBar = timeSig.quarterBeatsPerBar.coerceAtLeast(0.25f)
        val maxBeat = melody.notes.maxOfOrNull { it.endBeat } ?: 0f
        val maxMarkTick = maxOf(
            melody.chordSymbols.maxOfOrNull { it.safeTick + TICKS_PER_STEP } ?: 0,
            melody.dynamicMarks.maxOfOrNull { it.tick } ?: 0,
            melody.hairpins.maxOfOrNull { it.safeEndTick } ?: 0,
            melody.tempoEvents.maxOfOrNull { it.safeEndTick } ?: 0
        )
        val maxKeyBar = melody.keySignatureEvents.maxOfOrNull { it.safeBarIndex + 1 } ?: 1
        val barsFromNotes = maxOf(
            ceil(maxBeat / quarterBeatsPerBar).toInt(),
            ceil(maxMarkTick / ticksPerBar.toFloat()).toInt(),
            maxKeyBar
        )
        return max(
            if (melody.notes.isEmpty() && melody.chordSymbols.isEmpty()) melody.totalBars else barsFromNotes,
            min(melody.totalBars, max(1, barsFromNotes))
        ).coerceAtLeast(1)
    }

    internal fun decomposeSteps(totalSteps: Int): List<Int> {
        val out = mutableListOf<Int>()
        var rem = totalSteps.coerceAtLeast(1)
        while (rem > 0) {
            val pick = STANDARD_SLICE_STEPS.firstOrNull { it <= rem } ?: 1
            out += pick
            rem -= pick
        }
        return out
    }

    private fun denomAndDotForSteps(steps: Int): Pair<Int, Boolean> = when (steps) {
        16 -> 1 to false
        12 -> 2 to true
        8 -> 2 to false
        6 -> 4 to true
        4 -> 4 to false
        3 -> 8 to true
        2 -> 8 to false
        else -> 16 to false
    }

    private fun underlineCountForDenom(baseDenom: Int): Int = when {
        baseDenom >= 16 -> 2
        baseDenom >= 8 -> 1
        else -> 0
    }

    private fun dashCountForDuration(baseDenom: Int, isDotted: Boolean): Int = when {
        baseDenom == 1 -> 3
        baseDenom == 2 && isDotted -> 2
        baseDenom == 2 -> 1
        else -> 0
    }

    /**
     * Converts [melody] into a [JianpuScoreDocument] with accidentals initialized assuming
     * `atNewSystemStart = false`. After line-breaking, callers should invoke
     * [JianpuScoreDocument.resolveMeasureAccidentals] with `atNewSystemStart = true` on the first
     * bar of each system.
     */
    fun buildScore(melody: MelodyStudioUiState): JianpuScoreDocument {
        val timeSig = melody.timeSignature
        val ticksPerBar = timeSig.ticksPerBar.coerceAtLeast(TICKS_PER_STEP)
        val stepsPerBar = timeSig.stepsPerBar.coerceAtLeast(1)
        val totalBars = computeTotalBars(melody)
        val grandStaff = melody.grandStaffEnabled
        val maxTickLimit = totalBars * ticksPerBar
        val maxStepLimit = totalBars * stepsPerBar

        val rawSlices = mutableListOf<RawSlice>()
        for (n in melody.notes) {
            val onBass = grandStaff && (n.resolvedStaffPart(true) == StaffPart.BASS)
            val tup = n.tuplet
            if (tup != null) {
                val rawStartTick = n.resolvedStartTick.coerceAtLeast(0)
                if (rawStartTick >= maxTickLimit) continue
                val barIdx = rawStartTick / ticksPerBar
                val tickInBar = rawStartTick % ticksPerBar
                val durTicks = min(ticksPerBar - tickInBar, n.resolvedDurationTicks.coerceAtLeast(1))
                if (durTicks <= 0) continue
                rawSlices += RawSlice(
                    sourceNoteId = n.id,
                    barIndex = barIdx,
                    tickInBar = tickInBar,
                    durTicks = durTicks,
                    baseDenom = tup.writtenBaseDenom,
                    isDotted = false,
                    isRest = n.isRest,
                    useBassStaff = onBass,
                    midiNote = if (n.isRest) DEFAULT_REST_MIDI else n.midiNote,
                    tiedFromPrev = false,
                    tiedToNext = false,
                    tuplet = tup,
                    slurGroupId = if (n.isRest) null else n.slurGroupId,
                    articulation = if (n.isRest) null else n.articulation,
                    accent = if (n.isRest) null else n.accent,
                    hasFermata = n.hasFermata
                )
            } else {
                val rawStartStep = (n.resolvedStartTick.toFloat() / TICKS_PER_STEP.toFloat())
                    .roundToInt()
                    .coerceAtLeast(0)
                if (rawStartStep >= maxStepLimit) continue
                val rawDurSteps = (n.resolvedDurationTicks.toFloat() / TICKS_PER_STEP.toFloat())
                    .roundToInt()
                    .coerceAtLeast(1)
                val endStep = min(maxStepLimit, rawStartStep + rawDurSteps)
                if (endStep <= rawStartStep) continue

                val pieces = mutableListOf<Pair<Int, Int>>()
                var cur = rawStartStep
                while (cur < endStep) {
                    val barEnd = ((cur / stepsPerBar) + 1) * stepsPerBar
                    val chunkEnd = min(endStep, barEnd)
                    // Keep contiguous per-bar step spans intact until after overlap clipping so
                    // single-voice reduction splits each bar chunk cleanly without spurious extra ties.
                    pieces += cur to (chunkEnd - cur)
                    cur = chunkEnd
                }

                for ((idx, pair) in pieces.withIndex()) {
                    val (absStep, durSt) = pair
                    val (denom, dotted) = denomAndDotForSteps(durSt.coerceAtMost(16))
                    val isFirstPiece = idx == 0
                    val isLastPiece = idx == pieces.lastIndex
                    rawSlices += RawSlice(
                        sourceNoteId = n.id,
                        barIndex = absStep / stepsPerBar,
                        tickInBar = (absStep % stepsPerBar) * TICKS_PER_STEP,
                        durTicks = durSt * TICKS_PER_STEP,
                        baseDenom = denom,
                        isDotted = dotted,
                        isRest = n.isRest,
                        useBassStaff = onBass,
                        midiNote = if (n.isRest) DEFAULT_REST_MIDI else n.midiNote,
                        tiedFromPrev = !n.isRest && !isFirstPiece,
                        tiedToNext = !n.isRest && !isLastPiece,
                        tuplet = null,
                        slurGroupId = if (n.isRest) null else n.slurGroupId,
                        articulation = if (!n.isRest && isLastPiece) n.articulation else null,
                        accent = if (!n.isRest && isFirstPiece) n.accent else null,
                        hasFermata = n.hasFermata && isLastPiece
                    )
                }
            }
        }

        val slicesByBar = rawSlices.groupBy { it.barIndex }
        var prevTrebleExitTies = emptySet<TieKey>()
        var prevBassExitTies = emptySet<TieKey>()
        val measures = ArrayList<JianpuMeasure>(totalBars)

        for (bar in 0 until totalBars) {
            val activeKey = melody.keySignatureAtBar(bar)
            val modEv = if (bar >= 1) melody.keySignatureEventAtBar(bar) else null
            val barSlices = slicesByBar[bar].orEmpty()

            val (trebleVoice, nextTrebleTies) = buildVoiceMeasure(
                barIndex = bar,
                isBass = false,
                rawSlices = barSlices.filter { !it.useBassStaff },
                timeSignature = timeSig,
                keySignature = activeKey,
                incomingCrossBarTies = prevTrebleExitTies
            )
            prevTrebleExitTies = nextTrebleTies

            val bassVoice = if (grandStaff) {
                val (bv, nextBassTies) = buildVoiceMeasure(
                    barIndex = bar,
                    isBass = true,
                    rawSlices = barSlices.filter { it.useBassStaff },
                    timeSignature = timeSig,
                    keySignature = activeKey,
                    incomingCrossBarTies = prevBassExitTies
                )
                prevBassExitTies = nextBassTies
                bv
            } else {
                null
            }

            measures += JianpuMeasure(
                barIndex = bar,
                keySignature = activeKey,
                modulationEvent = modEv,
                treble = trebleVoice,
                bass = bassVoice
            )
        }

        return JianpuScoreDocument(
            totalBars = totalBars,
            timeSignature = timeSig,
            grandStaff = grandStaff,
            initialKeySignature = melody.initialKeySignature,
            measures = measures
        )
    }

    private fun buildVoiceMeasure(
        barIndex: Int,
        isBass: Boolean,
        rawSlices: List<RawSlice>,
        timeSignature: TimeSignature,
        keySignature: KeySignature,
        incomingCrossBarTies: Set<TieKey>
    ): Pair<JianpuVoiceMeasure, Set<TieKey>> {
        val ticksPerBar = timeSignature.ticksPerBar.coerceAtLeast(TICKS_PER_STEP)
        val stepsPerBar = timeSignature.stepsPerBar.coerceAtLeast(1)
        val items = mutableListOf<JianpuItem>()
        val outgoingTies = HashSet<TieKey>()

        val pitchedRaw = rawSlices.filterNot { it.isRest }
        val explicitRestsRaw = rawSlices.filter { it.isRest }

        // Group same-onset pitched notes (within same tuplet group) into vertical chord columns.
        val onsetGroups = pitchedRaw
            .groupBy { it.tickInBar to it.tuplet?.groupKey }
            .entries
            .sortedBy { it.key.first }
            .map { (key, list) ->
                val deduped = list
                    .groupBy { it.midiNote }
                    .values
                    .map { sameMidi -> sameMidi.maxBy { it.durTicks } }
                    .sortedBy { it.midiNote }
                Triple(key.first, deduped.first().tuplet, deduped)
            }

        for ((idx, group) in onsetGroups.withIndex()) {
            val (startTick, tupletTag, notes) = group
            val nextOnsetTick = onsetGroups.getOrNull(idx + 1)?.first ?: ticksPerBar
            val maxDurTicks = notes.maxOf { it.durTicks }
            val availableTicks = (nextOnsetTick - startTick).coerceAtLeast(1)

            if (tupletTag != null) {
                val effDur = min(maxDurTicks, availableTicks)
                val uCount = underlineCountForDenom(tupletTag.writtenBaseDenom)
                val dashCount = dashCountForDuration(tupletTag.writtenBaseDenom, false)
                val jNotes = notes.map { s ->
                    val tieKey = s.sourceNoteId?.let { TieKey(it, s.midiNote) }
                    val inTie = s.tiedFromPrev && (s.tickInBar > 0 || (tieKey != null && tieKey in incomingCrossBarTies))
                    JianpuPitchedNote(
                        sourceNoteId = s.sourceNoteId,
                        midiNote = s.midiNote,
                        pitch = JianpuKeyNotation.spellMidi(s.midiNote, keySignature),
                        accidental = AccidentalSign.NONE,
                        tiedFromPrev = inTie,
                        tiedToNext = false,
                        slurGroupId = s.slurGroupId
                    )
                }
                items += JianpuItem.Chord(
                    tickInBar = startTick,
                    durTicks = effDur,
                    underlineCount = uCount,
                    isDotted = false,
                    dashCount = dashCount,
                    notes = jNotes,
                    tuplet = tupletTag,
                    articulation = notes.mapNotNull { it.articulation }.firstOrNull(),
                    accent = notes.mapNotNull { it.accent }.firstOrNull(),
                    hasFermata = notes.any { it.hasFermata }
                )
            } else {
                val clipped = nextOnsetTick < startTick + maxDurTicks
                val targetDurTicks = if (clipped) min(maxDurTicks, availableTicks) else maxDurTicks
                val totalSteps = (targetDurTicks.toFloat() / TICKS_PER_STEP.toFloat())
                    .roundToInt()
                    .coerceAtLeast(1)
                val maxRemainingSteps = ((ticksPerBar - startTick) / TICKS_PER_STEP).coerceAtLeast(1)
                val safeTotalSteps = min(totalSteps, maxRemainingSteps)
                val subStepsList = decomposeSteps(safeTotalSteps)

                var curTick = startTick
                for ((subIdx, st) in subStepsList.withIndex()) {
                    val isFirst = subIdx == 0
                    val isLast = subIdx == subStepsList.lastIndex
                    val (denom, rawDotted) = denomAndDotForSteps(st)
                    val dashCount = dashCountForDuration(denom, rawDotted)
                    // Dotted half (12 steps) is rendered as `5 - -` (two dashes, no dot) in Jianpu.
                    val showDot = rawDotted && dashCount == 0
                    val uCount = underlineCountForDenom(denom)
                    val sliceDurTicks = st * TICKS_PER_STEP
                    val sliceEndTick = curTick + sliceDurTicks

                    val jNotes = notes.map { s ->
                        val tieKey = s.sourceNoteId?.let { TieKey(it, s.midiNote) }
                        val incoming = if (isFirst) {
                            s.tiedFromPrev && (startTick > 0 || (tieKey != null && tieKey in incomingCrossBarTies))
                        } else {
                            true
                        }
                        val outgoing = if (!isLast) {
                            true
                        } else {
                            !clipped && s.tiedToNext && sliceEndTick >= ticksPerBar
                        }
                        if (outgoing && isLast && sliceEndTick >= ticksPerBar && tieKey != null) {
                            outgoingTies += tieKey
                        }
                        JianpuPitchedNote(
                            sourceNoteId = s.sourceNoteId,
                            midiNote = s.midiNote,
                            pitch = JianpuKeyNotation.spellMidi(s.midiNote, keySignature),
                            accidental = AccidentalSign.NONE,
                            tiedFromPrev = incoming,
                            tiedToNext = outgoing,
                            slurGroupId = s.slurGroupId
                        )
                    }

                    val chordIds = notes.mapNotNull { it.sourceNoteId }.toSet()
                    items += JianpuItem.Chord(
                        tickInBar = curTick,
                        durTicks = if (dashCount > 0) TICKS_PER_BEAT else sliceDurTicks,
                        underlineCount = uCount,
                        isDotted = showDot,
                        dashCount = dashCount,
                        notes = jNotes,
                        tuplet = null,
                        articulation = if (isLast) notes.mapNotNull { it.articulation }.firstOrNull() else null,
                        accent = if (isFirst) notes.mapNotNull { it.accent }.firstOrNull() else null,
                        hasFermata = isFirst && notes.any { it.hasFermata }
                    )

                    for (d in 1..dashCount) {
                        val dashTick = curTick + d * TICKS_PER_BEAT
                        if (dashTick < ticksPerBar && dashTick < nextOnsetTick) {
                            items += JianpuItem.Dash(
                                tickInBar = dashTick,
                                durTicks = TICKS_PER_BEAT,
                                ownerStartTick = curTick,
                                ownerSourceNoteIds = chordIds
                            )
                        }
                    }

                    curTick = sliceEndTick
                }
            }
        }

        // Preserve unoccupied tuplet rest slots (explicit or automatic).
        val tupletTags = (pitchedRaw + explicitRestsRaw)
            .mapNotNull { it.tuplet }
            .distinctBy { it.groupKey }

        for (tag in tupletTags) {
            val gStartInBar = (tag.groupStartTick - barIndex * ticksPerBar)
                .coerceIn(0, (ticksPerBar - 1).coerceAtLeast(0))
            for (slotIdx in 0 until tag.count) {
                val slotStart = gStartInBar + slotIdx * tag.noteTicks
                if (slotStart >= ticksPerBar) break
                val slotEnd = min(ticksPerBar, slotStart + tag.noteTicks)
                val overlapped = items.any { it.tickInBar < slotEnd && (it.tickInBar + it.durTicks) > slotStart }
                if (!overlapped) {
                    val matchingExplicit = explicitRestsRaw.firstOrNull { r ->
                        r.tuplet?.groupKey == tag.groupKey &&
                            abs(r.tickInBar - slotStart) <= 2
                    }
                    items += JianpuItem.Rest(
                        tickInBar = slotStart,
                        durTicks = slotEnd - slotStart,
                        underlineCount = underlineCountForDenom(tag.writtenBaseDenom),
                        isDotted = false,
                        isAutoRest = matchingExplicit == null,
                        tuplet = tag,
                        hasFermata = matchingExplicit?.hasFermata == true
                    )
                }
            }
        }

        // Track 1/16th steps covered by pitched items and tuplet spans.
        val occupied = BooleanArray(stepsPerBar)
        for (it in items) {
            val s0 = it.tickInBar
            val s1 = it.tickInBar + it.durTicks
            for (st in 0 until stepsPerBar) {
                val t0 = st * TICKS_PER_STEP
                val t1 = t0 + TICKS_PER_STEP
                if (s0 < t1 && s1 > t0) occupied[st] = true
            }
        }
        for (tag in tupletTags) {
            val g0 = (tag.groupStartTick - barIndex * ticksPerBar)
                .coerceIn(0, (ticksPerBar - 1).coerceAtLeast(0))
            val g1 = min(ticksPerBar, g0 + tag.spanTicks)
            for (st in 0 until stepsPerBar) {
                val t0 = st * TICKS_PER_STEP
                val t1 = t0 + TICKS_PER_STEP
                if (g0 < t1 && g1 > t0) occupied[st] = true
            }
        }

        // Emit explicit non-tuplet rests on uncovered steps (expanding into `0` tokens, never `-`).
        for (er in explicitRestsRaw) {
            if (er.tuplet != null) continue
            val rStartStep = (er.tickInBar / TICKS_PER_STEP).coerceIn(0, stepsPerBar - 1)
            val rEndStep = min(stepsPerBar, ((er.tickInBar + er.durTicks) / TICKS_PER_STEP).coerceAtLeast(rStartStep + 1))
            var s = rStartStep
            while (s < rEndStep) {
                if (occupied[s]) {
                    s++
                    continue
                }
                var runEnd = s
                while (runEnd < rEndStep && !occupied[runEnd]) {
                    occupied[runEnd] = true
                    runEnd++
                }
                appendJianpuRests(
                    out = items,
                    startStep = s,
                    stepCount = runEnd - s,
                    timeSignature = timeSignature,
                    isAutoRest = false,
                    fermataAtEndStep = er.hasFermata && runEnd == rEndStep
                )
                s = runEnd
            }
        }

        // Fill remaining empty steps with automatic Jianpu `0` rests (full bar or gaps).
        if (occupied.none { it }) {
            appendFullMeasureJianpuRests(items, timeSignature)
        } else {
            val unitSteps = timeSignature.unitSteps.coerceAtLeast(1)
            var s = 0
            while (s < stepsPerBar) {
                if (occupied[s]) {
                    s++
                    continue
                }
                var runEnd = s
                while (runEnd < stepsPerBar && !occupied[runEnd]) {
                    runEnd++
                }
                appendJianpuRests(
                    out = items,
                    startStep = s,
                    stepCount = runEnd - s,
                    timeSignature = timeSignature,
                    isAutoRest = true,
                    fermataAtEndStep = false,
                    preferredUnitSteps = unitSteps
                )
                s = runEnd
            }
        }

        val sortedItems = items.sortedWith(
            compareBy<JianpuItem>({ it.tickInBar }, {
                when (it) {
                    is JianpuItem.Chord -> 0
                    is JianpuItem.Rest -> 1
                    is JianpuItem.Dash -> 2
                }
            })
        )

        val baseVoice = JianpuVoiceMeasure(
            barIndex = barIndex,
            isBass = isBass,
            items = sortedItems,
            underlines = computeUnderlineSpans(sortedItems, timeSignature),
            tuplets = computeTupletSpans(sortedItems)
        )
        return recomputeVoiceAccidentals(baseVoice, keySignature, atNewSystemStart = false) to outgoingTies
    }

    private fun appendFullMeasureJianpuRests(
        out: MutableList<JianpuItem>,
        timeSignature: TimeSignature
    ) {
        val num = timeSignature.safeNumerator
        val den = timeSignature.safeDenominator
        val chunks: List<Int> = when {
            den == 8 && num % 3 == 0 -> List(num / 3) { 6 }          // 3/8 -> [0·], 6/8 -> [0·, 0·], 9/8, 12/8
            den == 8 && num == 5 -> listOf(6, 4)                     // 5/8 -> 3+2 (`0· 0`)
            den == 8 && num == 7 -> listOf(6, 4, 4)                  // 7/8 -> 3+2+2 (`0· 0 0`)
            else -> {
                val list = mutableListOf<Int>()
                var rem = timeSignature.stepsPerBar
                while (rem >= 4) {
                    list += 4
                    rem -= 4
                }
                while (rem >= 2) {
                    list += 2
                    rem -= 2
                }
                while (rem >= 1) {
                    list += 1
                    rem -= 1
                }
                list
            }
        }
        var curStep = 0
        for (st in chunks) {
            emitRestToken(out, curStep, st, isAutoRest = true, hasFermata = false)
            curStep += st
        }
    }

    private fun appendJianpuRests(
        out: MutableList<JianpuItem>,
        startStep: Int,
        stepCount: Int,
        timeSignature: TimeSignature,
        isAutoRest: Boolean,
        fermataAtEndStep: Boolean,
        preferredUnitSteps: Int = timeSignature.unitSteps.coerceAtLeast(1)
    ) {
        val isCompoundEighth = timeSignature.safeDenominator == 8 && timeSignature.safeNumerator % 3 == 0
        val chunks = mutableListOf<Pair<Int, Int>>() // (startStep, steps)
        var cur = startStep
        val end = startStep + stepCount

        while (cur < end) {
            val rem = end - cur
            val pick = when {
                isCompoundEighth && cur % 6 == 0 && rem >= 6 -> 6
                cur % 4 == 0 && rem >= 4 && (!isCompoundEighth || preferredUnitSteps >= 4) -> 4
                cur % 2 == 0 && rem >= 4 && !isCompoundEighth && (cur + 4) <= ((cur / 4) + 1) * 4 -> 4
                cur % 4 == 0 && rem == 3 && !isCompoundEighth -> 3
                cur % 2 == 0 && rem >= 2 -> 2
                else -> 1
            }
            chunks += cur to pick
            cur += pick
        }

        // Merge an adjacent `2 + 1` inside a single quarter beat into a dotted-eighth rest `3`? Keep as-is unless `rem == 3` above.
        for ((idx, pair) in chunks.withIndex()) {
            emitRestToken(
                out = out,
                startStep = pair.first,
                steps = pair.second,
                isAutoRest = isAutoRest,
                hasFermata = fermataAtEndStep && idx == chunks.lastIndex
            )
        }
    }

    private fun emitRestToken(
        out: MutableList<JianpuItem>,
        startStep: Int,
        steps: Int,
        isAutoRest: Boolean,
        hasFermata: Boolean
    ) {
        val (uCount, dotted) = when (steps) {
            6 -> 0 to true   // 0·
            4 -> 0 to false  // 0
            3 -> 1 to true   // 0· (1 underline)
            2 -> 1 to false  // 0 (1 underline)
            else -> 2 to false // 0 (2 underlines)
        }
        out += JianpuItem.Rest(
            tickInBar = startStep * TICKS_PER_STEP,
            durTicks = steps * TICKS_PER_STEP,
            underlineCount = uCount,
            isDotted = dotted,
            isAutoRest = isAutoRest,
            tuplet = null,
            hasFermata = hasFermata
        )
    }

    internal fun recomputeVoiceAccidentals(
        voice: JianpuVoiceMeasure,
        keySignature: KeySignature,
        atNewSystemStart: Boolean
    ): JianpuVoiceMeasure {
        val tracker = JianpuMeasureAccidentalTracker(keySignature)
        val updatedItems = voice.items.map { item ->
            when (item) {
                is JianpuItem.Chord -> {
                    val resolvedNotes = item.notes.map { n ->
                        val (pitch, sign) = tracker.resolveNote(
                            midiNote = n.midiNote,
                            tiedFromPrev = n.tiedFromPrev,
                            tickInBar = item.tickInBar,
                            atNewSystemStart = atNewSystemStart && item.tickInBar == 0
                        )
                        n.copy(pitch = pitch, accidental = sign)
                    }
                    item.copy(notes = resolvedNotes)
                }
                else -> item
            }
        }
        return voice.copy(items = updatedItems)
    }

    internal fun computeUnderlineSpans(
        items: List<JianpuItem>,
        timeSignature: TimeSignature
    ): List<JianpuUnderlineSpan> {
        if (items.isEmpty()) return emptyList()
        val spans = mutableListOf<JianpuUnderlineSpan>()
        for (level in 1..2) {
            var runStart = -1
            for (i in items.indices) {
                val cur = items[i]
                val eligible = cur.underlineCount >= level
                if (!eligible) {
                    if (runStart >= 0) {
                        spans += JianpuUnderlineSpan(level, runStart, i - 1)
                        runStart = -1
                    }
                    continue
                }
                if (runStart < 0) {
                    runStart = i
                    continue
                }
                val prev = items[i - 1]
                val sameGroup = if (prev.tuplet != null || cur.tuplet != null) {
                    prev.tuplet != null && cur.tuplet?.groupKey == prev.tuplet?.groupKey
                } else {
                    timeSignature.beamBucketForTick(prev.tickInBar) ==
                        timeSignature.beamBucketForTick(cur.tickInBar)
                }
                if (!sameGroup) {
                    spans += JianpuUnderlineSpan(level, runStart, i - 1)
                    runStart = i
                }
            }
            if (runStart >= 0) {
                spans += JianpuUnderlineSpan(level, runStart, items.lastIndex)
            }
        }
        return spans
    }

    internal fun computeTupletSpans(items: List<JianpuItem>): List<JianpuTupletSpan> {
        if (items.isEmpty()) return emptyList()
        val byKey = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
        for ((idx, item) in items.withIndex()) {
            val tag = item.tuplet ?: continue
            byKey.getOrPut(tag.groupKey) { mutableListOf() } += idx to tag.count
        }
        return byKey.mapNotNull { (key, entries) ->
            if (entries.isEmpty()) return@mapNotNull null
            JianpuTupletSpan(
                count = entries.first().second,
                groupKey = key,
                startItemIndex = entries.minOf { it.first },
                endItemIndex = entries.maxOf { it.first }
            )
        }
    }

    /**
     * Greedily packs bars into printable systems so normal measures flow at [maxBarsPerSystem]
     * (4 for `4/4`/`3/4`/`2/4`/`6/8`), while dense sixteenth-note measures automatically wrap
     * into fewer bars per system to avoid crowding.
     */
    fun packBarsIntoSystems(
        minBarWidths: List<Float>,
        availableWidth: Float,
        maxBarsPerSystem: Int
    ): List<JianpuSystemSlice> {
        val total = minBarWidths.size
        if (total == 0) return emptyList()
        val cap = maxBarsPerSystem.coerceAtLeast(1)
        val avail = availableWidth.coerceAtLeast(1f)
        val out = mutableListOf<JianpuSystemSlice>()
        var start = 0
        while (start < total) {
            var count = 1
            var sumW = minBarWidths[start]
            while (count < cap && start + count < total) {
                val nextW = minBarWidths[start + count]
                if (sumW + nextW <= avail) {
                    sumW += nextW
                    count++
                } else {
                    break
                }
            }
            val nextStart = start + count
            out += JianpuSystemSlice(
                startBar = start,
                barCount = count,
                isFinalSystem = nextStart >= total
            )
            start = nextStart
        }
        return out
    }
}
