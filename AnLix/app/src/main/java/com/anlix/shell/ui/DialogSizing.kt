package com.anlix.shell.ui

/**
 * Pure sizing rules for the shared AnLix dialog ([CustomDialog]) so every
 * popup in the app fits the screen the same way: a comfortable card width
 * on phones, a capped width on tablets/landscape, a scrollable body that
 * never pushes the title or the buttons off-screen, and vertically stacked
 * buttons when the labels cannot sit side by side.
 *
 * All values are in dp; [CustomDialog] converts with the display density.
 */
object DialogSizing {

    /** Widest a dialog card ever gets, however wide the display is. */
    const val MAX_WIDTH_DP = 400

    /** Breathing room kept between the card and each screen edge. */
    const val EDGE_MARGIN_DP = 24

    /** Narrower edge margin on very small screens so text keeps room. */
    const val SMALL_EDGE_MARGIN_DP = 16

    private const val SMALL_SCREEN_WIDTH_DP = 360

    /** Vertical room kept between the card and the top/bottom screen edges. */
    const val VERTICAL_EDGE_MARGIN_DP = 32

    /** Card width for a display [screenWidthDp] wide. Never exceeds the screen. */
    fun widthDp(screenWidthDp: Int): Int {
        val margin = if (screenWidthDp < SMALL_SCREEN_WIDTH_DP) {
            SMALL_EDGE_MARGIN_DP
        } else {
            EDGE_MARGIN_DP
        }
        // Floor keeps text readable, but never wider than the screen
        // itself (tiny/folded displays narrower than the floor).
        val floor = minOf(200, (screenWidthDp - 16).coerceAtLeast(120))
        val available = (screenWidthDp - 2 * margin).coerceAtLeast(floor)
        return minOf(available, MAX_WIDTH_DP)
    }

    /**
     * Tallest the scrollable body (message + custom view + item rows) may
     * grow on a display [screenHeightDp] tall. The fixed chrome around it —
     * card padding, optional icon badge, title, button row — is reserved
     * first, so the whole card always fits with edge margin to spare, in
     * portrait and in short landscape alike.
     */
    fun bodyMaxHeightDp(
        screenHeightDp: Int,
        hasIcon: Boolean,
        hasTitle: Boolean,
        buttonRows: Int
    ): Int {
        var reserved = VERTICAL_EDGE_MARGIN_DP + 44 // edge margins + card padding
        if (hasIcon) reserved += 58 // 44dp badge + 14dp gap
        if (hasTitle) reserved += 30 // one title line; longer titles wrap into the reserve below
        reserved += when {
            buttonRows <= 0 -> 0
            buttonRows == 1 -> 60 // 22dp gap + 38dp button
            else -> 22 + buttonRows * 46 // gap + stacked 38dp buttons with 8dp spacing
        }
        // Keep at least a few lines of body visible even on tiny heights.
        return (screenHeightDp - reserved).coerceAtLeast(96)
    }

    /**
     * True when [labels] cannot sit in one row inside a card [dialogWidthDp]
     * wide (long labels such as "Copy Install Script", or three buttons on
     * a narrow phone). Estimated at 13sp medium: roughly 7dp per character
     * plus button padding, with the card's own horizontal padding removed.
     */
    fun shouldStackButtons(labels: List<String>, dialogWidthDp: Int): Boolean {
        if (labels.size <= 1) return false
        val innerWidth = dialogWidthDp - 44 // card padding 22dp each side
        val needed = labels.sumOf { label -> label.length * 7 + 36 } +
            (labels.size - 1) * 8 // gaps between buttons
        return needed > innerWidth
    }
}
