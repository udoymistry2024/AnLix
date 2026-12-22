package com.anlix.shell.files

/**
 * Pure-Kotlin helpers for the full-screen media viewer/player and for video
 * thumbnails. No Android imports, so every rule is unit-tested on the JVM.
 */
object MediaSupport {

    /**
     * Candidate timestamps (microseconds) for a video thumbnail, best first.
     *
     * Many videos open on a black or fade-in frame, so the first candidate is
     * a quarter of the way in, then the middle, then other spread points.
     * The opening frame is only the last resort for very short clips.
     * [durationMs] <= 0 (unknown) yields a few fixed early points.
     */
    fun thumbnailCandidatesUs(durationMs: Long): List<Long> {
        if (durationMs <= 0) {
            return listOf(1_000_000L, 3_000_000L, 500_000L, 0L)
        }
        val fractions = listOf(0.25, 0.5, 0.1, 0.75, 0.05, 0.9)
        val points = fractions.map { (durationMs * 1000.0 * it).toLong() }
        // Keep a 1-second point for short clips and 0 as final fallback,
        // de-duplicated while preserving order.
        return (points + listOf(1_000_000L, 0L))
            .filter { it in 0..durationMs * 1000L }
            .distinct()
    }

    /**
     * True when sampled [pixels] (ARGB ints) are effectively a black frame:
     * mean luminance is very low AND almost no pixel is visibly brighter.
     * A genuinely dark scene with a bright subject is not "black".
     */
    fun isNearBlackFrame(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return true
        var luminanceSum = 0L
        var bright = 0
        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val luminance = (r * 299 + g * 587 + b * 114) / 1000
            luminanceSum += luminance
            if (luminance > 48) bright++
        }
        val mean = luminanceSum.toDouble() / pixels.size
        val brightFraction = bright.toDouble() / pixels.size
        return mean < 14.0 && brightFraction < 0.02
    }

    /** "3:07" / "1:02:33" for player seek labels; negative/unknown → "0:00". */
    fun formatPlaybackTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    /** What the player must do when its page stops being visible. */
    enum class PlaybackStopAction {
        /** Back/exit: stop and release everything, nothing keeps playing. */
        STOP_AND_RELEASE,
        /** Home/app-switch/screen-off: pause; never play in the background. */
        PAUSE
    }

    /**
     * AnLix is a developer app, not a media player: there is no background
     * playback. Leaving the player page with back stops and releases the
     * player; merely hiding it (home, app switch, screen off) pauses.
     * Rotation never reaches here — the activity handles config changes
     * itself, so playback continues across rotate/fullscreen.
     */
    fun playbackActionOnStop(isFinishing: Boolean): PlaybackStopAction =
        if (isFinishing) PlaybackStopAction.STOP_AND_RELEASE
        else PlaybackStopAction.PAUSE

    /**
     * Index of [current] inside [siblings] matched by absolute path, or 0
     * when absent — the viewer/player always opens on something sane.
     */
    fun indexOfPath(siblings: List<String>, current: String): Int {
        val index = siblings.indexOf(current)
        return if (index >= 0) index else 0
    }
}
