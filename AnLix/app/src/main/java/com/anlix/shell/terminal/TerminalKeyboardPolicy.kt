package com.anlix.shell.terminal

/**
 * When a terminal interaction should raise the soft keyboard, and how
 * strongly. Pure and Android-free so the decisions are unit-testable;
 * [TerminalView] only translates a [ShowMode] into InputMethodManager /
 * WindowInsets calls.
 *
 * The distinction that matters: a single tap is explicit user intent to
 * type, so it must open the keyboard even in a mouse-reporting full-screen
 * app (OpenCode/vim/htop) and even if the user previously dismissed the
 * keyboard — an implicit show is allowed to be ignored in that state.
 * Focus changes and resume are not explicit intent, so they never force
 * the keyboard up.
 */
object TerminalKeyboardPolicy {

    enum class ShowMode {
        /** Do not touch the keyboard. */
        NONE,

        /** Ask politely; the system may keep a user-dismissed keyboard down. */
        IMPLICIT,

        /** Explicit user intent (tap): open even if previously dismissed. */
        EXPLICIT
    }

    data class TapDecision(
        val clearSelection: Boolean,
        val reportMouseClick: Boolean,
        val showMode: ShowMode
    )

    /**
     * Single tap on the terminal. A tap while text is selected only clears
     * the selection (existing behaviour, so copying is not disturbed by a
     * keyboard resize). Every other tap opens the keyboard explicitly —
     * including when the tap is also reported to the guest as a mouse
     * click, which is exactly the case that used to leave OpenCode's
     * prompt focused with no keyboard.
     */
    fun singleTap(isSelecting: Boolean, mouseReportingActive: Boolean): TapDecision =
        if (isSelecting) {
            TapDecision(clearSelection = true, reportMouseClick = false, showMode = ShowMode.NONE)
        } else {
            TapDecision(
                clearSelection = false,
                reportMouseClick = mouseReportingActive,
                showMode = ShowMode.EXPLICIT
            )
        }

    /**
     * Focus arriving without a tap (session switch, dialog dismissed,
     * first layout) may raise the keyboard implicitly. When focus is being
     * restored silently on resume, it must not.
     */
    fun onFocusGained(suppressImplicitShow: Boolean): ShowMode =
        if (suppressImplicitShow) ShowMode.NONE else ShowMode.IMPLICIT

    /**
     * Returning to the app never pops the keyboard up on its own; resume
     * only restores focus. (First entry is a focus gain, handled above.)
     */
    fun onResume(): ShowMode = ShowMode.NONE
}
