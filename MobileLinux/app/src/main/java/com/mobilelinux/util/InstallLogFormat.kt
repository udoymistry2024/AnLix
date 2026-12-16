package com.mobilelinux.util

/**
 * Installer output is painted in place: pip and apt redraw their progress bars with carriage
 * returns and ANSI colour codes. Left as-is, the failure reason hides behind bar fragments
 * like "14.4/14.4 MB  2.7" — which is exactly the line the user needs to read.
 */
object InstallLogFormat {

    private val ANSI = Regex("\u001B\\[[;?0-9]*[a-zA-Z]")

    /** Bar characters pip, apt and wget repaint with, plus the pipes around them. */
    private val BAR_CHARS = Regex("""[|/\\\s.=#@━─═▮▯█░▒▓■□◼◻-]+""")

    /** The counters a repaint frame is made of: sizes, speeds, percentages and eta timings. */
    private val FRAME_COUNTERS = listOf(
        Regex("""\d[\d.,]*\s*/\s*\d[\d.,]*"""),
        Regex("""\d[\d.,]*\s?[kMGT]i?B/s"""),
        Regex("""\d[\d.,]*\s?[kMGT]i?B"""),
        Regex("""\d{1,3}\s*%"""),
        Regex("""eta[:\s]*[\d:]*""", RegexOption.IGNORE_CASE),
        Regex("""Progress\s*\(\d+\)""", RegexOption.IGNORE_CASE),
        // The unit left behind once its number has been cut out.
        Regex("""[kMGT]i?B/s"""),
        Regex("""[kMGT]i?B\b""", RegexOption.IGNORE_CASE)
    )

    private val HAS_LETTER = Regex("\\p{L}")

    /** One entry per painted frame, with blank and bar-art frames dropped. */
    fun lines(log: String): List<String> =
        log.replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { line -> ANSI.replace(line, "").trim() }
            .filter { it.isNotEmpty() && !isPaintedBar(it) }

    fun text(log: String): String = lines(log).joinToString("\n")

    /**
     * A dialog cannot hold a whole pip log, and cutting it leaves the error out: the reason
     * sits at the end. Keep the opening context and the tail, and say what was skipped.
     */
    fun preview(log: String, maxChars: Int, headChars: Int = maxChars / 3): String {
        val clean = text(log)
        if (clean.length <= maxChars) return clean
        val omitted = clean.length - maxChars
        return clean.take(headChars) +
            "\n\n… $omitted characters omitted — tap Copy Full Log for everything …\n\n" +
            clean.takeLast(maxChars - headChars)
    }

    /** True when a line is nothing but a redrawn bar: separators, counters, no words. */
    private fun isPaintedBar(line: String): Boolean {
        var rest = line
        for (counter in FRAME_COUNTERS) rest = counter.replace(rest, " ")
        return !HAS_LETTER.containsMatchIn(BAR_CHARS.replace(rest, " "))
    }
}
