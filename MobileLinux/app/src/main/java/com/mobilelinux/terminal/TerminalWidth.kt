package com.mobilelinux.terminal

/**
 * Terminal cell-width rules (wcwidth-style): East Asian wide characters and
 * emoji occupy two cells, combining marks / joiners occupy zero cells, and
 * everything else occupies one.
 */
object TerminalWidth {

    private val WIDE_RANGES = intArrayOf(
        0x1100, 0x115F,
        0x2329, 0x232A,
        0x2E80, 0x303E,
        0x3041, 0x33FF,
        0x3400, 0x4DBF,
        0x4E00, 0x9FFF,
        0xA000, 0xA4CF,
        0xA960, 0xA97F,
        0xAC00, 0xD7A3,
        0xF900, 0xFAFF,
        0xFE10, 0xFE19,
        0xFE30, 0xFE6F,
        0xFF00, 0xFF60,
        0xFFE0, 0xFFE6,
        0x16FE0, 0x16FE4,
        0x17000, 0x187F7,
        0x18800, 0x18CD5,
        0x1B000, 0x1B2FB,
        0x1F004, 0x1F004,
        0x1F0CF, 0x1F0CF,
        0x1F18E, 0x1F18E,
        0x1F191, 0x1F19A,
        0x1F200, 0x1F320,
        0x1F32D, 0x1F335,
        0x1F337, 0x1F37C,
        0x1F37E, 0x1F393,
        0x1F3A0, 0x1F3CA,
        0x1F3CF, 0x1F3D3,
        0x1F3E0, 0x1F3F0,
        0x1F3F4, 0x1F3F4,
        0x1F3F8, 0x1F43E,
        0x1F440, 0x1F440,
        0x1F442, 0x1F4FC,
        0x1F4FF, 0x1F53D,
        0x1F54B, 0x1F54E,
        0x1F550, 0x1F567,
        0x1F57A, 0x1F57A,
        0x1F595, 0x1F596,
        0x1F5A4, 0x1F5A4,
        0x1F5FB, 0x1F64F,
        0x1F680, 0x1F6C5,
        0x1F6CC, 0x1F6CC,
        0x1F6D0, 0x1F6D2,
        0x1F6D5, 0x1F6D7,
        0x1F6EB, 0x1F6EC,
        0x1F6F4, 0x1F6FC,
        0x1F7E0, 0x1F7EB,
        0x1F90C, 0x1F93A,
        0x1F93C, 0x1F945,
        0x1F947, 0x1F978,
        0x1F97A, 0x1F9CB,
        0x1F9CD, 0x1F9FF,
        0x1FA70, 0x1FA74,
        0x1FA78, 0x1FA7A,
        0x1FA80, 0x1FA86,
        0x1FA90, 0x1FAA8,
        0x1FAB0, 0x1FAB6,
        0x1FAC0, 0x1FAC2,
        0x1FAD0, 0x1FAD6,
        0x20000, 0x2FFFD,
        0x30000, 0x3FFFD
    )

    fun isWide(cp: Int): Boolean {
        if (cp < WIDE_RANGES[0] || cp > WIDE_RANGES[WIDE_RANGES.size - 1]) return false
        var lo = 0
        var hi = WIDE_RANGES.size / 2 - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val start = WIDE_RANGES[mid * 2]
            val end = WIDE_RANGES[mid * 2 + 1]
            when {
                cp < start -> hi = mid - 1
                cp > end -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    fun of(cp: Int): Int = when {
        cp < 0x20 || cp == 0x7F -> 0
        isZeroWidth(cp) -> 0
        isWide(cp) -> 2
        else -> 1
    }

    private fun isZeroWidth(cp: Int): Boolean {
        when (cp) {
            0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2060, 0xFEFF -> return true
        }
        if (cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF) return true
        // Emoji skin-tone modifiers and Hangul Jamo medial/final consonants
        if (cp in 0x1F3FB..0x1F3FF || cp in 0x1160..0x11FF) return true
        return when (Character.getType(cp)) {
            Character.NON_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt() -> true
            else -> false
        }
    }
}
