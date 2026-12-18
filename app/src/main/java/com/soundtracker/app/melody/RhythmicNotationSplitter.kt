package com.soundtracker.app.melody

import java.util.concurrent.ConcurrentHashMap

/**
 * Beat- and meter-aware rhythmic subdivision engine (`音值组合法` / metrical hierarchy splitting)
 * shared by both 5-line Staff engraving ([StaffScoreEngraver]) and Jianpu engraving ([JianpuNotationBuilder]).
 *
 * Replaces position-blind left-to-right greedy splitting (`[16, 12, 8, 6, 4, 3, 2, 1]`) so tied or
 * sustained notes and rests respect measure half-bar / compound-beat / beat boundaries (e.g. in `4/4`,
 * an eighth + half spanning steps `6..16` engraves as `♪ ⌒ 𝅗𝅥` `[2, 8]` rather than `𝅗𝅥 ⌒ ♪` `[8, 2]`,
 * and steps `4..14` engraves as `♩ ⌒ ♩.` `[4, 6]` across the Beat-3 half-bar boundary), while preserving
 * idiomatic single-note classical & modern pop syncopations (`♩ 𝅗𝅥 ♩`, `♪ ♩ ♪`, `♬ ♪ ♬`, `♪. ♪. ♪`, `♪ ♬ ♪ ♪.`).
 */
object RhythmicNotationSplitter {

    private val STANDARD_SLICE_STEPS = intArrayOf(16, 12, 8, 6, 4, 3, 2, 1)
    private val STANDARD_SLICE_SET = STANDARD_SLICE_STEPS.toHashSet()

    private val measureTreeCache = ConcurrentHashMap<Pair<Int, Int>, MetricalNode>()

    private sealed class MetricalNode(
        val start: Int,
        val end: Int
    ) {
        val span: Int get() = end - start

        class Leaf(start: Int) : MetricalNode(start, start + 1)

        /**
         * Simple binary subdivision (`span` = 2, 4, 8, or 16) split evenly at `mid = start + span / 2`.
         */
        class Binary(
            val left: MetricalNode,
            val right: MetricalNode
        ) : MetricalNode(left.start, right.end) {
            val mid: Int get() = left.end
        }

        /**
         * Ternary subdivision of three equal children (`3/4`, `3/8`, `6/8` compound beat, `9/8`, `3/2`, `6/16` beat).
         */
        class Ternary(
            val c0: MetricalNode,
            val c1: MetricalNode,
            val c2: MetricalNode
        ) : MetricalNode(c0.start, c2.end) {
            val unit: Int get() = c0.span
            val b1: Int get() = c0.end
            val b2: Int get() = c1.end
        }

        /**
         * Compound duple (`6/8` = 6+6, `6/16` = 3+3): full fill stays a single dotted value (`12` or `6`),
         * while any partial span crossing the middle always divides cleanly between the two compound beats.
         */
        class CompoundDuple(
            val left: MetricalNode,
            val right: MetricalNode
        ) : MetricalNode(left.start, right.end) {
            val mid: Int get() = left.end
        }

        /**
         * Compound quadruple (`12/8` = 12+12, `12/16` = 6+6): allows exact full fill if representable (`12`)
         * and centered compound-beat syncopation (`[6, 18)` in `12/8` -> `12`, `[3, 9)` in `12/16` -> `6`),
         * otherwise splits cleanly at the middle-of-bar boundary `mid`.
         */
        class CompoundQuad(
            val left: MetricalNode,
            val right: MetricalNode
        ) : MetricalNode(left.start, right.end) {
            val mid: Int get() = left.end
        }

        /**
         * Asymmetric or multi-group measure (`5/4` = 3+2, `5/8` = 3+2, `7/8` = 3+4, `6/4` = 3+3, `4/2` = 2+2, custom N/D):
         * always divides across top-level group boundaries.
         */
        class Group(
            val children: List<MetricalNode>
        ) : MetricalNode(children.first().start, children.last().end)
    }

    /**
     * Decomposes a single-measure note span `[startStepInBar, startStepInBar + durSteps)` (in 1/16th steps)
     * into rhythmically valid standard note durations (`{16, 12, 8, 6, 4, 3, 2, 1}`) under [timeSignature].
     */
    fun decomposeNoteSteps(
        startStepInBar: Int,
        durSteps: Int,
        timeSignature: TimeSignature
    ): List<Int> {
        val safeDur = durSteps.coerceAtLeast(1)
        val stepsPerBar = timeSignature.stepsPerBar.coerceAtLeast(1)
        if (startStepInBar < 0 || startStepInBar + safeDur > stepsPerBar) {
            return greedyDecomposeFallback(safeDur)
        }
        val tree = getMeasureTree(timeSignature)
        val out = ArrayList<Int>(4)
        decomposeNoteInNode(tree, startStepInBar, startStepInBar + safeDur, out)
        return out
    }

    /**
     * Decomposes a single-measure rest span `[startStepInBar, startStepInBar + durSteps)` (in 1/16th steps)
     * into beat-aligned standard rest durations under [timeSignature].
     *
     * Rests never syncopate across beats (`[4, 12)` in `4/4` -> `[4, 4]`, `[2, 6)` -> `[2, 2]`, `[1, 4)` -> `[1, 2]`).
     * When [allowOnBeatDotted] is `true` (explicit user-entered rests), on-beat dotted rests (`0..12`, `0..6`, `0..3`)
     * are preserved; when `false` (automatic gap-fill rests), simple-meter gaps prefer clean undotted beat rests
     * (`[0, 6)` -> `[4, 2]`), while compound beats (`6/8` `[0, 6)`) still emit dotted-quarter rests (`[6]`).
     */
    fun decomposeRestSteps(
        startStepInBar: Int,
        durSteps: Int,
        timeSignature: TimeSignature,
        allowOnBeatDotted: Boolean = false
    ): List<Int> {
        val safeDur = durSteps.coerceAtLeast(1)
        val stepsPerBar = timeSignature.stepsPerBar.coerceAtLeast(1)
        if (startStepInBar < 0 || startStepInBar + safeDur > stepsPerBar) {
            return greedyDecomposeFallback(safeDur)
        }
        val tree = getMeasureTree(timeSignature)
        val out = ArrayList<Int>(4)
        decomposeRestInNode(tree, startStepInBar, startStepInBar + safeDur, allowOnBeatDotted, out)
        return out
    }

    private fun greedyDecomposeFallback(totalSteps: Int): List<Int> {
        val out = ArrayList<Int>(4)
        var rem = totalSteps.coerceAtLeast(1)
        while (rem > 0) {
            val pick = STANDARD_SLICE_STEPS.firstOrNull { it <= rem } ?: 1
            out += pick
            rem -= pick
        }
        return out
    }

    private fun decomposeNoteInNode(
        node: MetricalNode,
        s: Int,
        e: Int,
        out: MutableList<Int>
    ) {
        if (e <= s) return
        val len = e - s
        when (node) {
            is MetricalNode.Leaf -> {
                out += 1
            }

            is MetricalNode.Binary -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeNoteInNode(node.left, s, e, out)
                    return
                }
                if (s >= mid) {
                    decomposeNoteInNode(node.right, s, e, out)
                    return
                }

                val span = node.span
                val relS = s - node.start
                val relE = e - node.start

                // 1. Standard dotted value starting at nodeStart (`0..12` in 16, `0..6` in 8, `0..3` in 4)
                if (relS == 0 && relE == (span * 3) / 4 && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                // 2. Full 4/4-size node `[0, 13..15)`: dotted half (`0..12`) + Beat-4 tail (`12..e`)
                if (span == 16 && relS == 0 && relE > 12) {
                    out += 12
                    decomposeNoteInNode(node.right, node.start + 12, e, out)
                    return
                }
                // 3. Classic symmetric syncopation centered on `mid`:
                //    span=16 -> `4..12` (♩ 𝅗𝅥 ♩), span=8 -> `2..6` (♪ ♩ ♪), span=4 -> `1..3` (♬ ♪ ♬)
                if (relS == span / 4 && relE == (span * 3) / 4 && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                // 4. Inside a single quarter beat (`span == 4`): inverse dotted rhythm `1..4` (`♬ ♪.`)
                if (span == 4 && relS == 1 && relE == 4) {
                    out += 3
                    return
                }
                // 5. Inside a single half-bar (`span == 8`, never across the Beat-3 half-bar line):
                //    idiomatic modern pop `3+3+2` (`3..6`: `♪. ♪. ♪`) and `2+1+2+3` (`3..5`: `♪ ♬ ♪ ♪.`)
                if (span == 8 && relS == 3 && (relE == 6 || relE == 5)) {
                    out += len
                    return
                }

                // General rule: divide cleanly at `mid`
                decomposeNoteInNode(node.left, s, mid, out)
                decomposeNoteInNode(node.right, mid, e, out)
            }

            is MetricalNode.Ternary -> {
                val u = node.unit
                val b0 = node.start
                val b1 = node.b1
                val b2 = node.b2
                val b3 = node.end

                // Exact full fill (`12` in 3/4, `6` in 6/8 beat, `3` in 6/16 beat)
                if (s == b0 && e == b3) {
                    if (len in STANDARD_SLICE_SET) {
                        out += len
                    } else if (2 * u in STANDARD_SLICE_SET) {
                        // e.g. 9/8 (`18` -> `12 + 6`) or 3/2 (`24` -> `16 + 8`)
                        out += 2 * u
                        decomposeNoteInNode(node.c2, b2, b3, out)
                    } else {
                        decomposeNoteInNode(node.c0, b0, b1, out)
                        decomposeNoteInNode(node.c1, b1, b2, out)
                        decomposeNoteInNode(node.c2, b2, b3, out)
                    }
                    return
                }

                // Contained in a single child
                if (e <= b1) {
                    decomposeNoteInNode(node.c0, s, e, out)
                    return
                }
                if (s >= b1 && e <= b2) {
                    decomposeNoteInNode(node.c1, s, e, out)
                    return
                }
                if (s >= b2) {
                    decomposeNoteInNode(node.c2, s, e, out)
                    return
                }

                val twoU = 2 * u
                val twoUValid = twoU in STANDARD_SLICE_SET

                // Exact two-child spans (`[b0, b2)` or `[b1, b3)`):
                // 3/4 `𝅗𝅥 ♩` & `♩ 𝅗𝅥`, 6/8 `♩ ♪` & `♪ ♩`, 9/8 `𝅗𝅥. ♩.` & `♩. 𝅗𝅥.`, 3/2 `𝅝 𝅗𝅥` & `𝅗𝅥 𝅝`
                if (twoUValid && ((s == b0 && e == b2) || (s == b1 && e == b3))) {
                    out += twoU
                    return
                }

                // Dotted single-beat spans (`3/4`: `0..6` or `4..10`; `6/8`: `0..3` or `2..5`; `3/2`: `0..12` or `8..20`)
                val dottedU = if (u % 2 == 0) (3 * u) / 2 else -1
                val dottedUValid = dottedU in STANDARD_SLICE_SET
                if (dottedUValid && ((s == b0 && e == b0 + dottedU) || (s == b1 && e == b1 + dottedU))) {
                    out += dottedU
                    return
                }
                // Compound-beat duple hemiola (`6/8` `♪. ♪.` -> `3..6` inside `0..6`)
                if (u == 2 && s == b0 + 3 && e == b3) {
                    out += 3
                    return
                }

                // Symmetric quarter-note syncopations in `3/4` (`2..6` and `6..10`)
                if (u == 4 && ((s == b0 + 2 && e == b1 + 2) || (s == b1 + 2 && e == b2 + 2))) {
                    out += 4
                    return
                }

                // `[b0, b2)` + tail in `c2` (e.g. 3/4 `0..10` -> `8 + 2`, 6/8 beat `0..5` -> `4 + 1`, 9/8 `0..14` -> `12 + 2`)
                if (twoUValid && s == b0 && e > b2) {
                    out += twoU
                    decomposeNoteInNode(node.c2, b2, e, out)
                    return
                }
                // head in `c0` + `[b1, b3)` (e.g. 3/4 `2..12` -> `2 + 8`, 6/8 beat `1..6` -> `1 + 4`, 9/8 `4..18` -> `2 + 12`)
                if (twoUValid && s < b1 && e == b3) {
                    decomposeNoteInNode(node.c0, s, b1, out)
                    out += twoU
                    return
                }

                // General split across interior child boundaries `b1` and/or `b2`
                if (s < b1 && e > b2) {
                    decomposeNoteInNode(node.c0, s, b1, out)
                    // Preserve valid Beat-2 dotted note (`3/4` `2..10` -> `2 + 6`) when `[b1, e)` matches exactly
                    if (dottedUValid && e == b1 + dottedU) {
                        out += dottedU
                    } else {
                        decomposeNoteInNode(node.c1, b1, b2, out)
                        decomposeNoteInNode(node.c2, b2, e, out)
                    }
                } else if (s < b1) {
                    // Crosses only `b1`
                    decomposeNoteInNode(node.c0, s, b1, out)
                    decomposeNoteInNode(node.c1, b1, e, out)
                } else {
                    // Crosses only `b2`
                    decomposeNoteInNode(node.c1, s, b2, out)
                    decomposeNoteInNode(node.c2, b2, e, out)
                }
            }

            is MetricalNode.CompoundDuple -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeNoteInNode(node.left, s, e, out)
                } else if (s >= mid) {
                    decomposeNoteInNode(node.right, s, e, out)
                } else {
                    decomposeNoteInNode(node.left, s, mid, out)
                    decomposeNoteInNode(node.right, mid, e, out)
                }
            }

            is MetricalNode.CompoundQuad -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeNoteInNode(node.left, s, e, out)
                    return
                }
                if (s >= mid) {
                    decomposeNoteInNode(node.right, s, e, out)
                    return
                }
                // Centered compound-beat syncopation (`6..18` in `12/8` -> `12`, `3..9` in `12/16` -> `6`)
                val quarterSpan = node.span / 4
                if (s == node.start + quarterSpan && e == node.end - quarterSpan && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                decomposeNoteInNode(node.left, s, mid, out)
                decomposeNoteInNode(node.right, mid, e, out)
            }

            is MetricalNode.Group -> {
                for (child in node.children) {
                    val cs = maxOf(s, child.start)
                    val ce = minOf(e, child.end)
                    if (ce > cs) {
                        decomposeNoteInNode(child, cs, ce, out)
                    }
                }
            }
        }
    }

    private fun decomposeRestInNode(
        node: MetricalNode,
        s: Int,
        e: Int,
        allowOnBeatDotted: Boolean,
        out: MutableList<Int>
    ) {
        if (e <= s) return
        val len = e - s
        when (node) {
            is MetricalNode.Leaf -> {
                out += 1
            }

            is MetricalNode.Binary -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeRestInNode(node.left, s, e, allowOnBeatDotted, out)
                    return
                }
                if (s >= mid) {
                    decomposeRestInNode(node.right, s, e, allowOnBeatDotted, out)
                    return
                }
                // Explicit user-entered on-beat dotted rests (`0..12`, `0..6`, `0..3`)
                val span = node.span
                if (allowOnBeatDotted && s == node.start && e == node.start + (span * 3) / 4 && len in STANDARD_SLICE_SET) {
                    out += len
                    return
                }
                // Rests never syncopate across `mid`
                decomposeRestInNode(node.left, s, mid, allowOnBeatDotted, out)
                decomposeRestInNode(node.right, mid, e, allowOnBeatDotted, out)
            }

            is MetricalNode.Ternary -> {
                val u = node.unit
                val b0 = node.start
                val b1 = node.b1
                val b2 = node.b2
                val b3 = node.end

                // Compound beat full rest (`6/8` `[0, 6)` -> dotted quarter rest `6`, `6/16` `[0, 3)` -> `3`)
                // or explicit full-bar `3/4` dotted-half rest `[0, 12)`
                if (s == b0 && e == b3 && len in STANDARD_SLICE_SET && (u <= 2 || allowOnBeatDotted)) {
                    out += len
                    return
                }
                if (e <= b1) {
                    decomposeRestInNode(node.c0, s, e, allowOnBeatDotted, out)
                    return
                }
                if (s >= b1 && e <= b2) {
                    decomposeRestInNode(node.c1, s, e, allowOnBeatDotted, out)
                    return
                }
                if (s >= b2) {
                    decomposeRestInNode(node.c2, s, e, allowOnBeatDotted, out)
                    return
                }
                // In compound beats (`6/8` `[0, 4)`), beats 1–2 rest is a single quarter rest (`4`);
                // beats 2–3 (`[2, 6)`) always split into `[2, 2]`. In `3/4`, `[0, 8)` splits into `[4, 4]`.
                if (u <= 2 && s == b0 && e == b2 && (2 * u) in STANDARD_SLICE_SET) {
                    out += 2 * u
                    return
                }
                // Split cleanly across child boundaries
                for (child in listOf(node.c0, node.c1, node.c2)) {
                    val cs = maxOf(s, child.start)
                    val ce = minOf(e, child.end)
                    if (ce > cs) {
                        decomposeRestInNode(child, cs, ce, allowOnBeatDotted, out)
                    }
                }
            }

            is MetricalNode.CompoundDuple -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET && allowOnBeatDotted) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeRestInNode(node.left, s, e, allowOnBeatDotted, out)
                } else if (s >= mid) {
                    decomposeRestInNode(node.right, s, e, allowOnBeatDotted, out)
                } else {
                    decomposeRestInNode(node.left, s, mid, allowOnBeatDotted, out)
                    decomposeRestInNode(node.right, mid, e, allowOnBeatDotted, out)
                }
            }

            is MetricalNode.CompoundQuad -> {
                if (s == node.start && e == node.end && len in STANDARD_SLICE_SET && allowOnBeatDotted) {
                    out += len
                    return
                }
                val mid = node.mid
                if (e <= mid) {
                    decomposeRestInNode(node.left, s, e, allowOnBeatDotted, out)
                } else if (s >= mid) {
                    decomposeRestInNode(node.right, s, e, allowOnBeatDotted, out)
                } else {
                    decomposeRestInNode(node.left, s, mid, allowOnBeatDotted, out)
                    decomposeRestInNode(node.right, mid, e, allowOnBeatDotted, out)
                }
            }

            is MetricalNode.Group -> {
                for (child in node.children) {
                    val cs = maxOf(s, child.start)
                    val ce = minOf(e, child.end)
                    if (ce > cs) {
                        decomposeRestInNode(child, cs, ce, allowOnBeatDotted, out)
                    }
                }
            }
        }
    }

    private fun getMeasureTree(timeSignature: TimeSignature): MetricalNode {
        val key = timeSignature.safeNumerator to timeSignature.safeDenominator
        return measureTreeCache.getOrPut(key) {
            buildMeasureTree(key.first, key.second)
        }
    }

    private fun buildBinary(start: Int, span: Int): MetricalNode {
        if (span <= 1) return MetricalNode.Leaf(start)
        val half = span / 2
        return MetricalNode.Binary(
            left = buildBinary(start, half),
            right = buildBinary(start + half, half)
        )
    }

    private fun buildTernary(start: Int, childBuilder: (Int) -> MetricalNode, unit: Int): MetricalNode =
        MetricalNode.Ternary(
            c0 = childBuilder(start),
            c1 = childBuilder(start + unit),
            c2 = childBuilder(start + 2 * unit)
        )

    private fun buildCompoundEighthBeat(start: Int): MetricalNode =
        buildTernary(start, { s -> buildBinary(s, 2) }, unit = 2)

    private fun buildCompoundSixteenthBeat(start: Int): MetricalNode =
        buildTernary(start, { s -> MetricalNode.Leaf(s) }, unit = 1)

    private fun buildMeasureTree(num: Int, den: Int): MetricalNode = when (den) {
        2 -> when (num) {
            1 -> buildBinary(0, 8)
            2 -> buildBinary(0, 16)
            3 -> buildTernary(0, { s -> buildBinary(s, 8) }, unit = 8)
            4 -> MetricalNode.Group(listOf(buildBinary(0, 16), buildBinary(16, 16)))
            else -> buildSimpleGroupedTree(num, unitSteps = 8, preferFourGroup = false)
        }

        4 -> when (num) {
            1 -> buildBinary(0, 4)
            2 -> buildBinary(0, 8)
            3 -> buildTernary(0, { s -> buildBinary(s, 4) }, unit = 4)
            4 -> buildBinary(0, 16)
            5 -> MetricalNode.Group(
                listOf(
                    buildTernary(0, { s -> buildBinary(s, 4) }, unit = 4),
                    buildBinary(12, 8)
                )
            )
            6 -> MetricalNode.Group(
                listOf(
                    buildTernary(0, { s -> buildBinary(s, 4) }, unit = 4),
                    buildTernary(12, { s -> buildBinary(s, 4) }, unit = 4)
                )
            )
            7 -> MetricalNode.Group(
                listOf(
                    buildBinary(0, 16),
                    buildTernary(16, { s -> buildBinary(s, 4) }, unit = 4)
                )
            )
            else -> buildSimpleGroupedTree(num, unitSteps = 4, preferFourGroup = true)
        }

        8 -> when (num) {
            1 -> buildBinary(0, 2)
            2 -> buildBinary(0, 4)
            3 -> buildCompoundEighthBeat(0)
            4 -> buildBinary(0, 8)
            5 -> MetricalNode.Group(listOf(buildCompoundEighthBeat(0), buildBinary(6, 4)))
            6 -> MetricalNode.CompoundDuple(buildCompoundEighthBeat(0), buildCompoundEighthBeat(6))
            7 -> MetricalNode.Group(listOf(buildCompoundEighthBeat(0), buildBinary(6, 8)))
            9 -> buildTernary(0, { s -> buildCompoundEighthBeat(s) }, unit = 6)
            12 -> MetricalNode.CompoundQuad(
                MetricalNode.CompoundDuple(buildCompoundEighthBeat(0), buildCompoundEighthBeat(6)),
                MetricalNode.CompoundDuple(buildCompoundEighthBeat(12), buildCompoundEighthBeat(18))
            )
            else -> buildEighthGroupedTree(num)
        }

        16 -> when (num) {
            1 -> MetricalNode.Leaf(0)
            2 -> buildBinary(0, 2)
            3 -> buildCompoundSixteenthBeat(0)
            4 -> buildBinary(0, 4)
            6 -> MetricalNode.CompoundDuple(buildCompoundSixteenthBeat(0), buildCompoundSixteenthBeat(3))
            9 -> buildTernary(0, { s -> buildCompoundSixteenthBeat(s) }, unit = 3)
            12 -> MetricalNode.CompoundQuad(
                MetricalNode.CompoundDuple(buildCompoundSixteenthBeat(0), buildCompoundSixteenthBeat(3)),
                MetricalNode.CompoundDuple(buildCompoundSixteenthBeat(6), buildCompoundSixteenthBeat(9))
            )
            else -> buildSixteenthGroupedTree(num)
        }

        else -> buildSimpleGroupedTree(num, unitSteps = 4, preferFourGroup = true)
    }

    private fun buildSimpleGroupedTree(
        num: Int,
        unitSteps: Int,
        preferFourGroup: Boolean
    ): MetricalNode {
        val children = ArrayList<MetricalNode>()
        var rem = num
        var pos = 0
        if (rem % 3 == 0 && rem >= 6) {
            while (rem >= 3) {
                children += buildTernary(pos, { s -> buildBinary(s, unitSteps) }, unit = unitSteps)
                pos += 3 * unitSteps
                rem -= 3
            }
        } else {
            val maxGroup = if (preferFourGroup && unitSteps * 4 <= 16) 4 else 2
            while (rem > 0) {
                when {
                    rem == 5 -> {
                        children += buildTernary(pos, { s -> buildBinary(s, unitSteps) }, unit = unitSteps)
                        pos += 3 * unitSteps
                        children += buildBinary(pos, 2 * unitSteps)
                        pos += 2 * unitSteps
                        rem = 0
                    }
                    rem >= maxGroup && (rem - maxGroup != 1 || maxGroup == 2) -> {
                        children += buildBinary(pos, maxGroup * unitSteps)
                        pos += maxGroup * unitSteps
                        rem -= maxGroup
                    }
                    rem == 3 -> {
                        children += buildTernary(pos, { s -> buildBinary(s, unitSteps) }, unit = unitSteps)
                        pos += 3 * unitSteps
                        rem = 0
                    }
                    rem >= 2 -> {
                        children += buildBinary(pos, 2 * unitSteps)
                        pos += 2 * unitSteps
                        rem -= 2
                    }
                    else -> {
                        children += buildBinary(pos, unitSteps)
                        pos += unitSteps
                        rem -= 1
                    }
                }
            }
        }
        return if (children.size == 1) children.first() else MetricalNode.Group(children)
    }

    private fun buildEighthGroupedTree(num: Int): MetricalNode {
        val children = ArrayList<MetricalNode>()
        var rem = num
        var pos = 0
        if (rem % 3 == 0) {
            while (rem >= 3) {
                children += buildCompoundEighthBeat(pos)
                pos += 6
                rem -= 3
            }
        } else {
            if (rem % 2 == 1 && rem >= 3) {
                children += buildCompoundEighthBeat(pos)
                pos += 6
                rem -= 3
            }
            while (rem >= 4) {
                children += buildBinary(pos, 8)
                pos += 8
                rem -= 4
            }
            while (rem >= 2) {
                children += buildBinary(pos, 4)
                pos += 4
                rem -= 2
            }
            if (rem == 1) {
                children += buildBinary(pos, 2)
            }
        }
        return if (children.size == 1) children.first() else MetricalNode.Group(children)
    }

    private fun buildSixteenthGroupedTree(num: Int): MetricalNode {
        val children = ArrayList<MetricalNode>()
        var rem = num
        var pos = 0
        if (rem >= 6 && rem % 3 == 0) {
            while (rem >= 3) {
                children += buildCompoundSixteenthBeat(pos)
                pos += 3
                rem -= 3
            }
        } else {
            while (rem >= 4) {
                children += buildBinary(pos, 4)
                pos += 4
                rem -= 4
            }
            while (rem >= 2) {
                children += buildBinary(pos, 2)
                pos += 2
                rem -= 2
            }
            if (rem == 1) {
                children += MetricalNode.Leaf(pos)
            }
        }
        return if (children.size == 1) children.first() else MetricalNode.Group(children)
    }
}
