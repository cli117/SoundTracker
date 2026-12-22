package com.soundtracker.app.arranger

import com.soundtracker.app.dsp.NativeMixClip
import java.io.File
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

const val MAX_ARRANGER_TRACKS = 10
const val MIN_CLIP_DURATION_MS = 300L
const val ARRANGER_SAMPLE_RATE = 44100
const val MIN_ARRANGER_GAIN_DB = -48f
const val MAX_ARRANGER_GAIN_DB = 24f
const val ARRANGER_GAIN_STEP_DB = 0.5f
const val MIN_ARRANGER_TOTAL_GAIN_DB = -96f
const val MAX_ARRANGER_TOTAL_GAIN_DB = 48f
const val DEFAULT_CLIP_FADE_MS = 2_000L
const val FADE_ADJUST_STEP_MS = 100L
const val MAX_FADE_SLIDER_MS = 10_000L
const val DEFAULT_ARRANGER_PROJECT_TITLE = "未命名多轨工程"

fun clampArrangerGainDb(gainDb: Float): Float =
    if (gainDb.isFinite()) gainDb.coerceIn(MIN_ARRANGER_GAIN_DB, MAX_ARRANGER_GAIN_DB) else 0f

fun snapArrangerGainDb(gainDb: Float): Float =
    (clampArrangerGainDb(gainDb) / ARRANGER_GAIN_STEP_DB).roundToInt() * ARRANGER_GAIN_STEP_DB

fun computeArrangerLinearGain(trackVolumeDb: Float, clipGainDb: Float): Float {
    val safeTrack = if (trackVolumeDb.isFinite()) trackVolumeDb else 0f
    val safeClip = if (clipGainDb.isFinite()) clipGainDb else 0f
    val totalDb = (safeTrack + safeClip).coerceIn(
        MIN_ARRANGER_TOTAL_GAIN_DB,
        MAX_ARRANGER_TOTAL_GAIN_DB
    )
    return 10.0.pow(totalDb / 20.0).toFloat()
}

/**
 * Ensures [fadeInMs] and [fadeOutMs] are non-negative and their sum never exceeds [durationMs].
 * Single-sided fades can span up to the full [durationMs] (e.g., a 3.0s fade-out on a 4.0s clip),
 * while overlapping fades are scaled down proportionally so both remain musical and bounded.
 */
fun normalizeClipFades(
    fadeInMs: Long,
    fadeOutMs: Long,
    durationMs: Long
): Pair<Long, Long> {
    val safeDur = durationMs.coerceAtLeast(0L)
    if (safeDur == 0L) return 0L to 0L
    val clampedIn = fadeInMs.coerceIn(0L, safeDur)
    val clampedOut = fadeOutMs.coerceIn(0L, safeDur)
    val total = clampedIn + clampedOut
    if (total <= safeDur) return clampedIn to clampedOut

    val scale = safeDur.toDouble() / total.toDouble()
    val scaledIn = (clampedIn * scale).roundToLong().coerceIn(0L, safeDur)
    val scaledOut = (safeDur - scaledIn).coerceIn(0L, clampedOut)
    return scaledIn to scaledOut
}

/**
 * Adjusts only fade-in or fade-out while preserving the opposite edge's fade duration.
 */
fun updateSingleClipFade(
    isFadeIn: Boolean,
    newFadeMs: Long,
    currentInMs: Long,
    currentOutMs: Long,
    durationMs: Long
): Pair<Long, Long> {
    val (normIn, normOut) = normalizeClipFades(currentInMs, currentOutMs, durationMs)
    val safeDur = durationMs.coerceAtLeast(0L)
    return if (isFadeIn) {
        val budget = (safeDur - normOut).coerceAtLeast(0L)
        newFadeMs.coerceIn(0L, budget) to normOut
    } else {
        val budget = (safeDur - normIn).coerceAtLeast(0L)
        normIn to newFadeMs.coerceIn(0L, budget)
    }
}

/**
 * Adjusts both fade-in and fade-out symmetrically to [newFadeMs], clamped to half the clip duration.
 */
fun updateSymmetricClipFades(
    newFadeMs: Long,
    durationMs: Long
): Pair<Long, Long> {
    val half = (durationMs.coerceAtLeast(0L)) / 2L
    val clamped = newFadeMs.coerceIn(0L, half)
    return clamped to clamped
}

/**
 * Enables fade-in (or fade-out) with [defaultFadeMs] when currently off, or turns it off when on.
 * If the opposite fade occupies almost the entire clip, gently yields space so enabling is never a no-op.
 */
fun toggleSingleClipFade(
    isFadeIn: Boolean,
    currentInMs: Long,
    currentOutMs: Long,
    durationMs: Long,
    defaultFadeMs: Long = DEFAULT_CLIP_FADE_MS
): Pair<Long, Long> {
    val (normIn, normOut) = normalizeClipFades(currentInMs, currentOutMs, durationMs)
    val safeDur = durationMs.coerceAtLeast(0L)
    val half = safeDur / 2L
    return if (isFadeIn) {
        if (normIn > 0L) {
            0L to normOut
        } else {
            val remaining = (safeDur - normOut).coerceAtLeast(0L)
            if (remaining >= FADE_ADJUST_STEP_MS) {
                minOf(defaultFadeMs, remaining) to normOut
            } else {
                val targetIn = minOf(defaultFadeMs, half).coerceAtLeast(minOf(FADE_ADJUST_STEP_MS, safeDur))
                val adjustedOut = (safeDur - targetIn).coerceAtLeast(0L)
                targetIn to adjustedOut
            }
        }
    } else {
        if (normOut > 0L) {
            normIn to 0L
        } else {
            val remaining = (safeDur - normIn).coerceAtLeast(0L)
            if (remaining >= FADE_ADJUST_STEP_MS) {
                normIn to minOf(defaultFadeMs, remaining)
            } else {
                val targetOut = minOf(defaultFadeMs, half).coerceAtLeast(minOf(FADE_ADJUST_STEP_MS, safeDur))
                val adjustedIn = (safeDur - targetOut).coerceAtLeast(0L)
                adjustedIn to targetOut
            }
        }
    }
}

/**
 * Enables both fade-in and fade-out together (using the active side's length or [defaultFadeMs]),
 * or turns both off if both are already enabled.
 */
fun toggleBothClipFades(
    currentInMs: Long,
    currentOutMs: Long,
    durationMs: Long,
    defaultFadeMs: Long = DEFAULT_CLIP_FADE_MS
): Pair<Long, Long> {
    val (normIn, normOut) = normalizeClipFades(currentInMs, currentOutMs, durationMs)
    if (normIn > 0L && normOut > 0L) return 0L to 0L
    val seed = when {
        normIn > 0L -> normIn
        normOut > 0L -> normOut
        else -> defaultFadeMs
    }
    return updateSymmetricClipFades(seed, durationMs)
}

/**
 * Smart slider upper bound: keeps fine thumb control in [0..10s] on long tracks while
 * automatically expanding if the user configures an even longer custom fade up to [availableMs].
 */
fun computeFadeSliderMaxMs(
    availableMs: Long,
    currentFadeMs: Long
): Long {
    val safeAvail = availableMs.coerceAtLeast(0L)
    if (safeAvail <= 0L) return FADE_ADJUST_STEP_MS
    val preferred = maxOf(minOf(safeAvail, MAX_FADE_SLIDER_MS), currentFadeMs.coerceIn(0L, safeAvail))
    return preferred.coerceAtLeast(minOf(safeAvail, FADE_ADJUST_STEP_MS))
}

/**
 * Steps a fade duration up or down to the next [stepMs] grid boundary within [0..maxMs].
 */
fun stepFadeDurationMs(
    currentMs: Long,
    increase: Boolean,
    maxMs: Long,
    stepMs: Long = FADE_ADJUST_STEP_MS
): Long {
    val safeMax = maxMs.coerceAtLeast(0L)
    val safeCur = currentMs.coerceIn(0L, safeMax)
    if (safeMax == 0L || stepMs <= 0L) return 0L
    return if (increase) {
        (((safeCur / stepMs) + 1L) * stepMs).coerceAtMost(safeMax)
    } else {
        if (safeCur <= 0L) 0L else (((safeCur - 1L) / stepMs) * stepMs).coerceAtLeast(0L)
    }
}

enum class AppWorkspaceMode {
    SINGLE_TRACK,
    MELODY_STUDIO,
    MULTI_TRACK_ARRANGER
}

data class ArrangerClip(
    val id: String = UUID.randomUUID().toString(),
    val sourceTrackId: String,
    val sourceTitle: String,
    val wavFile: File,
    val sourceDurationMs: Long,
    val timelineStartMs: Long,
    val sourceInMs: Long,
    val sourceOutMs: Long,
    val gainDb: Float = 0f,
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
    val colorIndex: Int = 0,
    val fullWaveformPeaks: List<Float> = emptyList()
) {
    val durationMs: Long
        get() = (sourceOutMs - sourceInMs).coerceAtLeast(MIN_CLIP_DURATION_MS)

    val timelineEndMs: Long
        get() = timelineStartMs + durationMs
}

data class ArrangerTrack(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val volumeDb: Float = 0f,
    val colorIndex: Int = 0,
    val clips: List<ArrangerClip> = emptyList()
)

data class ArrangerSnapshot(
    val tracks: List<ArrangerTrack>,
    val selectedTrackId: String,
    val selectedClipId: String?
)

data class ArrangerProjectSummary(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val trackCount: Int,
    val clipCount: Int,
    val totalDurationMs: Long
)

data class ArrangerUiState(
    val projectTitle: String = DEFAULT_ARRANGER_PROJECT_TITLE,
    val currentProjectId: String? = null,
    val lastAutoSavedAtMs: Long = 0L,
    val savedProjects: List<ArrangerProjectSummary> = emptyList(),
    val autoSaveDraftSummary: ArrangerProjectSummary? = null,
    val tracks: List<ArrangerTrack> = listOf(
        ArrangerTrack(name = "音轨 1", colorIndex = 0)
    ),
    val selectedTrackId: String = "",
    val selectedClipId: String? = null,
    val isPlaying: Boolean = false,
    val playheadMs: Long = 0L,
    val zoomDpPerSec: Float = 22f,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false
) {
    val effectiveSelectedTrackId: String
        get() = tracks.firstOrNull { it.id == selectedTrackId }?.id ?: tracks.first().id

    val selectedTrack: ArrangerTrack
        get() = tracks.firstOrNull { it.id == selectedTrackId } ?: tracks.first()

    val selectedClipWithTrack: Pair<ArrangerTrack, ArrangerClip>?
        get() {
            val cid = selectedClipId ?: return null
            for (t in tracks) {
                val c = t.clips.firstOrNull { it.id == cid }
                if (c != null) return t to c
            }
            return null
        }

    val totalClipCount: Int
        get() = tracks.sumOf { it.clips.size }

    val totalDurationMs: Long
        get() = tracks.asSequence()
            .flatMap { it.clips.asSequence() }
            .maxOfOrNull { it.timelineEndMs } ?: 0L

    fun buildNativeSchedule(sampleRate: Int = ARRANGER_SAMPLE_RATE): Pair<List<NativeMixClip>, Long> {
        val totalMs = totalDurationMs
        if (totalMs <= 0L) return emptyList<NativeMixClip>() to 0L

        val anySolo = tracks.any { it.solo }
        val totalFrames = ((totalMs / 1000.0) * sampleRate).roundToLong().coerceAtLeast(1L)
        val out = ArrayList<NativeMixClip>()

        for (track in tracks) {
            val audible = if (anySolo) track.solo else !track.muted
            if (!audible) continue

            for (clip in track.clips) {
                if (!clip.wavFile.exists()) continue
                val linGain = computeArrangerLinearGain(track.volumeDb, clip.gainDb)
                val startFrame = ((clip.timelineStartMs / 1000.0) * sampleRate).roundToLong().coerceAtLeast(0L)
                val durFrames = ((clip.durationMs / 1000.0) * sampleRate).roundToLong().coerceAtLeast(1L)
                val (normFadeInMs, normFadeOutMs) = normalizeClipFades(
                    fadeInMs = clip.fadeInMs,
                    fadeOutMs = clip.fadeOutMs,
                    durationMs = clip.durationMs
                )
                val fadeInFrames = ((normFadeInMs / 1000.0) * sampleRate).roundToLong()
                val fadeOutFrames = ((normFadeOutMs / 1000.0) * sampleRate).roundToLong()

                out.add(
                    NativeMixClip(
                        wavPath = clip.wavFile.absolutePath,
                        timelineStartFrame = startFrame,
                        durationFrames = durFrames,
                        sourceStartSec = clip.sourceInMs / 1000.0,
                        linearGain = linGain,
                        fadeInFrames = fadeInFrames,
                        fadeOutFrames = fadeOutFrames
                    )
                )
            }
        }
        return out to totalFrames
    }
}
