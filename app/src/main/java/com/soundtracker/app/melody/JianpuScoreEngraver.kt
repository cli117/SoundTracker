package com.soundtracker.app.melody

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-page publication-quality A4 vector PDF Jianpu (`简谱 · 首调记谱`) engraver.
 *
 * Mirrors [StaffScoreEngraver.exportScoreToPdfFile] in page geometry, ink contrast, and feature
 * coverage: movable-do numerals (`1..7`), rests (`0`), prolongation dashes (`—`), beamed
 * underlines (`减时线`), stacked octave dots, vertically stacked chords, single & Grand Staff
 * (`{`), vector accidentals (`♯ / ♭ / ♮`), tuplets, ties, phrase slurs (with line-break
 * continuation), articulations (wedge staccato distinct from octave dots), accents, fermatas,
 * mid-score modulations, chord symbols, tempo map events, and dynamics / hairpins.
 */
object JianpuScoreEngraver {

    private const val PAGE_W = 595
    private const val PAGE_H = 842
    private const val MARGIN_X = 40f
    private const val CONTENT_W = PAGE_W - MARGIN_X * 2f

    private data class Metrics(
        val grandStaff: Boolean,
        val digitSize: Float,
        val digitAscent: Float,
        val digitHalfW: Float,
        val dotRadius: Float,
        val dotStepY: Float,
        val underlineGapFromDigit: Float,
        val underlineStepY: Float,
        val underlineStroke: Float,
        val dotGapBelowUnderline: Float,
        val augDotRadius: Float,
        val augDotTotalW: Float,
        val accScale: Float,
        val accTotalW: Float,
        val dashHalfW: Float,
        val dashStroke: Float,
        val glyphS: Float,
        val barPadL: Float,
        val barPadR: Float,
        val minColGap: Float,
        val chordStackGap: Float
    )

    private data class ColumnSpec(
        val tickInBar: Int,
        val leftExtent: Float,
        val rightExtent: Float
    )

    private data class BarLayoutGeom(
        val barIndex: Int,
        val measure: JianpuMeasure,
        val barLeftX: Float,
        val barRightX: Float,
        val tickX: Map<Int, Float>,
        val itemScale: Float
    )

    private data class RenderedAnchor(
        val barIndex: Int,
        val absStartTick: Int,
        val isBass: Boolean,
        val xCenter: Float,
        val sourceNoteIds: Set<String>,
        val slurGroupIds: Set<String>,
        val notes: List<JianpuPitchedNote>,
        var topExtremeY: Float
    )

    private data class PendingFermata(
        val xCenter: Float,
        val isBass: Boolean,
        var minTopY: Float
    )

    private data class SystemVerticalPlan(
        val trebleTotalAbove: Float,
        val trebleCoreAbove: Float,
        val trebleCoreBelow: Float,
        val bassTotalAbove: Float,
        val bassCoreBelow: Float,
        val hasDyn: Boolean,
        val hasChords: Boolean,
        val hasTempos: Boolean,
        val hasModulation: Boolean,
        val interStaffGap: Float,
        val dynLaneH: Float,
        val totalHeight: Float
    )

    fun exportScoreToPdfFile(
        melody: MelodyStudioUiState,
        outputPdfFile: File
    ): Boolean {
        outputPdfFile.parentFile?.mkdirs()

        val scoreDoc = JianpuNotationBuilder.buildScore(melody)
        val timeSig = scoreDoc.timeSignature
        val ticksPerBar = timeSig.ticksPerBar.coerceAtLeast(TICKS_PER_STEP)
        val totalBars = scoreDoc.totalBars
        val grandStaff = scoreDoc.grandStaff
        val hasPdfChords = melody.showChordSymbols && melody.chordSymbols.isNotEmpty()

        val ink = Color.rgb(24, 22, 20)
        val mutedInk = Color.rgb(104, 98, 90)
        val ruleInk = Color.rgb(216, 210, 202)
        val footerInk = Color.rgb(142, 136, 126)

        val digitSize = if (grandStaff) 11.4f else 12.6f
        val digitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = digitSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = digitPaint.fontMetrics
        val digitAscent = (-fm.ascent * 0.78f).coerceAtLeast(digitSize * 0.72f)
        val digitHalfW = digitPaint.measureText("5") * 0.52f
        val dotRadius = digitSize * 0.098f
        val accScale = digitSize * 0.25f
        val augDotRadius = dotRadius * 1.15f
        val metrics = Metrics(
            grandStaff = grandStaff,
            digitSize = digitSize,
            digitAscent = digitAscent,
            digitHalfW = digitHalfW,
            dotRadius = dotRadius,
            dotStepY = dotRadius * 2.95f,
            underlineGapFromDigit = 2.3f,
            underlineStepY = 2.3f,
            underlineStroke = 0.92f,
            dotGapBelowUnderline = 2.5f,
            augDotRadius = augDotRadius,
            augDotTotalW = 2.4f + augDotRadius * 2f + 1.0f,
            accScale = accScale,
            accTotalW = accScale * 1.05f + 1.8f,
            dashHalfW = digitSize * 0.30f,
            dashStroke = 1.15f,
            glyphS = digitSize * 0.44f,
            barPadL = 9.0f,
            barPadR = 8.5f,
            minColGap = 4.2f,
            chordStackGap = 2.6f
        )

        val braceOffset = if (grandStaff) metrics.glyphS * 1.15f else 0f
        val systemLeftX = MARGIN_X + braceOffset
        val systemAvailW = CONTENT_W - braceOffset

        val maxBarsPerSystem = when {
            ticksPerBar <= 1080 -> 4
            ticksPerBar <= 1440 -> 3
            else -> 2
        }
        val minBarFloor = when {
            ticksPerBar <= 480 -> 78f
            ticksPerBar <= 720 -> 96f
            else -> 112f
        }

        val minBarWidths = scoreDoc.measures.map { measure ->
            // Include a tiny courtesy margin for bar index 0 or potential line-start tied accidentals.
            val cols = buildColumnSpecs(measure, metrics)
            val colsW = cols.sumOf { (it.leftExtent + it.rightExtent).toDouble() }.toFloat() +
                (cols.size - 1).coerceAtLeast(0) * metrics.minColGap
            val modExtra = if (measure.modulationEvent != null) 4f else 0f
            val courtesyExtra = if (hasLeadingTiedNote(measure)) metrics.accTotalW else 0f
            max(minBarFloor, metrics.barPadL + modExtra + courtesyExtra + colsW + metrics.barPadR)
        }
        val systemSlices = JianpuNotationBuilder.packBarsIntoSystems(
            minBarWidths = minBarWidths,
            availableWidth = systemAvailW,
            maxBarsPerSystem = maxBarsPerSystem
        )

        // Precompute slur group onset counts so single-note stray slur IDs are ignored.
        val validSlurKeys: Set<Pair<String, Boolean>> = melody.notes
            .asSequence()
            .filter { !it.isRest && it.slurGroupId != null }
            .groupBy { it.slurGroupId!! to (grandStaff && it.resolvedStaffPart(true) == StaffPart.BASS) }
            .filterValues { list -> list.map { it.resolvedStartTick }.distinct().size >= 2 }
            .keys

        val titleText = melody.scoreTitle.trim().ifBlank { "未命名乐谱" }
        val hasSlot0 = melody.notes.any { !it.isRest && it.keyboardSlot == 0 }
        val hasSlot1 = melody.notes.any { !it.isRest && it.keyboardSlot == 1 }
        val instLabel = when {
            (melody.dualKeyboardEnabled || hasSlot1) && hasSlot0 && melody.instrument != melody.secondaryInstrument ->
                "${melody.instrument.displayName} / ${melody.secondaryInstrument.displayName}"
            !hasSlot0 && hasSlot1 -> melody.secondaryInstrument.displayName
            else -> melody.instrument.displayName
        }

        val initialTempoMark = melody.tempoEvents.firstOrNull {
            it.safeStartTick == 0 && it.kind == TempoEventKind.STEADY_BPM
        }
        val headerBpm = (initialTempoMark?.bpm ?: melody.bpm).coerceIn(36, 240)
        val headerTermName = initialTempoMark?.term?.italianName

        val pdf = PdfDocument()
        try {
            var sysIdx = 0
            var pageNum = 1
            val bottomLimit = PAGE_H - 52f
            val systemGapY = if (grandStaff) 22f else 20f

            while (sysIdx < systemSlices.size) {
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, pageNum).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas

                val bgPaint = Paint().apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                }
                canvas.drawRect(0f, 0f, PAGE_W.toFloat(), PAGE_H.toFloat(), bgPaint)

                var curY = if (pageNum == 1) {
                    drawPageOneHeader(
                        canvas = canvas,
                        titleText = titleText,
                        initialKey = scoreDoc.initialKeySignature,
                        timeSig = timeSig,
                        headerTermName = headerTermName,
                        headerBpm = headerBpm,
                        swingPreset = melody.swingPreset,
                        instLabel = instLabel,
                        ink = ink,
                        mutedInk = mutedInk,
                        ruleInk = ruleInk
                    )
                } else {
                    val pageStartKey = melody.keySignatureAtBar(systemSlices[sysIdx].startBar)
                    drawRunningHeader(
                        canvas = canvas,
                        titleText = titleText,
                        activeKey = pageStartKey,
                        mutedInk = mutedInk
                    )
                }

                var drewOnPage = false
                while (sysIdx < systemSlices.size) {
                    val slice = systemSlices[sysIdx]
                    val resolvedMeasures = (slice.startBar..slice.endBar).mapIndexed { offset, bar ->
                        scoreDoc.resolveMeasureAccidentals(scoreDoc.measures[bar], atNewSystemStart = offset == 0)
                    }
                    val plan = computeSystemVerticalPlan(
                        sysIdx = sysIdx,
                        measures = resolvedMeasures,
                        ticksPerBar = ticksPerBar,
                        melody = melody,
                        hasPdfChords = hasPdfChords,
                        validSlurKeys = validSlurKeys,
                        metrics = metrics
                    )

                    if (drewOnPage && curY + plan.totalHeight > bottomLimit) {
                        break
                    }

                    renderSystem(
                        canvas = canvas,
                        sysIdx = sysIdx,
                        slice = slice,
                        measures = resolvedMeasures,
                        plan = plan,
                        topY = curY,
                        systemLeftX = systemLeftX,
                        systemAvailW = systemAvailW,
                        maxBarsPerSystem = maxBarsPerSystem,
                        minBarFloor = minBarFloor,
                        ticksPerBar = ticksPerBar,
                        totalBars = totalBars,
                        melody = melody,
                        hasPdfChords = hasPdfChords,
                        metrics = metrics,
                        digitPaint = digitPaint,
                        ink = ink,
                        mutedInk = mutedInk
                    )

                    curY += plan.totalHeight + systemGapY
                    drewOnPage = true
                    sysIdx++
                }

                val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = footerInk
                    textSize = 8.5f
                    typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                    textAlign = Paint.Align.CENTER
                }
                canvas.drawText(
                    "— 第 $pageNum 页 · SoundTracker 简谱导出 —",
                    PAGE_W * 0.5f,
                    PAGE_H - 22f,
                    footerPaint
                )

                pdf.finishPage(page)
                pageNum++
            }

            FileOutputStream(outputPdfFile).use { fos ->
                pdf.writeTo(fos)
            }
            return outputPdfFile.exists() && outputPdfFile.length() > 0L
        } finally {
            pdf.close()
        }
    }

    // ========================================================================
    // Page Headers & Vector Inline Key / Time Signature
    // ========================================================================

    private fun drawPageOneHeader(
        canvas: Canvas,
        titleText: String,
        initialKey: KeySignature,
        timeSig: TimeSignature,
        headerTermName: String?,
        headerBpm: Int,
        swingPreset: SwingPreset,
        instLabel: String,
        ink: Int,
        mutedInk: Int,
        ruleInk: Int
    ): Float {
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 21f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(titleText, PAGE_W * 0.5f, 52f, titlePaint)

        val metaBaselineY = 82f
        val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 11.8f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val keyParts = JianpuKeyNotation.labelParts(initialKey)
        var leftX = MARGIN_X
        leftX = drawInlineTextWithAccidentals(
            canvas = canvas,
            text = keyParts.compactText,
            startX = leftX,
            baselineY = metaBaselineY,
            paint = keyPaint,
            accScale = 3.2f
        )

        // Stacked vertical Jianpu time signature (e.g. 4 / 4 with horizontal bar)
        leftX += 11f
        val tsNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 9.2f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val numStr = timeSig.safeNumerator.toString()
        val denStr = timeSig.safeDenominator.toString()
        val tsHalfW = max(tsNumPaint.measureText(numStr), tsNumPaint.measureText(denStr)) * 0.5f + 1.8f
        val tsCenterX = leftX + tsHalfW
        val tsMidY = metaBaselineY - 3.6f
        canvas.drawText(numStr, tsCenterX, tsMidY - 1.9f, tsNumPaint)
        val tsRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            strokeWidth = 0.85f
        }
        canvas.drawLine(tsCenterX - tsHalfW, tsMidY, tsCenterX + tsHalfW, tsMidY, tsRulePaint)
        canvas.drawText(denStr, tsCenterX, tsMidY + 8.0f, tsNumPaint)
        leftX = tsCenterX + tsHalfW + 13f

        // Tempo (`Moderato ♩ = 112`) using vector quarter note
        val tempoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 10.2f
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
        }
        if (headerTermName != null) {
            val termStr = "$headerTermName "
            canvas.drawText(termStr, leftX, metaBaselineY, tempoPaint)
            leftX += tempoPaint.measureText(termStr)
        }
        val noteW = StaffScoreEngraver.drawMiniQuarterNoteInline(
            canvas = canvas,
            leftX = leftX,
            baselineY = metaBaselineY,
            height = 9.4f,
            color = mutedInk
        )
        leftX += noteW + 2.2f
        val bpmText = "= $headerBpm" + if (swingPreset.isEnabled) "  ·  ${swingPreset.shortBadge}" else ""
        canvas.drawText(bpmText, leftX, metaBaselineY, tempoPaint)

        // Right-aligned instrument + notation label
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 10.0f
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText("乐器：$instLabel  ·  简谱（首调）", PAGE_W - MARGIN_X, metaBaselineY, rightPaint)

        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ruleInk
            strokeWidth = 0.8f
        }
        canvas.drawLine(MARGIN_X, 94f, PAGE_W - MARGIN_X, 94f, rulePaint)
        return 108f
    }

    private fun drawRunningHeader(
        canvas: Canvas,
        titleText: String,
        activeKey: KeySignature,
        mutedInk: Int
    ): Float {
        val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 9.8f
            typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
            textAlign = Paint.Align.LEFT
        }
        canvas.drawText("$titleText（续）", MARGIN_X, 40f, leftPaint)

        val keyText = JianpuKeyNotation.compactKeyText(activeKey)
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
        }
        val keyW = measureInlineTextWithAccidentals(keyText, rightPaint, 2.7f)
        drawInlineTextWithAccidentals(
            canvas = canvas,
            text = keyText,
            startX = PAGE_W - MARGIN_X - keyW,
            baselineY = 40f,
            paint = rightPaint,
            accScale = 2.7f
        )
        return 56f
    }

    // ========================================================================
    // Layout Measurement (Horizontal & Vertical)
    // ========================================================================

    private fun hasLeadingTiedNote(measure: JianpuMeasure): Boolean {
        fun checkVoice(v: JianpuVoiceMeasure): Boolean = v.items.any { item ->
            item is JianpuItem.Chord && item.tickInBar == 0 && item.notes.any { it.tiedFromPrev }
        }
        return checkVoice(measure.treble) || (measure.bass != null && checkVoice(measure.bass))
    }

    private fun buildColumnSpecs(measure: JianpuMeasure, m: Metrics): List<ColumnSpec> {
        val leftByTick = LinkedHashMap<Int, Float>()
        val rightByTick = LinkedHashMap<Int, Float>()

        fun accum(voice: JianpuVoiceMeasure) {
            for (item in voice.items) {
                val (l, r) = when (item) {
                    is JianpuItem.Chord -> {
                        val hasAcc = item.notes.any { it.accidental != AccidentalSign.NONE }
                        val lw = m.digitHalfW + if (hasAcc) m.accTotalW else 0f
                        val rw = m.digitHalfW + if (item.isDotted) m.augDotTotalW else 0f
                        lw to rw
                    }
                    is JianpuItem.Rest -> {
                        val rw = m.digitHalfW + if (item.isDotted) m.augDotTotalW else 0f
                        m.digitHalfW to rw
                    }
                    is JianpuItem.Dash -> m.dashHalfW to m.dashHalfW
                }
                val t = item.tickInBar
                leftByTick[t] = max(leftByTick[t] ?: 0f, l)
                rightByTick[t] = max(rightByTick[t] ?: 0f, r)
            }
        }

        accum(measure.treble)
        measure.bass?.let { accum(it) }

        return leftByTick.keys.sorted().map { t ->
            ColumnSpec(t, leftByTick[t] ?: m.digitHalfW, rightByTick[t] ?: m.digitHalfW)
        }
    }

    private fun layoutBarColumns(
        cols: List<ColumnSpec>,
        barLeftX: Float,
        barRightX: Float,
        ticksPerBar: Int,
        padL: Float,
        padR: Float,
        minGap: Float
    ): Pair<Map<Int, Float>, Float> {
        if (cols.isEmpty()) return emptyMap<Int, Float>() to 1f
        val minLeftX = barLeftX + padL
        val maxRightX = barRightX - padR
        val usableW = (maxRightX - minLeftX).coerceAtLeast(8f)
        val n = cols.size
        val sumWidths = cols.sumOf { (it.leftExtent + it.rightExtent).toDouble() }.toFloat()

        // If a single bar is extraordinarily dense, gently compress scale/gap so nothing crosses barlines.
        val rawNeeded = sumWidths + (n - 1) * minGap
        if (rawNeeded > usableW) {
            val scale = (usableW / (sumWidths + (n - 1) * 1.4f)).coerceIn(0.62f, 1.0f)
            val scaledSum = sumWidths * scale
            val gap = if (n > 1) ((usableW - scaledSum) / (n - 1)).coerceAtLeast(0.8f) else 0f
            val map = LinkedHashMap<Int, Float>(n)
            var cursor = minLeftX
            for (c in cols) {
                cursor += c.leftExtent * scale
                map[c.tickInBar] = cursor
                cursor += c.rightExtent * scale + gap
            }
            return map to scale
        }

        val spanForTicks = (usableW - cols.first().leftExtent - cols.last().rightExtent).coerceAtLeast(1f)
        val xs = FloatArray(n)
        for (i in 0 until n) {
            val frac = (cols[i].tickInBar.toFloat() / ticksPerBar.toFloat()).coerceIn(0f, 1f)
            xs[i] = minLeftX + cols.first().leftExtent + frac * spanForTicks
        }

        // Forward pass: guarantee no collision with previous column.
        xs[0] = max(xs[0], minLeftX + cols[0].leftExtent)
        for (i in 1 until n) {
            val minAllowed = xs[i - 1] + cols[i - 1].rightExtent + minGap + cols[i].leftExtent
            if (xs[i] < minAllowed) xs[i] = minAllowed
        }

        // Backward pass: keep final column cleanly inside the right barline.
        val lastMax = maxRightX - cols[n - 1].rightExtent
        if (xs[n - 1] > lastMax) {
            xs[n - 1] = lastMax
            for (i in n - 2 downTo 0) {
                val maxAllowed = xs[i + 1] - cols[i + 1].leftExtent - minGap - cols[i].rightExtent
                if (xs[i] > maxAllowed) xs[i] = maxAllowed
            }
        }

        val map = LinkedHashMap<Int, Float>(n)
        for (i in 0 until n) {
            map[cols[i].tickInBar] = xs[i]
        }
        return map to 1f
    }

    private fun computeChordStackOffsets(chord: JianpuItem.Chord, m: Metrics): List<Float> {
        // Returns deltaY relative to baselineY (`<= 0`, 0 for lowest note, decreasing upward).
        val offsets = ArrayList<Float>(chord.notes.size)
        var prevTopRel = 0f
        for ((idx, note) in chord.notes.withIndex()) {
            val relBaseline = if (idx == 0) {
                0f
            } else {
                val lowDots = (-note.pitch.octaveOffset).coerceAtLeast(0)
                val lowDotsH = if (lowDots > 0) {
                    2.0f + (lowDots - 1) * m.dotStepY + m.dotRadius * 2f
                } else {
                    0f
                }
                prevTopRel - m.chordStackGap - lowDotsH
            }
            offsets += relBaseline
            val highDots = note.pitch.octaveOffset.coerceAtLeast(0)
            val highDotsH = if (highDots > 0) {
                2.2f + (highDots - 1) * m.dotStepY + m.dotRadius * 2f
            } else {
                0f
            }
            prevTopRel = relBaseline - m.digitAscent - highDotsH
        }
        return offsets
    }

    private fun measureVoiceCoreExtents(voice: JianpuVoiceMeasure, m: Metrics): Pair<Float, Float> {
        var maxAbove = m.digitAscent + 4.5f
        var maxBelow = m.underlineGapFromDigit + m.underlineStepY + 4.0f
        for (item in voice.items) {
            when (item) {
                is JianpuItem.Chord -> {
                    val offsets = computeChordStackOffsets(item, m)
                    val topIdx = item.notes.lastIndex
                    val topNote = item.notes[topIdx]
                    val highDots = topNote.pitch.octaveOffset.coerceAtLeast(0)
                    var above = -offsets[topIdx] + m.digitAscent + if (highDots > 0) {
                        2.2f + (highDots - 1) * m.dotStepY + m.dotRadius * 2f
                    } else {
                        0f
                    }
                    if (item.articulation != null) above += if (item.articulation == NoteArticulation.PORTATO) 7.5f else 5.2f
                    if (item.accent != null) above += 6.2f
                    maxAbove = max(maxAbove, above + 2.5f)

                    val bottomNote = item.notes[0]
                    val lowDots = (-bottomNote.pitch.octaveOffset).coerceAtLeast(0)
                    val underBottom = when (item.underlineCount) {
                        2 -> m.underlineGapFromDigit + m.underlineStepY + m.underlineStroke * 0.5f
                        1 -> m.underlineGapFromDigit + m.underlineStroke * 0.5f
                        else -> 0f
                    }
                    val below = if (lowDots > 0) {
                        val startGap = if (item.underlineCount > 0) m.dotGapBelowUnderline else 2.2f
                        underBottom + startGap + m.dotRadius + (lowDots - 1) * m.dotStepY + m.dotRadius
                    } else {
                        underBottom
                    }
                    maxBelow = max(maxBelow, below + 3.0f)
                }
                is JianpuItem.Rest -> {
                    val underBottom = when (item.underlineCount) {
                        2 -> m.underlineGapFromDigit + m.underlineStepY + m.underlineStroke * 0.5f
                        1 -> m.underlineGapFromDigit + m.underlineStroke * 0.5f
                        else -> 0f
                    }
                    maxBelow = max(maxBelow, underBottom + 3.0f)
                }
                is JianpuItem.Dash -> Unit
            }
        }
        return maxAbove to maxBelow
    }

    private fun computeSystemVerticalPlan(
        sysIdx: Int,
        measures: List<JianpuMeasure>,
        ticksPerBar: Int,
        melody: MelodyStudioUiState,
        hasPdfChords: Boolean,
        validSlurKeys: Set<Pair<String, Boolean>>,
        metrics: Metrics
    ): SystemVerticalPlan {
        val sysStartTick = measures.first().barIndex * ticksPerBar
        val sysEndTick = (measures.last().barIndex + 1) * ticksPerBar

        var trebleCoreAbove = metrics.digitAscent + 5f
        var trebleCoreBelow = metrics.underlineGapFromDigit + metrics.underlineStepY + 4f
        var trebleHasTuplet = false
        var trebleHasTie = false
        var trebleHasSlur = false
        var trebleHasFermata = false

        var bassCoreAbove = metrics.digitAscent + 5f
        var bassCoreBelow = metrics.underlineGapFromDigit + metrics.underlineStepY + 4f
        var bassHasTuplet = false
        var bassHasTie = false
        var bassHasSlur = false
        var bassHasFermata = false

        var hasModulation = false
        for (ms in measures) {
            if (ms.modulationEvent != null) hasModulation = true
            val (ta, tb) = measureVoiceCoreExtents(ms.treble, metrics)
            trebleCoreAbove = max(trebleCoreAbove, ta)
            trebleCoreBelow = max(trebleCoreBelow, tb)
            if (ms.treble.tuplets.isNotEmpty()) trebleHasTuplet = true
            for (it in ms.treble.items) {
                if (it is JianpuItem.Chord) {
                    if (it.hasFermata) trebleHasFermata = true
                    if (it.notes.any { n -> n.tiedFromPrev || n.tiedToNext }) trebleHasTie = true
                    if (it.notes.any { n -> n.slurGroupId != null && (n.slurGroupId to false) in validSlurKeys }) {
                        trebleHasSlur = true
                    }
                } else if (it is JianpuItem.Rest && it.hasFermata) {
                    trebleHasFermata = true
                }
            }

            ms.bass?.let { bv ->
                val (ba, bb) = measureVoiceCoreExtents(bv, metrics)
                bassCoreAbove = max(bassCoreAbove, ba)
                bassCoreBelow = max(bassCoreBelow, bb)
                if (bv.tuplets.isNotEmpty()) bassHasTuplet = true
                for (it in bv.items) {
                    if (it is JianpuItem.Chord) {
                        if (it.hasFermata) bassHasFermata = true
                        if (it.notes.any { n -> n.tiedFromPrev || n.tiedToNext }) bassHasTie = true
                        if (it.notes.any { n -> n.slurGroupId != null && (n.slurGroupId to true) in validSlurKeys }) {
                            bassHasSlur = true
                        }
                    } else if (it is JianpuItem.Rest && it.hasFermata) {
                        bassHasFermata = true
                    }
                }
            }
        }

        // Also catch slurs passing straight through this system across a line break.
        for ((slurId, isBass) in validSlurKeys) {
            val gNotes = melody.notes.filter {
                !it.isRest && it.slurGroupId == slurId &&
                    (metrics.grandStaff && it.resolvedStaffPart(true) == StaffPart.BASS) == isBass
            }
            if (gNotes.isEmpty()) continue
            val firstT = gNotes.minOf { it.resolvedStartTick }
            val lastEndT = gNotes.maxOf { it.resolvedEndTick }
            if (firstT < sysEndTick && lastEndT > sysStartTick) {
                if (isBass) bassHasSlur = true else trebleHasSlur = true
            }
        }

        val hasChords = hasPdfChords && melody.chordSymbols.any {
            it.safeTick >= sysStartTick && it.safeTick < sysEndTick
        }
        val hasTempos = melody.tempoEvents.any { ev ->
            if (sysIdx == 0 && ev.safeStartTick == 0 && ev.kind == TempoEventKind.STEADY_BPM) {
                false // Already shown in Page 1 header
            } else if (ev.kind == TempoEventKind.RITARDANDO || ev.kind == TempoEventKind.ACCELERANDO) {
                ev.safeEndTick > sysStartTick && ev.safeStartTick < sysEndTick
            } else {
                ev.safeStartTick >= sysStartTick && ev.safeStartTick < sysEndTick
            }
        }
        val hasDyn = melody.dynamicMarks.any { it.tick in sysStartTick until sysEndTick } ||
            melody.hairpins.any { it.safeEndTick > sysStartTick && it.safeStartTick < sysEndTick }

        val trebleOverhead =
            (if (trebleHasTuplet) 12.5f else 0f) +
                (if (trebleHasTie) 9.5f else 0f) +
                (if (trebleHasSlur) 11.5f else 0f) +
                (if (trebleHasFermata) 11.5f else 0f) +
                (if (hasModulation) 13.5f else 11.0f) +
                (if (hasChords) 15.0f else 0f) +
                (if (hasTempos) 14.0f else 0f)
        val trebleTotalAbove = trebleCoreAbove + trebleOverhead
        val dynLaneH = if (hasDyn) 14.5f else 0f

        return if (metrics.grandStaff) {
            val bassOverhead =
                (if (bassHasTuplet) 12f else 0f) +
                    (if (bassHasTie) 8.5f else 0f) +
                    (if (bassHasSlur) 10.5f else 0f) +
                    (if (bassHasFermata) 10.5f else 0f)
            val bassTotalAbove = bassCoreAbove + bassOverhead
            val interStaffGap = 11f + dynLaneH
            val totalH = trebleTotalAbove + trebleCoreBelow + interStaffGap + bassTotalAbove + bassCoreBelow
            SystemVerticalPlan(
                trebleTotalAbove = trebleTotalAbove,
                trebleCoreAbove = trebleCoreAbove,
                trebleCoreBelow = trebleCoreBelow,
                bassTotalAbove = bassTotalAbove,
                bassCoreBelow = bassCoreBelow,
                hasDyn = hasDyn,
                hasChords = hasChords,
                hasTempos = hasTempos,
                hasModulation = hasModulation,
                interStaffGap = interStaffGap,
                dynLaneH = dynLaneH,
                totalHeight = totalH
            )
        } else {
            val totalH = trebleTotalAbove + trebleCoreBelow + dynLaneH
            SystemVerticalPlan(
                trebleTotalAbove = trebleTotalAbove,
                trebleCoreAbove = trebleCoreAbove,
                trebleCoreBelow = trebleCoreBelow,
                bassTotalAbove = 0f,
                bassCoreBelow = 0f,
                hasDyn = hasDyn,
                hasChords = hasChords,
                hasTempos = hasTempos,
                hasModulation = hasModulation,
                interStaffGap = 0f,
                dynLaneH = dynLaneH,
                totalHeight = totalH
            )
        }
    }

    // ========================================================================
    // System Renderer
    // ========================================================================

    private fun renderSystem(
        canvas: Canvas,
        sysIdx: Int,
        slice: JianpuSystemSlice,
        measures: List<JianpuMeasure>,
        plan: SystemVerticalPlan,
        topY: Float,
        systemLeftX: Float,
        systemAvailW: Float,
        maxBarsPerSystem: Int,
        minBarFloor: Float,
        ticksPerBar: Int,
        totalBars: Int,
        melody: MelodyStudioUiState,
        hasPdfChords: Boolean,
        metrics: Metrics,
        digitPaint: Paint,
        ink: Int,
        mutedInk: Int
    ) {
        val barCount = measures.size
        val colSpecsPerBar = measures.map { buildColumnSpecs(it, metrics) }
        val minWs = FloatArray(barCount) { i ->
            val cols = colSpecsPerBar[i]
            val colsW = cols.sumOf { (it.leftExtent + it.rightExtent).toDouble() }.toFloat() +
                (cols.size - 1).coerceAtLeast(0) * metrics.minColGap
            val modExtra = if (i > 0 && measures[i].modulationEvent != null) 4f else 0f
            max(minBarFloor, metrics.barPadL + modExtra + colsW + metrics.barPadR)
        }
        val sumMin = minWs.sum().coerceAtLeast(1f)
        val targetSysW = if (!slice.isFinalSystem) {
            systemAvailW
        } else {
            val proportionalCap = (systemAvailW / maxBarsPerSystem.toFloat()) * barCount
            min(systemAvailW, max(sumMin * 1.12f, proportionalCap))
        }
        val barWidths = FloatArray(barCount)
        if (sumMin >= targetSysW) {
            for (i in 0 until barCount) {
                barWidths[i] = targetSysW * (minWs[i] / sumMin)
            }
        } else {
            val extra = targetSysW - sumMin
            val avg = targetSysW / barCount.toFloat()
            val weights = FloatArray(barCount) { i -> minWs[i] * 0.45f + avg * 0.55f }
            val sumW = weights.sum().coerceAtLeast(1f)
            for (i in 0 until barCount) {
                barWidths[i] = minWs[i] + extra * (weights[i] / sumW)
            }
        }

        val trebleBaselineY = topY + plan.trebleTotalAbove
        val bassBaselineY = if (metrics.grandStaff) {
            trebleBaselineY + plan.trebleCoreBelow + plan.interStaffGap + plan.bassTotalAbove
        } else {
            trebleBaselineY
        }
        val barLineTopY = trebleBaselineY - metrics.digitAscent - 2.6f
        val barLineBottomY = if (metrics.grandStaff) {
            bassBaselineY + metrics.underlineGapFromDigit + metrics.underlineStepY + 2.6f
        } else {
            trebleBaselineY + metrics.underlineGapFromDigit + metrics.underlineStepY + 2.6f
        }

        val barLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            strokeWidth = 0.85f
        }
        if (metrics.grandStaff) {
            val leftLinePaint = Paint(barLinePaint).apply { strokeWidth = 1.25f }
            canvas.drawLine(systemLeftX, barLineTopY, systemLeftX, barLineBottomY, leftLinePaint)
            StaffScoreEngraver.drawPianoGrandBrace(
                canvas = canvas,
                barLineX = systemLeftX,
                topY = barLineTopY,
                bottomY = barLineBottomY,
                lineSpacing = metrics.glyphS * 1.15f,
                color = ink
            )
        }

        val barGeoms = ArrayList<BarLayoutGeom>(barCount)
        val anchors = mutableListOf<RenderedAnchor>()
        val pendingFermatas = mutableListOf<PendingFermata>()
        val tupletTopsByVoice = floatArrayOf(trebleBaselineY - metrics.digitAscent, bassBaselineY - metrics.digitAscent)

        var curX = systemLeftX
        for (i in 0 until barCount) {
            val ms = measures[i]
            val bLeft = curX
            val bRight = curX + barWidths[i]
            val modExtra = if (i > 0 && ms.modulationEvent != null) 4f else 0f
            val padL = (if (!metrics.grandStaff && i == 0) metrics.barPadL * 0.45f else metrics.barPadL) + modExtra
            val (tickX, itemScale) = layoutBarColumns(
                cols = colSpecsPerBar[i],
                barLeftX = bLeft,
                barRightX = bRight,
                ticksPerBar = ticksPerBar,
                padL = padL,
                padR = metrics.barPadR,
                minGap = metrics.minColGap
            )
            barGeoms += BarLayoutGeom(ms.barIndex, ms, bLeft, bRight, tickX, itemScale)

            // Thin double barline before a mid-system key modulation
            if (i > 0 && ms.modulationEvent != null) {
                canvas.drawLine(bLeft - 2.3f, barLineTopY, bLeft - 2.3f, barLineBottomY, barLinePaint)
                canvas.drawLine(bLeft, barLineTopY, bLeft, barLineBottomY, barLinePaint)
            }

            renderVoiceMeasure(
                canvas = canvas,
                voice = ms.treble,
                baselineY = trebleBaselineY,
                ticksPerBar = ticksPerBar,
                tickX = tickX,
                scale = itemScale,
                m = metrics,
                digitPaint = digitPaint,
                ink = ink,
                outAnchors = anchors,
                outFermatas = pendingFermatas,
                outVoiceTopY = tupletTopsByVoice
            )
            ms.bass?.let { bv ->
                renderVoiceMeasure(
                    canvas = canvas,
                    voice = bv,
                    baselineY = bassBaselineY,
                    ticksPerBar = ticksPerBar,
                    tickX = tickX,
                    scale = itemScale,
                    m = metrics,
                    digitPaint = digitPaint,
                    ink = ink,
                    outAnchors = anchors,
                    outFermatas = pendingFermatas,
                    outVoiceTopY = tupletTopsByVoice
                )
            }

            // Right barline
            val isLastBarOfScore = ms.barIndex == totalBars - 1
            val nextInSysMod = (i + 1 < barCount) && (measures[i + 1].modulationEvent != null)
            val nextSysStartsWithMod = (i == barCount - 1) && (ms.barIndex + 1 < totalBars) &&
                (melody.keySignatureEventAtBar(ms.barIndex + 1) != null)

            if (isLastBarOfScore) {
                canvas.drawLine(bRight - 2.6f, barLineTopY, bRight - 2.6f, barLineBottomY, barLinePaint)
                val thickPaint = Paint(barLinePaint).apply { strokeWidth = 2.1f }
                canvas.drawLine(bRight, barLineTopY, bRight, barLineBottomY, thickPaint)
            } else if (nextSysStartsWithMod) {
                canvas.drawLine(bRight - 2.3f, barLineTopY, bRight - 2.3f, barLineBottomY, barLinePaint)
                canvas.drawLine(bRight, barLineTopY, bRight, barLineBottomY, barLinePaint)
            } else if (!nextInSysMod) {
                canvas.drawLine(bRight, barLineTopY, bRight, barLineBottomY, barLinePaint)
            }

            curX = bRight
        }

        // Ties (above digits/dots/articulations)
        renderSystemTies(
            canvas = canvas,
            anchors = anchors,
            barGeoms = barGeoms,
            ticksPerBar = ticksPerBar,
            ink = ink,
            pendingFermatas = pendingFermatas,
            voiceTopY = tupletTopsByVoice
        )

        // Phrase slurs (above ties & tuplets, strictly isolated by voice, with line-break continuation)
        renderSystemSlurs(
            canvas = canvas,
            allScoreNotes = melody.notes,
            anchors = anchors,
            barGeoms = barGeoms,
            ticksPerBar = ticksPerBar,
            m = metrics,
            ink = ink,
            pendingFermatas = pendingFermatas,
            voiceTopY = tupletTopsByVoice
        )

        // Fermatas (above everything belonging to the note/slur)
        for (pf in pendingFermatas) {
            val baseY = pf.minTopY - 2.0f
            val newTop = StaffScoreEngraver.drawFermataGlyph(
                canvas = canvas,
                cx = pf.xCenter,
                baseY = baseY,
                lineSpacing = metrics.glyphS * 0.92f,
                color = ink
            )
            val vIdx = if (pf.isBass) 1 else 0
            tupletTopsByVoice[vIdx] = min(tupletTopsByVoice[vIdx], newTop)
        }

        val sysStartTick = measures.first().barIndex * ticksPerBar
        val sysEndTick = (measures.last().barIndex + 1) * ticksPerBar
        val sysRightX = barGeoms.last().barRightX
        val tickToX: (Int) -> Float = { tick ->
            resolveSystemTickX(tick, sysStartTick, sysEndTick, ticksPerBar, barGeoms, sysRightX)
        }

        // Bar number (at start of system) & mid-score modulation markers
        val trebleClearTopY = min(tupletTopsByVoice[0], trebleBaselineY - metrics.digitAscent - 4f)
        val badgeBaselineY = max(topY + 9f, trebleClearTopY - 4.0f)
        val barNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 8.4f
            typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
            textAlign = Paint.Align.LEFT
        }
        val modPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 8.8f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        var headerTopY = badgeBaselineY - 8.5f
        for ((idx, bg) in barGeoms.withIndex()) {
            val modEv = bg.measure.modulationEvent
            if (idx == 0) {
                val numText = "${bg.barIndex + 1}"
                canvas.drawText(numText, bg.barLeftX, badgeBaselineY, barNumPaint)
                if (modEv != null) {
                    val labelX = bg.barLeftX + barNumPaint.measureText(numText) + 5.5f
                    drawInlineTextWithAccidentals(
                        canvas = canvas,
                        text = "转 ${JianpuKeyNotation.compactKeyText(modEv.keySignature)}",
                        startX = labelX,
                        baselineY = badgeBaselineY,
                        paint = modPaint,
                        accScale = 2.5f
                    )
                    headerTopY = min(headerTopY, badgeBaselineY - 9.2f)
                }
            } else if (modEv != null) {
                drawInlineTextWithAccidentals(
                    canvas = canvas,
                    text = "转 ${JianpuKeyNotation.compactKeyText(modEv.keySignature)}",
                    startX = bg.barLeftX + 2.5f,
                    baselineY = badgeBaselineY,
                    paint = modPaint,
                    accScale = 2.5f
                )
                headerTopY = min(headerTopY, badgeBaselineY - 9.2f)
            }
        }

        // Above-staff chord symbols
        var nextLaneTopY = headerTopY
        if (hasPdfChords && plan.hasChords) {
            val chordBaselineY = max(topY + 9.5f, nextLaneTopY - 4.0f)
            renderSystemChords(
                canvas = canvas,
                chordSymbols = melody.chordSymbols,
                sysStartTick = sysStartTick,
                sysEndTick = sysEndTick,
                tickToX = tickToX,
                baselineY = chordBaselineY,
                maxRightX = sysRightX + 10f,
                ink = ink
            )
            nextLaneTopY = chordBaselineY - 10.8f
        }

        // Tempo map marks (skip duplicate steady BPM at tick 0 on Page 1)
        if (plan.hasTempos) {
            val tempoBaselineY = max(topY + 9.0f, nextLaneTopY - 3.6f)
            renderSystemTempos(
                canvas = canvas,
                sysIdx = sysIdx,
                tempoEvents = melody.tempoEvents,
                sysStartTick = sysStartTick,
                sysEndTick = sysEndTick,
                sysLeftContX = systemLeftX + 2f,
                sysRightContX = sysRightX - 2f,
                tickToX = tickToX,
                baselineY = tempoBaselineY,
                ink = ink
            )
        }

        // Dynamics & hairpins (between staves for Grand Staff, below voice for single staff)
        if (plan.hasDyn) {
            val dynCenterY = if (metrics.grandStaff) {
                trebleBaselineY + plan.trebleCoreBelow + plan.interStaffGap * 0.5f
            } else {
                trebleBaselineY + plan.trebleCoreBelow + plan.dynLaneH * 0.52f
            }
            renderSystemDynamics(
                canvas = canvas,
                dynamicMarks = melody.dynamicMarks,
                hairpins = melody.hairpins,
                sysStartTick = sysStartTick,
                sysEndTick = sysEndTick,
                sysLeftContX = systemLeftX + 2f,
                sysRightContX = sysRightX - 2f,
                tickToX = tickToX,
                laneCenterY = dynCenterY,
                ink = ink
            )
        }
    }

    private fun renderVoiceMeasure(
        canvas: Canvas,
        voice: JianpuVoiceMeasure,
        baselineY: Float,
        ticksPerBar: Int,
        tickX: Map<Int, Float>,
        scale: Float,
        m: Metrics,
        digitPaint: Paint,
        ink: Int,
        outAnchors: MutableList<RenderedAnchor>,
        outFermatas: MutableList<PendingFermata>,
        outVoiceTopY: FloatArray
    ) {
        if (voice.items.isEmpty()) return
        val vIdx = if (voice.isBass) 1 else 0
        val effDigitSize = m.digitSize * scale
        val prevTextSize = digitPaint.textSize
        digitPaint.textSize = effDigitSize
        val effHalfW = m.digitHalfW * scale
        val effAscent = m.digitAscent * scale
        val effDotR = (m.dotRadius * scale).coerceAtLeast(0.85f)
        val effDotStepY = m.dotStepY * scale
        val effAccScale = m.accScale * scale
        val effAugR = (m.augDotRadius * scale).coerceAtLeast(0.95f)
        val effAugTotalW = m.augDotTotalW * scale
        val effDashHalfW = m.dashHalfW * scale

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            style = Paint.Style.FILL
        }
        val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            style = Paint.Style.STROKE
            strokeWidth = (m.dashStroke * scale).coerceAtLeast(0.9f)
            strokeCap = Paint.Cap.ROUND
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            style = Paint.Style.STROKE
            strokeWidth = m.underlineStroke
            strokeCap = Paint.Cap.SQUARE
        }

        val itemTopYs = FloatArray(voice.items.size) { baselineY - effAscent }
        val itemAnchorIndices = IntArray(voice.items.size) { -1 }

        for ((idx, item) in voice.items.withIndex()) {
            val cx = tickX[item.tickInBar] ?: continue
            when (item) {
                is JianpuItem.Chord -> {
                    val offsets = computeChordStackOffsets(item, m)
                    var highestY = baselineY - effAscent
                    for ((nIdx, note) in item.notes.withIndex()) {
                        val noteBaseY = baselineY + offsets[nIdx] * scale
                        canvas.drawText(note.pitch.digit.toString(), cx, noteBaseY, digitPaint)

                        // Vector accidental immediately to the upper-left of the digit
                        if (note.accidental != AccidentalSign.NONE) {
                            val accCx = cx - effHalfW - effAccScale * 0.56f - 0.9f * scale
                            val accCy = noteBaseY - effAscent * 0.68f
                            drawAccidental(canvas, note.accidental, accCx, accCy, effAccScale, ink)
                        }

                        // High octave dots (centered above this digit)
                        val highDots = note.pitch.octaveOffset.coerceAtLeast(0)
                        if (highDots > 0) {
                            val firstDotY = noteBaseY - effAscent - 2.2f * scale - effDotR
                            for (d in 0 until highDots) {
                                val dy = firstDotY - d * effDotStepY
                                canvas.drawCircle(cx, dy, effDotR, dotPaint)
                                highestY = min(highestY, dy - effDotR)
                            }
                        } else {
                            highestY = min(highestY, noteBaseY - effAscent)
                        }

                        // Low octave dots (below underlines for bottom note; tightly below digit for upper chord notes)
                        val lowDots = (-note.pitch.octaveOffset).coerceAtLeast(0)
                        if (lowDots > 0) {
                            val firstDotY = if (nIdx == 0) {
                                val underBottom = when (item.underlineCount) {
                                    2 -> baselineY + m.underlineGapFromDigit + m.underlineStepY + m.underlineStroke * 0.5f
                                    1 -> baselineY + m.underlineGapFromDigit + m.underlineStroke * 0.5f
                                    else -> baselineY
                                }
                                underBottom + (if (item.underlineCount > 0) m.dotGapBelowUnderline else 2.2f) + effDotR
                            } else {
                                noteBaseY + 2.0f * scale + effDotR
                            }
                            for (d in 0 until lowDots) {
                                canvas.drawCircle(cx, firstDotY + d * effDotStepY, effDotR, dotPaint)
                            }
                        }
                    }

                    // Augmentation dot (for dotted quarter `5·` and dotted eighth `5·`)
                    if (item.isDotted) {
                        val dotX = cx + effHalfW + 2.2f * scale + effAugR
                        val dotY = baselineY - effAscent * 0.44f
                        canvas.drawCircle(dotX, dotY, effAugR, dotPaint)
                    }

                    // Articulation above top note (staccato drawn as crisp inverted wedge `▼`, never a round dot!)
                    var markTopY = highestY
                    item.articulation?.let { art ->
                        markTopY = drawJianpuArticulation(canvas, cx, markTopY, m.glyphS, art, ink)
                    }
                    item.accent?.let { acc ->
                        markTopY = when (acc) {
                            NoteAccent.ACCENT -> StaffScoreEngraver.drawAccentChevron(
                                canvas = canvas,
                                cx = cx,
                                refY = markTopY,
                                placeAbove = true,
                                lineSpacing = m.glyphS * 0.90f,
                                color = ink
                            )
                            NoteAccent.MARCATO -> StaffScoreEngraver.drawMarcatoWedge(
                                canvas = canvas,
                                cx = cx,
                                refTopY = markTopY,
                                lineSpacing = m.glyphS * 0.90f,
                                color = ink
                            )
                        }
                    }

                    itemTopYs[idx] = markTopY
                    outVoiceTopY[vIdx] = min(outVoiceTopY[vIdx], markTopY)

                    val anchor = RenderedAnchor(
                        barIndex = voice.barIndex,
                        absStartTick = voice.barIndex * ticksPerBar + item.tickInBar,
                        isBass = voice.isBass,
                        xCenter = cx,
                        sourceNoteIds = item.notes.mapNotNull { it.sourceNoteId }.toSet(),
                        slurGroupIds = item.notes.mapNotNull { it.slurGroupId }.toSet(),
                        notes = item.notes,
                        topExtremeY = markTopY
                    )
                    itemAnchorIndices[idx] = outAnchors.size
                    outAnchors += anchor

                    if (item.hasFermata) {
                        outFermatas += PendingFermata(cx, voice.isBass, markTopY - 1.2f)
                    }
                }

                is JianpuItem.Rest -> {
                    canvas.drawText("0", cx, baselineY, digitPaint)
                    if (item.isDotted) {
                        val dotX = cx + effHalfW + 2.2f * scale + effAugR
                        val dotY = baselineY - effAscent * 0.44f
                        canvas.drawCircle(dotX, dotY, effAugR, dotPaint)
                    }
                    val topY = baselineY - effAscent
                    itemTopYs[idx] = topY
                    outVoiceTopY[vIdx] = min(outVoiceTopY[vIdx], topY)
                    if (item.hasFermata) {
                        outFermatas += PendingFermata(cx, voice.isBass, topY - 2.0f)
                    }
                }

                is JianpuItem.Dash -> {
                    val midY = baselineY - effAscent * 0.46f
                    canvas.drawLine(cx - effDashHalfW, midY, cx + effDashHalfW, midY, dashPaint)
                    itemTopYs[idx] = midY - 1.5f
                }
            }
        }

        // Underlines (`减时线`) grouped across beat/tuplet spans
        for (span in voice.underlines) {
            val firstItem = voice.items[span.startItemIndex]
            val lastItem = voice.items[span.endItemIndex]
            val x1 = (tickX[firstItem.tickInBar] ?: continue) - effHalfW - 0.7f * scale
            val lastHasDot = (lastItem is JianpuItem.Chord && lastItem.isDotted) ||
                (lastItem is JianpuItem.Rest && lastItem.isDotted)
            val x2 = (tickX[lastItem.tickInBar] ?: continue) + effHalfW +
                (if (lastHasDot) effAugTotalW - 0.4f * scale else 0.7f * scale)
            val y = baselineY + m.underlineGapFromDigit + (span.level - 1) * m.underlineStepY
            canvas.drawLine(x1, y, x2, y, linePaint)
        }

        // Tuplet brackets (`┌ 3 ┐`, `┌ 5 ┐`, etc.)
        for (tup in voice.tuplets) {
            val firstItem = voice.items[tup.startItemIndex]
            val lastItem = voice.items[tup.endItemIndex]
            val x1 = (tickX[firstItem.tickInBar] ?: continue) - effHalfW
            val x2 = (tickX[lastItem.tickInBar] ?: continue) + effHalfW
            var minTop = baselineY - effAscent
            for (k in tup.startItemIndex..tup.endItemIndex) {
                minTop = min(minTop, itemTopYs[k])
            }
            val bracketY = minTop - 5.2f
            StaffScoreEngraver.drawTupletBracket(
                canvas = canvas,
                x1 = x1,
                x2 = x2,
                y = bracketY,
                placeAbove = true,
                numText = tup.count.toString(),
                lineSpacing = m.glyphS * 0.88f,
                paperBgColor = Color.WHITE,
                color = ink
            )
            val bracketTop = bracketY - 4.8f
            outVoiceTopY[vIdx] = min(outVoiceTopY[vIdx], bracketTop)
            for (k in tup.startItemIndex..tup.endItemIndex) {
                val aIdx = itemAnchorIndices[k]
                if (aIdx >= 0) {
                    outAnchors[aIdx].topExtremeY = min(outAnchors[aIdx].topExtremeY, bracketTop)
                }
            }
            for (pf in outFermatas) {
                if (pf.isBass == voice.isBass && pf.xCenter in (x1 - 2f)..(x2 + 2f)) {
                    pf.minTopY = min(pf.minTopY, bracketTop)
                }
            }
        }

        digitPaint.textSize = prevTextSize
    }

    /**
     * Renders Jianpu articulation marks above a digit.
     * Uses a crisp small inverted filled wedge (`▼`) for [NoteArticulation.STACCATO] so it is
     * never confused with a high-octave dot (`·`).
     */
    private fun drawJianpuArticulation(
        canvas: Canvas,
        cx: Float,
        topY: Float,
        glyphS: Float,
        articulation: NoteArticulation,
        color: Int
    ): Float {
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.05f
            strokeCap = Paint.Cap.ROUND
        }

        fun drawWedge(tipY: Float, halfW: Float, height: Float): Float {
            val baseY = tipY - height
            val p = Path().apply {
                moveTo(cx, tipY)
                lineTo(cx - halfW, baseY)
                lineTo(cx + halfW, baseY)
                close()
            }
            canvas.drawPath(p, fillPaint)
            return baseY
        }

        return when (articulation) {
            NoteArticulation.STACCATO -> {
                drawWedge(topY - 1.8f, glyphS * 0.24f, glyphS * 0.46f) - 1.0f
            }
            NoteArticulation.STACCATISSIMO -> {
                drawWedge(topY - 1.7f, glyphS * 0.22f, glyphS * 0.68f) - 1.0f
            }
            NoteArticulation.TENUTO -> {
                val y = topY - 2.6f
                val halfW = glyphS * 0.56f
                canvas.drawLine(cx - halfW, y, cx + halfW, y, strokePaint)
                y - 1.4f
            }
            NoteArticulation.PORTATO -> {
                val wedgeTop = drawWedge(topY - 1.8f, glyphS * 0.22f, glyphS * 0.40f)
                val barY = wedgeTop - 1.8f
                val halfW = glyphS * 0.56f
                canvas.drawLine(cx - halfW, barY, cx + halfW, barY, strokePaint)
                barY - 1.4f
            }
        }
    }

    // ========================================================================
    // System-Level Ties, Slurs, Chords, Tempos & Dynamics
    // ========================================================================

    private fun renderSystemTies(
        canvas: Canvas,
        anchors: List<RenderedAnchor>,
        barGeoms: List<BarLayoutGeom>,
        ticksPerBar: Int,
        ink: Int,
        pendingFermatas: List<PendingFermata>,
        voiceTopY: FloatArray
    ) {
        if (anchors.isEmpty() || barGeoms.isEmpty()) return
        val sysFirstBar = barGeoms.first().barIndex
        val sysLastBar = barGeoms.last().barIndex
        val sysLeftX = barGeoms.first().barLeftX
        val sysRightX = barGeoms.last().barRightX
        val drawnPairs = HashSet<Pair<Int, Int>>()

        for (i in anchors.indices) {
            val a = anchors[i]
            val vIdx = if (a.isBass) 1 else 0
            // Incoming tie from the previous PDF system
            if (a.barIndex == sysFirstBar && (a.absStartTick % ticksPerBar) == 0 && a.notes.any { it.tiedFromPrev }) {
                val x1 = max(sysLeftX + 1.2f, a.xCenter - 11f)
                val x2 = a.xCenter - 0.8f
                if (x2 > x1 + 2.5f) {
                    val y = a.topExtremeY - 1.8f
                    val apex = drawTaperedArchAbove(canvas, x1, y, x2, y, 4.0f, 1.0f, ink)
                    a.topExtremeY = min(a.topExtremeY, apex - 0.8f)
                    voiceTopY[vIdx] = min(voiceTopY[vIdx], apex - 0.8f)
                    pushFermatasAbove(pendingFermatas, a.isBass, x1, x2, apex - 0.8f)
                }
            }

            // Outgoing tie to matching next anchor in this system (or stub at right edge of system)
            val tiedNotes = a.notes.filter { it.tiedToNext && it.sourceNoteId != null }
            if (tiedNotes.isEmpty()) continue

            var matchedNextIdx = -1
            for (tn in tiedNotes) {
                val nextIdx = anchors.indexOfFirst { cand ->
                    cand.isBass == a.isBass &&
                        cand.absStartTick > a.absStartTick &&
                        cand.notes.any { it.tiedFromPrev && it.sourceNoteId == tn.sourceNoteId && it.midiNote == tn.midiNote }
                }
                if (nextIdx >= 0) {
                    matchedNextIdx = nextIdx
                    break
                }
            }

            if (matchedNextIdx >= 0) {
                val pairKey = i to matchedNextIdx
                if (!drawnPairs.add(pairKey)) continue
                val b = anchors[matchedNextIdx]
                val x1 = a.xCenter + 0.8f
                val x2 = b.xCenter - 0.8f
                if (x2 > x1 + 2.5f) {
                    var clearY = min(a.topExtremeY, b.topExtremeY)
                    for (mid in anchors) {
                        if (mid.isBass == a.isBass && mid.xCenter > x1 + 1f && mid.xCenter < x2 - 1f) {
                            clearY = min(clearY, mid.topExtremeY)
                        }
                    }
                    val endY = clearY - 1.8f
                    val arch = min(7.2f, 3.4f + (x2 - x1) * 0.055f)
                    val apex = drawTaperedArchAbove(canvas, x1, endY, x2, endY, arch, 1.05f, ink)
                    for (k in anchors) {
                        if (k.isBass == a.isBass && k.xCenter in (x1 - 1f)..(x2 + 1f)) {
                            k.topExtremeY = min(k.topExtremeY, apex - 0.8f)
                        }
                    }
                    voiceTopY[vIdx] = min(voiceTopY[vIdx], apex - 0.8f)
                    pushFermatasAbove(pendingFermatas, a.isBass, x1, x2, apex - 0.8f)
                }
            } else if (a.barIndex == sysLastBar) {
                val x1 = a.xCenter + 0.8f
                val x2 = min(sysRightX - 1.2f, a.xCenter + 12f)
                if (x2 > x1 + 2.5f) {
                    val y = a.topExtremeY - 1.8f
                    val apex = drawTaperedArchAbove(canvas, x1, y, x2, y, 4.0f, 1.0f, ink)
                    a.topExtremeY = min(a.topExtremeY, apex - 0.8f)
                    voiceTopY[vIdx] = min(voiceTopY[vIdx], apex - 0.8f)
                    pushFermatasAbove(pendingFermatas, a.isBass, x1, x2, apex - 0.8f)
                }
            }
        }
    }

    private fun renderSystemSlurs(
        canvas: Canvas,
        allScoreNotes: List<MelodyScoreNote>,
        anchors: List<RenderedAnchor>,
        barGeoms: List<BarLayoutGeom>,
        ticksPerBar: Int,
        m: Metrics,
        ink: Int,
        pendingFermatas: List<PendingFermata>,
        voiceTopY: FloatArray
    ) {
        if (barGeoms.isEmpty()) return
        val sysStartTick = barGeoms.first().barIndex * ticksPerBar
        val sysEndTick = (barGeoms.last().barIndex + 1) * ticksPerBar
        val sysLeftX = barGeoms.first().barLeftX + 1.5f
        val sysRightX = barGeoms.last().barRightX - 1.5f

        val groups = allScoreNotes
            .asSequence()
            .filter { !it.isRest && it.slurGroupId != null }
            .groupBy { it.slurGroupId!! to (m.grandStaff && it.resolvedStaffPart(true) == StaffPart.BASS) }

        for ((key, groupNotes) in groups) {
            val (slurId, isBass) = key
            val distinctOnsets = groupNotes.map { it.resolvedStartTick }.distinct().sorted()
            if (distinctOnsets.size < 2) continue
            val phraseFirstTick = distinctOnsets.first()
            val phraseLastStartTick = distinctOnsets.last()
            val phraseMaxEndTick = groupNotes.maxOf { it.resolvedEndTick }
            if (phraseMaxEndTick <= sysStartTick || phraseFirstTick >= sysEndTick) continue

            val groupIds = groupNotes.map { it.id }.toSet()
            val matching = anchors
                .filter { it.isBass == isBass && (slurId in it.slurGroupIds || it.sourceNoteIds.any { id -> id in groupIds }) }
                .sortedBy { it.xCenter }
            val contLeft = phraseFirstTick < sysStartTick
            val contRight = phraseLastStartTick >= sysEndTick ||
                groupNotes.any { it.resolvedStartTick == phraseLastStartTick && it.resolvedEndTick > sysEndTick }

            if (matching.isEmpty() && !contLeft) continue
            val x1 = if (contLeft) sysLeftX else matching.first().xCenter + 0.5f
            val x2 = if (contRight) sysRightX else (matching.lastOrNull()?.xCenter ?: sysRightX) - 0.5f
            if (x2 <= x1 + 4f) continue

            val vIdx = if (isBass) 1 else 0
            var minObsY = matching.minOfOrNull { it.topExtremeY } ?: voiceTopY[vIdx]
            for (obs in anchors) {
                if (obs.isBass == isBass && obs.xCenter in (x1 - 1.5f)..(x2 + 1.5f)) {
                    minObsY = min(minObsY, obs.topExtremeY)
                }
            }
            val endY = minObsY - 2.4f
            val arch = min(10.2f, 4.6f + (x2 - x1) * 0.032f)
            val apex = drawTaperedArchAbove(canvas, x1, endY, x2, endY, arch, 1.25f, ink)

            for (obs in anchors) {
                if (obs.isBass == isBass && obs.xCenter in (x1 - 1.5f)..(x2 + 1.5f)) {
                    obs.topExtremeY = min(obs.topExtremeY, apex - 0.8f)
                }
            }
            voiceTopY[vIdx] = min(voiceTopY[vIdx], apex - 0.8f)
            pushFermatasAbove(pendingFermatas, isBass, x1, x2, apex - 0.8f)
        }
    }

    private fun drawTaperedArchAbove(
        canvas: Canvas,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        archHeight: Float,
        midThickness: Float,
        color: Int
    ): Float {
        val span = x2 - x1
        val cp1x = x1 + span * 0.25f
        val cp2x = x1 + span * 0.75f
        val outerCp1y = y1 + (y2 - y1) * 0.25f - archHeight
        val outerCp2y = y1 + (y2 - y1) * 0.75f - archHeight
        val innerCp1y = outerCp1y + midThickness
        val innerCp2y = outerCp2y + midThickness

        val path = Path().apply {
            moveTo(x1, y1)
            cubicTo(cp1x, outerCp1y, cp2x, outerCp2y, x2, y2)
            cubicTo(cp2x, innerCp2y, cp1x, innerCp1y, x1, y1)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
        return min(y1, y2) - archHeight * 0.75f
    }

    private fun pushFermatasAbove(
        fermatas: List<PendingFermata>,
        isBass: Boolean,
        x1: Float,
        x2: Float,
        minTopY: Float
    ) {
        for (pf in fermatas) {
            if (pf.isBass == isBass && pf.xCenter in (x1 - 2.5f)..(x2 + 2.5f)) {
                pf.minTopY = min(pf.minTopY, minTopY)
            }
        }
    }

    private fun renderSystemChords(
        canvas: Canvas,
        chordSymbols: List<ScoreChordSymbol>,
        sysStartTick: Int,
        sysEndTick: Int,
        tickToX: (Int) -> Float,
        baselineY: Float,
        maxRightX: Float,
        ink: Int
    ) {
        val visible = chordSymbols
            .filter { it.safeTick in sysStartTick until sysEndTick }
            .sortedBy { it.safeTick }
        if (visible.isEmpty()) return

        val rootPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 9.8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val qualPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 8.0f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 8.9f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }

        var lastRightX = -10_000f
        for (cs in visible) {
            val parts = StaffScoreEngraver.splitChordDisplayParts(cs.symbol)
            if (parts.root.isEmpty()) continue
            val rootW = rootPaint.measureText(parts.root)
            val qualW = if (parts.quality.isNotEmpty()) qualPaint.measureText(parts.quality) else 0f
            val slashW = if (parts.slashBass.isNotEmpty()) slashPaint.measureText(parts.slashBass) else 0f
            val totalW = rootW + qualW + slashW

            val anchorX = tickToX(cs.safeTick)
            var drawX = max(anchorX - rootW * 0.35f, lastRightX + 3.0f)
            if (drawX + totalW > maxRightX) {
                drawX = max(lastRightX + 2.0f, maxRightX - totalW)
            }
            canvas.drawText(parts.root, drawX, baselineY, rootPaint)
            var cx = drawX + rootW
            if (parts.quality.isNotEmpty()) {
                canvas.drawText(parts.quality, cx, baselineY - 0.6f, qualPaint)
                cx += qualW
            }
            if (parts.slashBass.isNotEmpty()) {
                canvas.drawText(parts.slashBass, cx, baselineY, slashPaint)
            }
            lastRightX = drawX + totalW
        }
    }

    private fun renderSystemTempos(
        canvas: Canvas,
        sysIdx: Int,
        tempoEvents: List<ScoreTempoEvent>,
        sysStartTick: Int,
        sysEndTick: Int,
        sysLeftContX: Float,
        sysRightContX: Float,
        tickToX: (Int) -> Float,
        baselineY: Float,
        ink: Int
    ) {
        val boldRoman = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 9.0f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val boldItalic = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 9.0f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
            textAlign = Paint.Align.LEFT
        }

        for (ev in tempoEvents) {
            val t0 = ev.safeStartTick
            val t1 = ev.safeEndTick
            if (sysIdx == 0 && t0 == 0 && ev.kind == TempoEventKind.STEADY_BPM) continue
            val isSpan = ev.kind == TempoEventKind.RITARDANDO || ev.kind == TempoEventKind.ACCELERANDO
            if (!isSpan && t0 !in sysStartTick until sysEndTick) continue
            if (isSpan && (t1 <= sysStartTick || t0 >= sysEndTick)) continue

            when (ev.kind) {
                TempoEventKind.STEADY_BPM -> {
                    var cx = tickToX(t0)
                    ev.term?.let { term ->
                        val s = "${term.italianName} "
                        canvas.drawText(s, cx, baselineY, boldRoman)
                        cx += boldRoman.measureText(s)
                    }
                    cx += StaffScoreEngraver.drawMiniQuarterNoteInline(canvas, cx, baselineY, 8.6f, ink) + 1.8f
                    val numPaint = Paint(boldRoman).apply {
                        textSize = 8.4f
                        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                    }
                    canvas.drawText("= ${ev.bpm.coerceIn(36, 240)}", cx, baselineY, numPaint)
                }
                TempoEventKind.A_TEMPO -> {
                    canvas.drawText("a tempo", tickToX(t0), baselineY, boldItalic)
                }
                TempoEventKind.RITARDANDO, TempoEventKind.ACCELERANDO -> {
                    val contLeft = t0 < sysStartTick
                    val contRight = t1 > sysEndTick
                    val xStart = if (contLeft) sysLeftContX else tickToX(t0)
                    val xEnd = if (contRight) sysRightContX else tickToX(t1)
                    val baseWord = if (ev.kind == TempoEventKind.RITARDANDO) "rit." else "accel."
                    val word = if (contLeft) "($baseWord)" else baseWord
                    canvas.drawText(word, xStart, baselineY, boldItalic)
                    val dashStart = xStart + boldItalic.measureText(word) + 3.0f
                    val lineY = baselineY - 2.5f
                    if (xEnd > dashStart + 5f) {
                        val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = ink
                            style = Paint.Style.STROKE
                            strokeWidth = 0.85f
                            pathEffect = DashPathEffect(floatArrayOf(3.8f, 3.0f), 0f)
                        }
                        canvas.drawLine(dashStart, lineY, xEnd, lineY, dashPaint)
                        if (!contRight) {
                            val hookPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = ink
                                style = Paint.Style.STROKE
                                strokeWidth = 0.85f
                            }
                            canvas.drawLine(xEnd, lineY, xEnd, lineY + 3.0f, hookPaint)
                        }
                    }
                }
            }
        }
    }

    private fun renderSystemDynamics(
        canvas: Canvas,
        dynamicMarks: List<ScoreDynamicMark>,
        hairpins: List<ScoreHairpin>,
        sysStartTick: Int,
        sysEndTick: Int,
        sysLeftContX: Float,
        sysRightContX: Float,
        tickToX: (Int) -> Float,
        laneCenterY: Float,
        ink: Int
    ) {
        val dynPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 9.8f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
            textAlign = Paint.Align.CENTER
        }
        val baselineY = laneCenterY + 3.0f
        data class TextSpan(val tick: Int, val leftX: Float, val rightX: Float)
        val drawnSpans = mutableListOf<TextSpan>()

        for (mark in dynamicMarks) {
            if (mark.tick !in sysStartTick until sysEndTick) continue
            val x = tickToX(mark.tick)
            val txt = mark.level.marking
            val halfW = dynPaint.measureText(txt) * 0.5f + 2.2f
            canvas.drawText(txt, x, baselineY, dynPaint)
            drawnSpans += TextSpan(mark.tick, x - halfW, x + halfW)
        }

        val halfMouth = 3.2f
        val hpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            style = Paint.Style.STROKE
            strokeWidth = 0.9f
            strokeCap = Paint.Cap.ROUND
        }
        for (hp in hairpins) {
            val h0 = hp.safeStartTick
            val h1 = hp.safeEndTick
            if (h1 <= sysStartTick || h0 >= sysEndTick) continue
            val contLeft = h0 < sysStartTick
            val contRight = h1 > sysEndTick
            var xStart = if (contLeft) sysLeftContX else tickToX(h0)
            var xEnd = if (contRight) sysRightContX else tickToX(h1)
            if (!contLeft) {
                drawnSpans.firstOrNull { abs(it.tick - h0) <= 15 }?.let {
                    xStart = max(xStart, it.rightX + 1.8f)
                }
            }
            if (!contRight) {
                drawnSpans.firstOrNull { abs(it.tick - h1) <= 15 }?.let {
                    xEnd = min(xEnd, it.leftX - 1.8f)
                }
            }
            if (xEnd <= xStart + 5f) continue

            val (leftOpen, rightOpen) = if (hp.type == HairpinType.CRESCENDO) {
                (if (contLeft) halfMouth * 0.38f else 0f) to (if (contRight) halfMouth * 0.78f else halfMouth)
            } else {
                (if (contLeft) halfMouth * 0.78f else halfMouth) to (if (contRight) halfMouth * 0.38f else 0f)
            }
            canvas.drawLine(xStart, laneCenterY - leftOpen, xEnd, laneCenterY - rightOpen, hpPaint)
            canvas.drawLine(xStart, laneCenterY + leftOpen, xEnd, laneCenterY + rightOpen, hpPaint)
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun resolveSystemTickX(
        tick: Int,
        sysStartTick: Int,
        sysEndTick: Int,
        ticksPerBar: Int,
        barGeoms: List<BarLayoutGeom>,
        sysRightX: Float
    ): Float {
        val clamped = tick.coerceIn(sysStartTick, sysEndTick)
        if (clamped >= sysEndTick) return sysRightX - 2f
        val startBar = barGeoms.first().barIndex
        val bOff = ((clamped / ticksPerBar) - startBar).coerceIn(0, barGeoms.lastIndex)
        val rem = clamped % ticksPerBar
        val bg = barGeoms[bOff]
        bg.tickX[rem]?.let { return it }
        // Interpolate linearly between surrounding columns when `rem` sits between visual items.
        val sortedTicks = bg.tickX.keys.sorted()
        if (sortedTicks.isEmpty()) {
            return bg.barLeftX + (rem.toFloat() / ticksPerBar.toFloat()) * (bg.barRightX - bg.barLeftX)
        }
        val prevT = sortedTicks.lastOrNull { it <= rem }
        val nextT = sortedTicks.firstOrNull { it > rem }
        val x0 = if (prevT != null) bg.tickX[prevT]!! else bg.barLeftX
        val t0 = prevT ?: 0
        val x1 = if (nextT != null) bg.tickX[nextT]!! else bg.barRightX
        val t1 = nextT ?: ticksPerBar
        val span = (t1 - t0).coerceAtLeast(1)
        return x0 + ((rem - t0).toFloat() / span.toFloat()) * (x1 - x0)
    }

    private fun drawAccidental(
        canvas: Canvas,
        sign: AccidentalSign,
        cx: Float,
        cy: Float,
        scale: Float,
        color: Int
    ) {
        when (sign) {
            AccidentalSign.SHARP -> StaffScoreEngraver.drawSharpSign(canvas, cx, cy, scale, color)
            AccidentalSign.FLAT -> StaffScoreEngraver.drawFlatSign(canvas, cx, cy, scale, color)
            AccidentalSign.NATURAL -> StaffScoreEngraver.drawNaturalSign(canvas, cx, cy, scale, color)
            AccidentalSign.NONE -> Unit
        }
    }

    private fun measureInlineTextWithAccidentals(text: String, paint: Paint, accScale: Float): Float {
        var total = 0f
        val sb = StringBuilder()
        fun flush() {
            if (sb.isNotEmpty()) {
                total += paint.measureText(sb.toString())
                sb.setLength(0)
            }
        }
        for (ch in text) {
            if (ch == '♯' || ch == '♭' || ch == '♮') {
                flush()
                total += accScale * 1.15f + 0.8f
            } else {
                sb.append(ch)
            }
        }
        flush()
        return total
    }

    private fun drawInlineTextWithAccidentals(
        canvas: Canvas,
        text: String,
        startX: Float,
        baselineY: Float,
        paint: Paint,
        accScale: Float
    ): Float {
        var cx = startX
        val sb = StringBuilder()
        fun flush() {
            if (sb.isNotEmpty()) {
                val seg = sb.toString()
                canvas.drawText(seg, cx, baselineY, paint)
                cx += paint.measureText(seg)
                sb.setLength(0)
            }
        }
        val glyphCy = baselineY - paint.textSize * 0.42f
        for (ch in text) {
            val sign = when (ch) {
                '♯' -> AccidentalSign.SHARP
                '♭' -> AccidentalSign.FLAT
                '♮' -> AccidentalSign.NATURAL
                else -> null
            }
            if (sign != null) {
                flush()
                val slotW = accScale * 1.15f + 0.8f
                drawAccidental(canvas, sign, cx + slotW * 0.48f, glyphCy, accScale, paint.color)
                cx += slotW
            } else {
                sb.append(ch)
            }
        }
        flush()
        return cx
    }
}
