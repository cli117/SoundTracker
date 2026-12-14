package com.soundtracker.app.arranger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArrangerProjectRepositoryTest {

    @Test
    fun hasMeaningfulStateDetectsEmptyVsEditedArrangements() {
        val blankTrack = ArrangerTrack(id = "t1", name = "音轨 1")
        val blankState = ArrangerUiState(tracks = listOf(blankTrack), selectedTrackId = "t1")
        assertFalse(ArrangerProjectRepository.hasMeaningfulState(blankState))

        val twoTracks = blankState.copy(
            tracks = listOf(blankTrack, ArrangerTrack(id = "t2", name = "音轨 2"))
        )
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(twoTracks))

        val mutedSingle = blankState.copy(
            tracks = listOf(blankTrack.copy(muted = true))
        )
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(mutedSingle))

        val volumeChanged = blankState.copy(
            tracks = listOf(blankTrack.copy(volumeDb = -3.5f))
        )
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(volumeChanged))

        val withClip = blankState.copy(
            tracks = listOf(
                blankTrack.copy(
                    clips = listOf(
                        ArrangerClip(
                            id = "c1",
                            sourceTrackId = "src1",
                            sourceTitle = "Song A",
                            wavFile = File("/tmp/song_a.wav"),
                            sourceDurationMs = 15_000L,
                            timelineStartMs = 1_000L,
                            sourceInMs = 500L,
                            sourceOutMs = 8_500L,
                            fadeInMs = 2_000L,
                            fadeOutMs = 3_000L
                        )
                    )
                )
            )
        )
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(withClip))

        val renamedTitle = blankState.copy(projectTitle = "夜曲 · 吉他合奏")
        assertTrue(ArrangerProjectRepository.hasMeaningfulState(renamedTitle))
    }

    @Test
    fun sanitizeDisplayTitleHandlesBlankNewlinesAndLongInput() {
        assertEquals(DEFAULT_ARRANGER_PROJECT_TITLE, ArrangerProjectRepository.sanitizeDisplayTitle(null))
        assertEquals(DEFAULT_ARRANGER_PROJECT_TITLE, ArrangerProjectRepository.sanitizeDisplayTitle("   "))
        assertEquals("晴天 混剪", ArrangerProjectRepository.sanitizeDisplayTitle("  晴天\n混剪  "))
        val longTitle = "A".repeat(100)
        assertEquals(64, ArrangerProjectRepository.sanitizeDisplayTitle(longTitle).length)
    }

    @Test
    fun contentFingerprintIgnoresPlaybackAndSavedMetadataButTracksAllEdits() {
        val clip = ArrangerClip(
            id = "c1",
            sourceTrackId = "src1",
            sourceTitle = "Song A",
            wavFile = File("/tmp/song_a.wav"),
            sourceDurationMs = 20_000L,
            timelineStartMs = 0L,
            sourceInMs = 0L,
            sourceOutMs = 10_000L,
            gainDb = 0f,
            fadeInMs = 2_000L,
            fadeOutMs = 2_000L
        )
        val base = ArrangerUiState(
            projectTitle = "工程 A",
            currentProjectId = "proj-a",
            tracks = listOf(ArrangerTrack(id = "t1", name = "音轨 1", clips = listOf(clip))),
            selectedTrackId = "t1",
            selectedClipId = "c1",
            isPlaying = false,
            playheadMs = 0L,
            canUndo = false,
            canRedo = false
        )

        val baseContentFp = ArrangerProjectRepository.computeContentFingerprint(base)
        val playingTick = base.copy(
            isPlaying = true,
            playheadMs = 4_250L,
            canUndo = true,
            canRedo = true,
            lastAutoSavedAtMs = 1_700_000_000_000L,
            savedProjects = listOf(
                ArrangerProjectSummary(
                    id = "proj-a",
                    title = "工程 A",
                    updatedAtMs = 1_700_000_000_000L,
                    trackCount = 1,
                    clipCount = 1,
                    totalDurationMs = 10_000L
                )
            )
        )
        assertEquals(baseContentFp, ArrangerProjectRepository.computeContentFingerprint(playingTick))

        // Session fingerprint DOES notice playhead changes so pause/background flushes persist cursor
        assertNotEquals(
            ArrangerProjectRepository.computeSessionFingerprint(base),
            ArrangerProjectRepository.computeSessionFingerprint(playingTick)
        )

        // Changing project title or ID updates content fingerprint so auto-save triggers immediately
        assertNotEquals(baseContentFp, ArrangerProjectRepository.computeContentFingerprint(base.copy(projectTitle = "工程 B")))
        assertNotEquals(baseContentFp, ArrangerProjectRepository.computeContentFingerprint(base.copy(currentProjectId = "proj-b")))

        // Changing fade duration changes content fingerprint so auto-save triggers immediately
        val fadeEdited = base.copy(
            tracks = listOf(
                base.tracks[0].copy(
                    clips = listOf(clip.copy(fadeOutMs = 3_500L))
                )
            )
        )
        assertNotEquals(baseContentFp, ArrangerProjectRepository.computeContentFingerprint(fadeEdited))

        // Moving clip changes content fingerprint
        val moved = base.copy(
            tracks = listOf(
                base.tracks[0].copy(
                    clips = listOf(clip.copy(timelineStartMs = 1_500L))
                )
            )
        )
        assertNotEquals(baseContentFp, ArrangerProjectRepository.computeContentFingerprint(moved))
    }
}
