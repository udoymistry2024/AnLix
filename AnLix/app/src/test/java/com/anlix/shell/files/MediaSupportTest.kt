package com.anlix.shell.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSupportTest {

    @Test
    fun `thumbnail candidates start a quarter in, not at the black opening`() {
        val candidates = MediaSupport.thumbnailCandidatesUs(600_000) // 10 min
        assertEquals(150_000_000L, candidates.first())
        assertTrue(candidates.contains(300_000_000L)) // middle
        assertEquals(0L, candidates.last()) // opening frame only as fallback
        assertTrue(candidates.all { it in 0..600_000_000L })
        assertEquals(candidates.distinct(), candidates)
    }

    @Test
    fun `thumbnail candidates handle unknown and tiny durations`() {
        assertEquals(1_000_000L, MediaSupport.thumbnailCandidatesUs(0).first())
        val tiny = MediaSupport.thumbnailCandidatesUs(800)
        assertTrue(tiny.all { it in 0..800_000L })
        assertTrue(tiny.isNotEmpty())
    }

    @Test
    fun `near black frame detection`() {
        val black = IntArray(256) { 0xFF000000.toInt() }
        assertTrue(MediaSupport.isNearBlackFrame(black))
        val nearBlack = IntArray(256) { 0xFF0A0A0A.toInt() }
        assertTrue(MediaSupport.isNearBlackFrame(nearBlack))
        // Dark scene with a bright subject is not a black frame.
        val darkScene = IntArray(256) { i ->
            if (i % 8 == 0) 0xFFFFFFFF.toInt() else 0xFF050505.toInt()
        }
        assertFalse(MediaSupport.isNearBlackFrame(darkScene))
        val bright = IntArray(256) { 0xFF808080.toInt() }
        assertFalse(MediaSupport.isNearBlackFrame(bright))
        assertTrue(MediaSupport.isNearBlackFrame(IntArray(0)))
    }

    @Test
    fun `playback time formatting`() {
        assertEquals("0:00", MediaSupport.formatPlaybackTime(0))
        assertEquals("0:00", MediaSupport.formatPlaybackTime(-5))
        assertEquals("0:07", MediaSupport.formatPlaybackTime(7_400))
        assertEquals("3:07", MediaSupport.formatPlaybackTime(187_000))
        assertEquals("1:02:33", MediaSupport.formatPlaybackTime(3_753_000))
    }

    @Test
    fun `back stops and releases, hiding only pauses - no background playback`() {
        // Back / exit from the player page: everything closes.
        assertEquals(
            MediaSupport.PlaybackStopAction.STOP_AND_RELEASE,
            MediaSupport.playbackActionOnStop(isFinishing = true)
        )
        // Home / app switch / screen off: paused, never playing behind.
        assertEquals(
            MediaSupport.PlaybackStopAction.PAUSE,
            MediaSupport.playbackActionOnStop(isFinishing = false)
        )
    }

    @Test
    fun `index of path falls back to zero`() {
        val siblings = listOf("/a/one.mp3", "/a/two.mp3")
        assertEquals(1, MediaSupport.indexOfPath(siblings, "/a/two.mp3"))
        assertEquals(0, MediaSupport.indexOfPath(siblings, "/a/missing.mp3"))
        assertEquals(0, MediaSupport.indexOfPath(emptyList(), "/a/one.mp3"))
    }
}
