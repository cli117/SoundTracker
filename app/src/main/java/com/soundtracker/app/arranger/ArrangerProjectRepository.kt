package com.soundtracker.app.arranger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Crash-safe multi-project local persistence & real-time auto-save repository for the
 * Multi-Track DAW Arranger workspace (`filesDir/arranger_projects/`).
 *
 * Mirrors [com.soundtracker.app.melody.MelodyProjectRepository]:
 * - Writes atomically (`tmp` + `fsync` + `rename`) so process kills, updates, and cold restarts
 *   never corrupt or lose project progress.
 * - Automatically promotes any meaningful arrangement into a durable `proj_<id>.starranger.json`
 *   file AND mirrors the active session into `autosave_latest.starranger.json`.
 * - Supports multiple parallel multi-track projects (Save / Save-As Copy / Load / Rename / Delete / New Blank).
 */
object ArrangerProjectRepository {

    const val SCHEMA_VERSION = 1
    const val PROJECT_FILE_EXT = ".starranger.json"
    private const val DIR_NAME = "arranger_projects"
    private const val AUTOSAVE_FILE_NAME = "autosave_latest.starranger.json"
    const val AUTOSAVE_PROJECT_ID = "__autosave_draft__"

    private val ioLock = Any()

    data class LoadedArrangerProject(
        val projectId: String?,
        val savedAtMs: Long,
        val state: ArrangerUiState
    )

    data class AutoPersistOutcome(
        val projectId: String?,
        val savedAtMs: Long,
        val savedProjects: List<ArrangerProjectSummary>,
        val autoDraftSummary: ArrangerProjectSummary?
    )

    private fun projectsDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun projectFileForId(dir: File, projectId: String): File {
        val safeId = projectId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(dir, "proj_${safeId}$PROJECT_FILE_EXT")
    }

    private fun autoSaveFile(dir: File): File =
        File(dir, AUTOSAVE_FILE_NAME)

    fun sanitizeDisplayTitle(rawTitle: String?): String {
        val t = rawTitle?.replace('\n', ' ')?.trim().orEmpty()
        return if (t.isEmpty()) DEFAULT_ARRANGER_PROJECT_TITLE else t.take(64)
    }

    fun hasMeaningfulState(state: ArrangerUiState): Boolean {
        if (state.totalClipCount > 0) return true
        if (state.tracks.size > 1) return true
        val trimmedTitle = state.projectTitle.trim()
        if (trimmedTitle.isNotEmpty() && trimmedTitle != DEFAULT_ARRANGER_PROJECT_TITLE) return true
        val only = state.tracks.firstOrNull() ?: return false
        return only.muted ||
            only.solo ||
            abs(only.volumeDb) > 0.05f ||
            only.name != "音轨 1"
    }

    /**
     * Content fingerprint for debounced real-time auto-save during editing.
     * Deliberately excludes transient playback flags and saved-list metadata
     * (`isPlaying`, `playheadMs`, `canUndo`, `canRedo`, `lastAutoSavedAtMs`, `savedProjects`, `autoSaveDraftSummary`)
     * so 40fps playback ticks and auto-save list refreshes never trigger recursive disk I/O.
     */
    fun computeContentFingerprint(state: ArrangerUiState): Int {
        var h = 17
        h = 31 * h + sanitizeDisplayTitle(state.projectTitle).hashCode()
        h = 31 * h + (state.currentProjectId?.hashCode() ?: 0)
        h = 31 * h + state.selectedTrackId.hashCode()
        h = 31 * h + (state.selectedClipId?.hashCode() ?: 0)
        h = 31 * h + (state.zoomDpPerSec * 10f).roundToInt()
        h = 31 * h + state.tracks.size
        for (t in state.tracks) {
            h = 31 * h + t.id.hashCode()
            h = 31 * h + t.name.hashCode()
            h = 31 * h + if (t.muted) 1 else 0
            h = 31 * h + if (t.solo) 1 else 0
            h = 31 * h + (t.volumeDb * 10f).roundToInt()
            h = 31 * h + t.colorIndex
            h = 31 * h + t.clips.size
            for (c in t.clips) {
                h = 31 * h + c.id.hashCode()
                h = 31 * h + c.sourceTrackId.hashCode()
                h = 31 * h + c.sourceTitle.hashCode()
                h = 31 * h + c.wavFile.absolutePath.hashCode()
                h = 31 * h + c.sourceDurationMs.hashCode()
                h = 31 * h + c.timelineStartMs.hashCode()
                h = 31 * h + c.sourceInMs.hashCode()
                h = 31 * h + c.sourceOutMs.hashCode()
                h = 31 * h + (c.gainDb * 10f).roundToInt()
                h = 31 * h + c.fadeInMs.hashCode()
                h = 31 * h + c.fadeOutMs.hashCode()
                h = 31 * h + c.colorIndex
                h = 31 * h + c.fullWaveformPeaks.size
            }
        }
        return h
    }

    /**
     * Full session fingerprint including playhead position (100ms granularity),
     * checked on pause/background/workspace-switch so the exact timeline position is preserved.
     */
    fun computeSessionFingerprint(state: ArrangerUiState): Int {
        var h = computeContentFingerprint(state)
        h = 31 * h + (state.playheadMs / 100L).hashCode()
        return h
    }

    fun serializeToJson(
        state: ArrangerUiState,
        projectId: String? = state.currentProjectId,
        savedAtMs: Long = System.currentTimeMillis()
    ): String {
        val cleanTitle = sanitizeDisplayTitle(state.projectTitle)
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("projectId", projectId ?: "")
            put("projectTitle", cleanTitle)
            put("savedAtMs", savedAtMs)
            put(
                "selectedTrackId",
                state.tracks.firstOrNull { it.id == state.selectedTrackId }?.id
                    ?: state.tracks.firstOrNull()?.id.orEmpty()
            )
            put("selectedClipId", state.selectedClipId ?: "")
            put("playheadMs", state.playheadMs.coerceAtLeast(0L))
            put("zoomDpPerSec", state.zoomDpPerSec.coerceIn(6f, 120f).toDouble())

            val tracksArr = JSONArray()
            for (track in state.tracks) {
                val tObj = JSONObject().apply {
                    put("id", track.id)
                    put("name", track.name)
                    put("muted", track.muted)
                    put("solo", track.solo)
                    put("volumeDb", track.volumeDb.toDouble())
                    put("colorIndex", track.colorIndex)

                    val clipsArr = JSONArray()
                    for (clip in track.clips) {
                        val (normIn, normOut) = normalizeClipFades(
                            clip.fadeInMs,
                            clip.fadeOutMs,
                            clip.durationMs
                        )
                        val safeIn = clip.sourceInMs.coerceAtLeast(0L)
                        val safeOut = clip.sourceOutMs.coerceAtLeast(safeIn + MIN_CLIP_DURATION_MS)
                        val safeSrcDur = maxOf(clip.sourceDurationMs, safeOut, MIN_CLIP_DURATION_MS)
                        val cObj = JSONObject().apply {
                            put("id", clip.id)
                            put("sourceTrackId", clip.sourceTrackId)
                            put("sourceTitle", clip.sourceTitle)
                            put("wavPath", clip.wavFile.absolutePath)
                            put("sourceDurationMs", safeSrcDur)
                            put("timelineStartMs", clip.timelineStartMs.coerceAtLeast(0L))
                            put("sourceInMs", safeIn)
                            put("sourceOutMs", safeOut)
                            put("gainDb", clip.gainDb.toDouble())
                            put("fadeInMs", normIn)
                            put("fadeOutMs", normOut)
                            put("colorIndex", clip.colorIndex)

                            if (clip.fullWaveformPeaks.isNotEmpty()) {
                                val peaksArr = JSONArray()
                                for (p in clip.fullWaveformPeaks) {
                                    peaksArr.put((p.coerceIn(0f, 1f) * 1000f).roundToInt() / 1000.0)
                                }
                                put("waveformPeaks", peaksArr)
                            }
                        }
                        clipsArr.put(cObj)
                    }
                    put("clips", clipsArr)
                }
                tracksArr.put(tObj)
            }
            put("tracks", tracksArr)
        }
        return root.toString()
    }

    fun deserializeProjectFromJson(rawJson: String): LoadedArrangerProject? {
        return runCatching {
            val root = JSONObject(rawJson)
            val tracksArr = root.optJSONArray("tracks") ?: return null
            val restoredTracks = mutableListOf<ArrangerTrack>()

            for (i in 0 until tracksArr.length().coerceAtMost(MAX_ARRANGER_TRACKS)) {
                val tObj = tracksArr.optJSONObject(i) ?: continue
                val tId = tObj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val tName = tObj.optString("name", "音轨 ${i + 1}").ifBlank { "音轨 ${i + 1}" }
                val muted = tObj.optBoolean("muted", false)
                val solo = tObj.optBoolean("solo", false)
                val volumeDb = clampArrangerGainDb(tObj.optDouble("volumeDb", 0.0).toFloat())
                val colorIndex = tObj.optInt("colorIndex", i % 6).coerceAtLeast(0)

                val clipsArr = tObj.optJSONArray("clips")
                val restoredClips = mutableListOf<ArrangerClip>()
                if (clipsArr != null) {
                    for (k in 0 until clipsArr.length()) {
                        val cObj = clipsArr.optJSONObject(k) ?: continue
                        val cId = cObj.optString("id").takeIf { it.isNotBlank() } ?: continue
                        val sourceTrackId = cObj.optString("sourceTrackId")
                        val sourceTitle = cObj.optString("sourceTitle", "音频片段").ifBlank { "音频片段" }
                        val wavPath = cObj.optString("wavPath")
                        val srcDur = cObj.optLong("sourceDurationMs", MIN_CLIP_DURATION_MS)
                            .coerceAtLeast(MIN_CLIP_DURATION_MS)
                        val timelineStart = cObj.optLong("timelineStartMs", 0L).coerceAtLeast(0L)
                        val srcIn = cObj.optLong("sourceInMs", 0L)
                            .coerceIn(0L, (srcDur - MIN_CLIP_DURATION_MS).coerceAtLeast(0L))
                        val srcOut = cObj.optLong("sourceOutMs", srcDur)
                            .coerceIn(srcIn + MIN_CLIP_DURATION_MS, srcDur)
                        val clipDur = (srcOut - srcIn).coerceAtLeast(MIN_CLIP_DURATION_MS)
                        val gainDb = clampArrangerGainDb(cObj.optDouble("gainDb", 0.0).toFloat())
                        val (fadeInMs, fadeOutMs) = normalizeClipFades(
                            fadeInMs = cObj.optLong("fadeInMs", 0L),
                            fadeOutMs = cObj.optLong("fadeOutMs", 0L),
                            durationMs = clipDur
                        )
                        val clipColor = cObj.optInt("colorIndex", colorIndex).coerceAtLeast(0)

                        val peaks = mutableListOf<Float>()
                        val peaksArr = cObj.optJSONArray("waveformPeaks")
                        if (peaksArr != null) {
                            for (pIdx in 0 until peaksArr.length()) {
                                peaks.add(peaksArr.optDouble(pIdx, 0.2).toFloat().coerceIn(0f, 1f))
                            }
                        }

                        restoredClips.add(
                            ArrangerClip(
                                id = cId,
                                sourceTrackId = sourceTrackId,
                                sourceTitle = sourceTitle,
                                wavFile = File(wavPath),
                                sourceDurationMs = srcDur,
                                timelineStartMs = timelineStart,
                                sourceInMs = srcIn,
                                sourceOutMs = srcOut,
                                gainDb = gainDb,
                                fadeInMs = fadeInMs,
                                fadeOutMs = fadeOutMs,
                                colorIndex = clipColor,
                                fullWaveformPeaks = peaks
                            )
                        )
                    }
                }

                restoredTracks.add(
                    ArrangerTrack(
                        id = tId,
                        name = tName,
                        muted = muted,
                        solo = solo,
                        volumeDb = volumeDb,
                        colorIndex = colorIndex,
                        clips = restoredClips.sortedBy { it.timelineStartMs }
                    )
                )
            }

            if (restoredTracks.isEmpty()) return null

            val rawProjectId = root.optString("projectId")
                .takeIf { it.isNotBlank() && it != AUTOSAVE_PROJECT_ID }
            val title = sanitizeDisplayTitle(root.optString("projectTitle"))
            val savedAtMs = root.optLong("savedAtMs", 0L).coerceAtLeast(0L)

            val rawSelTrack = root.optString("selectedTrackId")
            val validSelTrack = restoredTracks.firstOrNull { it.id == rawSelTrack }?.id
                ?: restoredTracks.first().id
            val rawSelClip = root.optString("selectedClipId").takeIf { it.isNotBlank() }
            val validSelClip = rawSelClip?.takeIf { cid ->
                restoredTracks.any { t -> t.clips.any { it.id == cid } }
            }

            val uiState = ArrangerUiState(
                projectTitle = title,
                currentProjectId = rawProjectId,
                lastAutoSavedAtMs = savedAtMs,
                tracks = restoredTracks,
                selectedTrackId = validSelTrack,
                selectedClipId = validSelClip,
                isPlaying = false,
                playheadMs = root.optLong("playheadMs", 0L).coerceAtLeast(0L),
                zoomDpPerSec = root.optDouble("zoomDpPerSec", 22.0).toFloat().coerceIn(6f, 120f),
                canUndo = false,
                canRedo = false
            )
            LoadedArrangerProject(
                projectId = rawProjectId,
                savedAtMs = savedAtMs,
                state = uiState
            )
        }.getOrNull()
    }

    fun deserializeFromJson(rawJson: String): ArrangerUiState? =
        deserializeProjectFromJson(rawJson)?.state

    private fun parseSummaryFromFile(file: File, fallbackId: String): ArrangerProjectSummary? {
        val raw = readTextAtomicSafe(file) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val id = root.optString("projectId")
                .takeIf { it.isNotBlank() && it != AUTOSAVE_PROJECT_ID }
                ?: fallbackId
            val title = sanitizeDisplayTitle(root.optString("projectTitle"))
            val savedAt = root.optLong("savedAtMs", file.lastModified()).takeIf { it > 0L }
                ?: file.lastModified()
            val tracksArr = root.optJSONArray("tracks") ?: JSONArray()
            val trackCount = tracksArr.length().coerceIn(1, MAX_ARRANGER_TRACKS)
            var clipCount = 0
            var totalDurationMs = 0L
            for (i in 0 until tracksArr.length()) {
                val tObj = tracksArr.optJSONObject(i) ?: continue
                val clipsArr = tObj.optJSONArray("clips") ?: continue
                clipCount += clipsArr.length()
                for (k in 0 until clipsArr.length()) {
                    val cObj = clipsArr.optJSONObject(k) ?: continue
                    val startMs = cObj.optLong("timelineStartMs", 0L).coerceAtLeast(0L)
                    val srcIn = cObj.optLong("sourceInMs", 0L).coerceAtLeast(0L)
                    val srcOut = cObj.optLong("sourceOutMs", srcIn + MIN_CLIP_DURATION_MS)
                    val dur = (srcOut - srcIn).coerceAtLeast(MIN_CLIP_DURATION_MS)
                    val endMs = startMs + dur
                    if (endMs > totalDurationMs) totalDurationMs = endMs
                }
            }
            ArrangerProjectSummary(
                id = id,
                title = title,
                updatedAtMs = savedAt,
                trackCount = trackCount,
                clipCount = clipCount,
                totalDurationMs = totalDurationMs
            )
        }.getOrNull()
    }

    // ========================================================================
    // Directory-scoped core operations (directly unit-testable on JVM)
    // ========================================================================

    internal fun listProjectsInDir(dir: File): List<ArrangerProjectSummary> {
        return synchronized(ioLock) {
            if (!dir.exists()) return@synchronized emptyList()
            val files = dir.listFiles { f ->
                f.isFile &&
                    f.name.startsWith("proj_") &&
                    f.name.endsWith(PROJECT_FILE_EXT) &&
                    f.name != AUTOSAVE_FILE_NAME
            } ?: return@synchronized emptyList()
            files.mapNotNull { file ->
                val fallbackId = file.name.removePrefix("proj_").removeSuffix(PROJECT_FILE_EXT)
                parseSummaryFromFile(file, fallbackId)
            }.sortedByDescending { it.updatedAtMs }
        }
    }

    internal fun saveProjectInDir(
        dir: File,
        state: ArrangerUiState,
        existingProjectId: String? = null,
        customTitle: String? = null
    ): ArrangerProjectSummary? {
        return runCatching {
            synchronized(ioLock) {
                dir.mkdirs()
                val id = existingProjectId?.takeIf { it.isNotBlank() && it != AUTOSAVE_PROJECT_ID }
                    ?: UUID.randomUUID().toString()
                val cleanTitle = sanitizeDisplayTitle(customTitle ?: state.projectTitle)
                val now = System.currentTimeMillis()
                val updatedState = state.copy(projectTitle = cleanTitle, currentProjectId = id)
                val json = serializeToJson(updatedState, projectId = id, savedAtMs = now)
                val outFile = projectFileForId(dir, id)
                writeTextAtomic(outFile, json)
                parseSummaryFromFile(outFile, id)
            }
        }.getOrNull()
    }

    internal fun loadProjectInDir(dir: File, projectId: String): LoadedArrangerProject? {
        return synchronized(ioLock) {
            val file = projectFileForId(dir, projectId)
            val rawText = readTextAtomicSafe(file) ?: return@synchronized null
            val loaded = deserializeProjectFromJson(rawText) ?: return@synchronized null
            loaded.copy(
                projectId = projectId,
                state = loaded.state.copy(currentProjectId = projectId)
            )
        }
    }

    internal fun renameProjectInDir(dir: File, projectId: String, newTitle: String): Boolean {
        return synchronized(ioLock) {
            val file = projectFileForId(dir, projectId)
            val loaded = loadProjectInDir(dir, projectId) ?: return@synchronized false
            val cleanTitle = sanitizeDisplayTitle(newTitle)
            val json = serializeToJson(
                state = loaded.state.copy(projectTitle = cleanTitle),
                projectId = projectId,
                savedAtMs = System.currentTimeMillis()
            )
            runCatching {
                writeTextAtomic(file, json)
                true
            }.getOrDefault(false)
        }
    }

    internal fun deleteProjectInDir(dir: File, projectId: String): Boolean {
        return synchronized(ioLock) {
            val file = projectFileForId(dir, projectId)
            val existed = file.exists()
            deleteAtomicSafe(file)
            existed
        }
    }

    /**
     * Zero-manual-save real-time persistence:
     * - Automatically promotes any meaningful arrangement to a durable `proj_<id>.starranger.json`
     *   AND updates `autosave_latest.starranger.json` atomically (`tmp` + `fsync` + `rename`).
     * - If the canvas is completely blank and unlinked (`currentProjectId == null`), clears stale
     *   `autosave_latest.starranger.json` so reopening after "新建空白工程" starts cleanly blank
     *   while leaving every saved project untouched.
     */
    internal fun autoPersistActiveSessionInDir(dir: File, state: ArrangerUiState): AutoPersistOutcome {
        return synchronized(ioLock) {
            dir.mkdirs()
            val now = System.currentTimeMillis()
            val meaningful = hasMeaningfulState(state)
            val activeId = state.currentProjectId?.takeIf { it.isNotBlank() && it != AUTOSAVE_PROJECT_ID }
                ?: if (meaningful) UUID.randomUUID().toString() else null

            val autoFile = autoSaveFile(dir)
            if (activeId != null) {
                val stateWithId = state.copy(
                    projectTitle = sanitizeDisplayTitle(state.projectTitle),
                    currentProjectId = activeId
                )
                val json = serializeToJson(stateWithId, projectId = activeId, savedAtMs = now)
                writeTextAtomic(projectFileForId(dir, activeId), json)
                writeTextAtomic(autoFile, json)
            } else {
                deleteAtomicSafe(autoFile)
            }

            AutoPersistOutcome(
                projectId = activeId,
                savedAtMs = if (activeId != null) now else 0L,
                savedProjects = listProjectsInDir(dir),
                autoDraftSummary = readAutoSaveSummaryInDir(dir)
            )
        }
    }

    internal fun readAutoSaveProjectInDir(dir: File): LoadedArrangerProject? {
        val rawText = synchronized(ioLock) {
            readTextAtomicSafe(autoSaveFile(dir))
        } ?: return null
        return deserializeProjectFromJson(rawText)
    }

    internal fun readAutoSaveSummaryInDir(dir: File): ArrangerProjectSummary? {
        return synchronized(ioLock) {
            val file = autoSaveFile(dir)
            parseSummaryFromFile(file, AUTOSAVE_PROJECT_ID)?.copy(id = AUTOSAVE_PROJECT_ID)
        }
    }

    // ========================================================================
    // Public Context-based API
    // ========================================================================

    fun listProjects(context: Context): List<ArrangerProjectSummary> =
        listProjectsInDir(projectsDir(context))

    fun saveProject(
        context: Context,
        state: ArrangerUiState,
        existingProjectId: String? = null,
        customTitle: String? = null
    ): ArrangerProjectSummary? =
        saveProjectInDir(projectsDir(context), state, existingProjectId, customTitle)

    fun loadProject(context: Context, projectId: String): LoadedArrangerProject? =
        loadProjectInDir(projectsDir(context), projectId)

    fun renameProject(context: Context, projectId: String, newTitle: String): Boolean =
        renameProjectInDir(projectsDir(context), projectId, newTitle)

    fun deleteProject(context: Context, projectId: String): Boolean =
        deleteProjectInDir(projectsDir(context), projectId)

    fun autoPersistActiveSession(context: Context, state: ArrangerUiState): AutoPersistOutcome =
        autoPersistActiveSessionInDir(projectsDir(context), state)

    fun readAutoSaveProject(context: Context): LoadedArrangerProject? =
        readAutoSaveProjectInDir(projectsDir(context))

    fun readAutoSaveSummary(context: Context): ArrangerProjectSummary? =
        readAutoSaveSummaryInDir(projectsDir(context))

    fun writeAutoSave(context: Context, state: ArrangerUiState): Long =
        autoPersistActiveSession(context, state).savedAtMs

    fun readAutoSave(context: Context): ArrangerUiState? =
        readAutoSaveProject(context)?.state

    fun clearAutoSave(context: Context) {
        synchronized(ioLock) {
            deleteAtomicSafe(autoSaveFile(projectsDir(context)))
        }
    }

    private fun deleteAtomicSafe(file: File) {
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            if (tmp.exists()) tmp.delete()
            if (file.exists()) file.delete()
        }
    }

    private fun writeTextAtomic(target: File, content: String) {
        val parent = target.parentFile ?: return
        parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun readTextAtomicSafe(target: File): String? {
        val primary = runCatching {
            if (target.exists() && target.length() > 0L) target.readText(Charsets.UTF_8) else null
        }.getOrNull()
        if (!primary.isNullOrBlank()) return primary

        val tmp = File(target.parentFile, "${target.name}.tmp")
        return runCatching {
            if (tmp.exists() && tmp.length() > 0L) tmp.readText(Charsets.UTF_8) else null
        }.getOrNull()
    }
}
