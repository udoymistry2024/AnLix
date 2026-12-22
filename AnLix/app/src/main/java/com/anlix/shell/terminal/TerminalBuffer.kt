package com.anlix.shell.terminal

import android.graphics.Color
import android.util.Log
import com.anlix.shell.util.TerminalColors
import kotlin.math.max
import kotlin.math.min

/**
 * Terminal line data structure holding character data and visual attributes.
 *
 * [comb] holds zero-width marks attached to the cell at the given column
 * (combining marks, ZWJ sequences, variation selectors). Cells occupied by the
 * trailing half of a wide character hold [TerminalBuffer.WIDE_CONTINUATION].
 */
data class TerminalLine(
    var chars: CharArray,
    var fg: IntArray,
    var bg: IntArray,
    var attr: IntArray,
    var comb: HashMap<Int, String> = HashMap()
) {
    fun resizeCols(newCols: Int) {
        if (chars.size == newCols) return
        val newChars = CharArray(newCols) { ' ' }
        val newFg = IntArray(newCols) { TerminalColors.DEFAULT_FG }
        val newBg = IntArray(newCols) { TerminalColors.DEFAULT_BG }
        val newAttr = IntArray(newCols) { 0 }
        val copyLen = min(chars.size, newCols)
        System.arraycopy(chars, 0, newChars, 0, copyLen)
        System.arraycopy(fg, 0, newFg, 0, copyLen)
        System.arraycopy(bg, 0, newBg, 0, copyLen)
        System.arraycopy(attr, 0, newAttr, 0, copyLen)
        chars = newChars
        fg = newFg
        bg = newBg
        attr = newAttr
        if (comb.isNotEmpty()) {
            val iterator = comb.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().key >= newCols) iterator.remove()
            }
        }
    }
}

/**
 * Buffer position in absolute line coordinates.
 */
data class TerminalPos(val row: Int, val col: Int) : Comparable<TerminalPos> {
    override fun compareTo(other: TerminalPos): Int {
        return if (this.row != other.row) this.row.compareTo(other.row)
        else this.col.compareTo(other.col)
    }
}

/**
 * Persistent in-memory terminal emulator state and VT100/xterm-256color parser.
 * Supports full-screen curses applications (Nano, Vim, Htop, Less) including
 * DECSTBM scrolling regions, alternate screen buffer, and cursor state management.
 */
class TerminalBuffer(
    var cols: Int = 80,
    var rows: Int = 24
) {
    companion object {
        const val MAX_COMBINING_CHARS = 32
        const val MAX_PENDING_BELLS = 3
        const val MAX_PENDING_RESPONSES = 16

        const val DEFAULT_MAX_SCROLLBACK = 5000
        private const val TAG = "TerminalBuffer"

        /** Placeholder in the second cell of a double-width (CJK/emoji) character. */
        const val WIDE_CONTINUATION = '\u0001'
    }

    var maxScrollback: Int = try {
        com.anlix.shell.AnLixApp.optimalScrollbackLimit
    } catch (e: Throwable) {
        DEFAULT_MAX_SCROLLBACK
    }

    fun trimHistory(maxLines: Int) {
        val changed = synchronized(this) {
            if (history.size > maxLines) {
                history.subList(0, history.size - maxLines).clear()
                true
            } else false
        }
        if (changed) onUpdate?.invoke()
    }

    // Main screen buffer
    var screen = Array(rows) { CharArray(cols) { ' ' } }
    var fgColors = Array(rows) { IntArray(cols) { TerminalColors.DEFAULT_FG } }
    var bgColors = Array(rows) { IntArray(cols) { TerminalColors.DEFAULT_BG } }
    var attributes = Array(rows) { IntArray(cols) { 0 } }
    var combining = Array(rows) { HashMap<Int, String>() }
    val history = ArrayList<TerminalLine>()

    private val utf8Decoder = TerminalUtf8Decoder()

    // Alternate screen buffer storage (used by nano, vim, less, htop)
    var isAlternateBuffer: Boolean = false
        private set
    private var mainScreen: Array<CharArray>? = null
    private var mainFg: Array<IntArray>? = null
    private var mainBg: Array<IntArray>? = null
    private var mainAttr: Array<IntArray>? = null
    private var mainComb: Array<HashMap<Int, String>>? = null
    private var mainCursorRow: Int = 0
    private var mainCursorCol: Int = 0
    private var mainScrollTop: Int = 0
    private var mainScrollBottom: Int = 0

    // Cursor and text attributes
    var cursorRow: Int = 0
    var cursorCol: Int = 0
    var currentFg: Int = TerminalColors.DEFAULT_FG
    var currentBg: Int = TerminalColors.DEFAULT_BG
    var currentAttr: Int = 0 // bold=1, underline=2, blink=4, reverse=8, italic=16

    var savedCursorRow: Int = 0
    var savedCursorCol: Int = 0
    var bracketedPasteMode: Boolean = false
    /** DECSET 1000/1002/1003 mouse tracking (0 = off, else the mode number). */
    var mouseTrackingMode: Int = 0
        private set
    /** DECSET 1006 SGR mouse encoding. */
    var sgrMouseMode: Boolean = false
        private set
    /** DECSET 1004 focus in/out reporting. */
    var focusReportingMode: Boolean = false
        private set
    /** DECSET 1007 alternate-scroll (wheel sends cursor keys in alt buffer). */
    var alternateScrollMode: Boolean = false
        private set
    var isCursorVisible: Boolean = true
    var applicationCursorKeys: Boolean = false
    var applicationKeypad: Boolean = false
    var autoWrapMode: Boolean = true
    private var wrapPending: Boolean = false

    // DECSTBM Scrolling margins (0-based inclusive indices)
    var scrollTop: Int = 0
    var scrollBottom: Int = rows - 1

    // Parser state
    private val escBuffer = StringBuilder()
    private var parsingEscape = false
    private var parsingCSI = false
    private var discardingOversizedCsi = false
    private var parsingOSC = false
    private var oscEscSeen = false
    private var parsingCharset = false
    // DCS/APC/PM/SOS string sequences: consumed until ST (ESC \) or BEL.
    private var parsingString = false
    private var stringEscSeen = false

    // Callbacks collected while holding the buffer lock and delivered after it
    // is released (chain9: a blocking PTY write in onResponse must not stall
    // onDraw on the main thread).
    private val pendingResponses = ArrayList<ByteArray>()
    private var pendingBells = 0
    private var pendingHistoryCleared = false
    private var pendingTitle: String? = null

    private fun flushPendingCallbacks() {
        val responses: List<ByteArray>
        val bells: Int
        val historyCleared: Boolean
        val title: String?
        synchronized(this) {
            responses = pendingResponses.toList()
            pendingResponses.clear()
            bells = pendingBells
            pendingBells = 0
            historyCleared = pendingHistoryCleared
            pendingHistoryCleared = false
            title = pendingTitle
            pendingTitle = null
        }
        for (r in responses) onResponse?.invoke(r)
        repeat(bells) { onBell?.invoke() }
        if (historyCleared) onHistoryCleared?.invoke()
        if (title != null) onTitleChange?.invoke(title)
    }

    /** OSC 0/1/2 set the window/icon title; other OSC codes are ignored. */
    private fun handleOsc() {
        val body = escBuffer.toString()
        val sep = body.indexOf(';')
        if (sep <= 0) return
        val code = body.substring(0, sep).toIntOrNull() ?: return
        if (code == 0 || code == 1 || code == 2) {
            pendingTitle = body.substring(sep + 1)
        }
    }

    var onUpdate: (() -> Unit)? = null
    var onBell: (() -> Unit)? = null
    var onResponse: ((ByteArray) -> Unit)? = null
    var onHistoryCleared: (() -> Unit)? = null
    var onOutputReceived: ((hasPrompt: Boolean) -> Unit)? = null
    var onTitleChange: ((String) -> Unit)? = null

    @Synchronized
    fun hasPromptOrBanner(): Boolean {
        // Only recent history matters for prompt/banner readiness detection;
        // scanning all 5000 scrollback lines on every output chunk is wasted work.
        val startLine = max(0, history.size - 64)
        for (i in startLine until history.size) {
            val line = history[i]
            val str = String(line.chars).trim()
            if (str.isNotEmpty() && (str.contains("$") || str.contains("#") || str.contains("AnLix") || str.contains("@"))) {
                return true
            }
        }
        for (r in 0 until rows) {
            val str = String(screen[r]).trim()
            if (str.isNotEmpty() && (str.contains("$") || str.contains("#") || str.contains("AnLix") || str.contains("@"))) {
                return true
            }
        }
        return false
    }

    @Synchronized
    fun hasAnyVisibleContent(): Boolean {
        if (history.isNotEmpty()) return true
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (screen[r][c] > ' ') return true
            }
        }
        return false
    }

    fun processOutput(data: ByteArray) {
        val hasPrompt: Boolean
        synchronized(this) {
            val str = utf8Decoder.decode(data)
            var i = 0
            while (i < str.length) {
                val cp = str.codePointAt(i)
                i += Character.charCount(cp)
                processCodePoint(cp)
            }
            hasPrompt = hasPromptOrBanner()
        }
        // Deliver outside the lock: onResponse writes to the PTY and can block.
        flushPendingCallbacks()
        onUpdate?.invoke()
        onOutputReceived?.invoke(hasPrompt)
    }

    private fun processCodePoint(cp: Int) {
        if (parsingEscape) {
            for (escChar in Character.toChars(cp)) {
                handleEscapeSequence(escChar)
            }
            return
        }
        when (cp) {
            0x1B, 0x0D, 0x0A, 0x09, 0x07, 0x08 -> processChar(cp.toChar())
            else -> if (cp >= 0x20 && cp != 0x7F) printCodePoint(cp)
        }
    }

    private fun printCodePoint(cp: Int) {
        var width = TerminalWidth.of(cp)
        if (width == 0) {
            attachCombining(cp)
            return
        }
        if (width == 2 && cols < 2) width = 1

        if (wrapPending) {
            wrapPending = false
            cursorCol = 0
            newLine()
        }
        if (width == 2 && cursorCol >= cols - 1) {
            if (autoWrapMode) {
                cursorCol = 0
                newLine()
            } else {
                cursorCol = cols - 2
            }
        }

        val row = cursorRow
        val col = cursorCol
        var advance = width

        if (Character.isSupplementaryCodePoint(cp) && width == 2 && col + 1 < cols) {
            screen[row][col] = Character.highSurrogate(cp)
            fgColors[row][col] = currentFg
            bgColors[row][col] = currentBg
            attributes[row][col] = currentAttr
            combining[row].remove(col)
            screen[row][col + 1] = Character.lowSurrogate(cp)
            fgColors[row][col + 1] = currentFg
            bgColors[row][col + 1] = currentBg
            attributes[row][col + 1] = currentAttr
            combining[row].remove(col + 1)
            advance = 2
        } else if (Character.isSupplementaryCodePoint(cp)) {
            // Width-1 supplementary character (or a wide one in a 1-column
            // terminal): a cell holds one Char, so keep the high surrogate in
            // the cell and the low surrogate in the combining map instead of
            // truncating the code point with toChar() or eating a second cell.
            putChar(row, col, Character.highSurrogate(cp))
            combining[row][col] = Character.lowSurrogate(cp).toString()
            advance = 1
        } else {
            putChar(row, col, cp.toChar())
            if (width == 2) {
                // Second half of a wide BMP character (CJK, fullwidth forms)
                if (col + 1 < cols) {
                    screen[row][col + 1] = WIDE_CONTINUATION
                    fgColors[row][col + 1] = currentFg
                    bgColors[row][col + 1] = currentBg
                    attributes[row][col + 1] = currentAttr
                    combining[row].remove(col + 1)
                    advance = 2
                } else {
                    advance = 1
                }
            }
        }

        if (col + advance >= cols) {
            if (autoWrapMode) {
                wrapPending = true
            } else {
                cursorCol = cols - 1
            }
        } else {
            cursorCol = col + advance
        }
    }

    /**
     * Attaches a zero-width mark (combining mark, ZWJ, variation selector,
     * skin-tone modifier) to the cell of the preceding base character.
     */
    private fun attachCombining(cp: Int) {
        val row = cursorRow
        var col = when {
            wrapPending -> cursorCol
            cursorCol > 0 -> cursorCol - 1
            else -> return
        }
        col = col.coerceIn(0, cols - 1)
        if (screen[row][col] == WIDE_CONTINUATION && col > 0) col--
        if (col > 0 && Character.isLowSurrogate(screen[row][col]) && Character.isHighSurrogate(screen[row][col - 1])) {
            col--
        }
        val existing = combining[row][col] ?: ""
        // Cap per-cell combining marks: a guest spewing ZWJ/marks forever
        // must not grow one cell without bound.
        if (existing.length < MAX_COMBINING_CHARS) {
            combining[row][col] = existing + String(Character.toChars(cp))
        }
    }

    private fun processChar(ch: Char) {
        if (parsingEscape) {
            handleEscapeSequence(ch)
            return
        }

        when (ch) {
            '\u001B' -> { // ESC
                wrapPending = false
                parsingEscape = true
                escBuffer.clear()
                parsingCSI = false
            }
            '\r' -> {
                wrapPending = false
                cursorCol = 0
            }
            '\n' -> {
                wrapPending = false
                newLine()
            }
            '\t' -> { // Tab stop (every 8 cols)
                wrapPending = false
                cursorCol = ((cursorCol / 8) + 1) * 8
                if (cursorCol >= cols) cursorCol = cols - 1
            }
            '\u0007' -> { // BEL (delivered after the lock is released)
                if (pendingBells < MAX_PENDING_BELLS) pendingBells++
            }
            '\u0008' -> { // Backspace
                wrapPending = false
                if (cursorCol > 0) cursorCol--
            }
            else -> {
                // Printable characters are handled by printCodePoint()
            }
        }
    }

    private fun putChar(row: Int, col: Int, ch: Char) {
        if (row !in 0 until screen.size || col !in 0 until cols) return
        screen[row][col] = ch
        fgColors[row][col] = currentFg
        bgColors[row][col] = currentBg
        attributes[row][col] = currentAttr
        combining[row].remove(col)
    }

    private fun newLine() {
        if (cursorRow == scrollBottom) {
            scrollUp()
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    /**
     * Scrolls lines up within the active scrolling margins (scrollTop..scrollBottom).
     * Only pushes lines to scrollback history when the full screen is scrolling and
     * the alternate buffer is NOT active.
     */
    private fun scrollUp() {
        val top = scrollTop.coerceIn(0, rows - 1)
        val bottom = scrollBottom.coerceIn(top, rows - 1)

        if (top == 0 && bottom == rows - 1 && !isAlternateBuffer) {
            val line = TerminalLine(
                chars = screen[0].clone(),
                fg = fgColors[0].clone(),
                bg = bgColors[0].clone(),
                attr = attributes[0].clone(),
                comb = HashMap(combining[0])
            )
            history.add(line)
            trimHistoryOverflow()
        }

        for (r in top until bottom) {
            copyRow(r + 1, r)
        }
        clearLine(bottom)
    }

    /**
     * Scrolls lines down within the active scrolling margins (scrollTop..scrollBottom).
     */
    /**
     * Amortized scrollback trim: removing one line at a time from an
     * ArrayList shifts the whole 5000-line history per output line, so drop
     * the overflow plus a batch. Caller must hold the lock.
     */
    private fun trimHistoryOverflow() {
        if (history.size > maxScrollback) {
            val drop = min(history.size, history.size - maxScrollback + 256)
            history.subList(0, drop).clear()
        }
    }

    private fun scrollDown() {
        val top = scrollTop.coerceIn(0, rows - 1)
        val bottom = scrollBottom.coerceIn(top, rows - 1)

        for (r in bottom downTo top + 1) {
            copyRow(r - 1, r)
        }
        clearLine(top)
    }

    private fun copyRow(src: Int, dst: Int) {
        if (src !in 0 until rows || dst !in 0 until rows || src == dst) return
        System.arraycopy(screen[src], 0, screen[dst], 0, cols)
        System.arraycopy(fgColors[src], 0, fgColors[dst], 0, cols)
        System.arraycopy(bgColors[src], 0, bgColors[dst], 0, cols)
        System.arraycopy(attributes[src], 0, attributes[dst], 0, cols)
        combining[dst] = HashMap(combining[src])
    }

    private fun clearLine(r: Int) {
        if (r !in 0 until rows) return
        screen[r].fill(' ')
        fgColors[r].fill(TerminalColors.DEFAULT_FG)
        bgColors[r].fill(TerminalColors.DEFAULT_BG)
        attributes[r].fill(0)
        combining[r].clear()
    }

    private fun remapCombining(row: Int, mapper: (Int) -> Int) {
        val map = combining[row]
        if (map.isEmpty()) return
        val remapped = HashMap<Int, String>(map.size)
        for ((key, value) in map) {
            val newKey = mapper(key)
            if (newKey in 0 until cols) remapped[newKey] = value
        }
        map.clear()
        map.putAll(remapped)
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                for (c in cursorCol until cols) putChar(cursorRow, c, ' ')
                for (r in cursorRow + 1 until rows) clearLine(r)
            }
            1 -> {
                for (r in 0 until cursorRow) clearLine(r)
                for (c in 0..min(cursorCol, cols - 1)) putChar(cursorRow, c, ' ')
            }
            2 -> {
                // CSI 2 J: Erase entire visible display
                for (r in 0 until rows) clearLine(r)
            }
            3 -> {
                // CSI 3 J: Erase saved lines (scrollback history) - xterm E3 capability
                history.clear()
                for (r in 0 until rows) clearLine(r)
                pendingHistoryCleared = true
            }
        }
    }

    private fun eraseLine(mode: Int) {
        when (mode) {
            0 -> for (c in cursorCol until cols) putChar(cursorRow, c, ' ')
            1 -> for (c in 0..min(cursorCol, cols - 1)) putChar(cursorRow, c, ' ')
            2 -> clearLine(cursorRow)
        }
    }

    private fun insertLines(count: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        val maxShift = scrollBottom - cursorRow + 1
        val n = min(count, maxShift)
        for (r in scrollBottom downTo cursorRow + n) {
            copyRow(r - n, r)
        }
        for (r in cursorRow until min(cursorRow + n, scrollBottom + 1)) {
            clearLine(r)
        }
    }

    private fun deleteLines(count: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        val maxShift = scrollBottom - cursorRow + 1
        val n = min(count, maxShift)
        for (r in cursorRow until scrollBottom - n + 1) {
            copyRow(r + n, r)
        }
        for (r in max(cursorRow, scrollBottom - n + 1)..scrollBottom) {
            clearLine(r)
        }
    }

    private fun deleteChars(count: Int) {
        val r = cursorRow
        val n = min(count, cols - cursorCol.coerceIn(0, cols - 1)).coerceAtLeast(0)
        if (n == 0) return
        // Remap first: blanking the tail with putChar would erase combining
        // marks that are about to shift into those cells.
        remapCombining(r) { key ->
            when {
                key < cursorCol -> key
                key < cursorCol + n -> -1
                else -> key - n
            }
        }
        for (c in cursorCol until cols - n) {
            screen[r][c] = screen[r][c + n]
            fgColors[r][c] = fgColors[r][c + n]
            bgColors[r][c] = bgColors[r][c + n]
            attributes[r][c] = attributes[r][c + n]
        }
        for (c in cols - n until cols) {
            putChar(r, c, ' ')
        }
    }

    private fun insertChars(count: Int) {
        val r = cursorRow
        val n = min(count, cols - cursorCol.coerceIn(0, cols - 1)).coerceAtLeast(0)
        if (n == 0) return
        remapCombining(r) { key ->
            if (key < cursorCol) key else key + n
        }
        for (c in cols - 1 downTo cursorCol + n) {
            screen[r][c] = screen[r][c - n]
            fgColors[r][c] = fgColors[r][c - n]
            bgColors[r][c] = bgColors[r][c - n]
            attributes[r][c] = attributes[r][c - n]
        }
        for (c in cursorCol until min(cursorCol + n, cols)) {
            putChar(r, c, ' ')
        }
    }

    private fun eraseChars(count: Int) {
        val r = cursorRow
        for (c in cursorCol.coerceIn(0, cols - 1) until min(cursorCol + count.coerceAtLeast(0), cols)) {
            putChar(r, c, ' ')
        }
    }

    private fun enterAlternateBuffer() {
        if (!isAlternateBuffer) {
            mainScreen = screen.map { it.clone() }.toTypedArray()
            mainFg = fgColors.map { it.clone() }.toTypedArray()
            mainBg = bgColors.map { it.clone() }.toTypedArray()
            mainAttr = attributes.map { it.clone() }.toTypedArray()
            mainComb = combining.map { HashMap(it) }.toTypedArray()
            mainCursorRow = cursorRow
            mainCursorCol = cursorCol
            mainScrollTop = scrollTop
            mainScrollBottom = scrollBottom

            isAlternateBuffer = true
            for (r in 0 until rows) clearLine(r)
            cursorRow = 0
            cursorCol = 0
            scrollTop = 0
            scrollBottom = rows - 1
        }
    }

    private fun exitAlternateBuffer() {
        if (isAlternateBuffer) {
            mainScreen?.let {
                screen = it
                mainScreen = null
            }
            mainFg?.let {
                fgColors = it
                mainFg = null
            }
            mainBg?.let {
                bgColors = it
                mainBg = null
            }
            mainAttr?.let {
                attributes = it
                mainAttr = null
            }
            mainComb?.let {
                combining = it
                mainComb = null
            }
            cursorRow = mainCursorRow.coerceIn(0, rows - 1)
            cursorCol = mainCursorCol.coerceIn(0, cols - 1)
            scrollTop = mainScrollTop.coerceIn(0, rows - 1)
            scrollBottom = mainScrollBottom.coerceIn(0, rows - 1)
            isAlternateBuffer = false
        }
    }

    private fun handleEscapeSequence(ch: Char) {
        wrapPending = false
        if (discardingOversizedCsi) {
            // Swallow the parameter/intermediate tail of an aborted
            // oversized CSI sequence; the first byte outside that range
            // resyncs and is processed as normal input.
            if (ch.code in 0x20..0x3F) return
            discardingOversizedCsi = false
            parsingEscape = false
            printCodePoint(ch.code)
            return
        }
        if (parsingString) {
            // DCS/APC/PM/SOS payload: consume until ST (ESC \\) or BEL so the
            // payload is never printed as text. Payload itself is discarded.
            when {
                ch == '\u0007' -> { parsingString = false; parsingEscape = false; stringEscSeen = false }
                ch == '\u001B' -> stringEscSeen = true
                stringEscSeen && ch == '\\' -> { parsingString = false; parsingEscape = false; stringEscSeen = false }
                else -> stringEscSeen = false
            }
            return
        }
        if (parsingOSC) {
            if (ch == '\u0007') { // BEL terminates OSC
                handleOsc()
                parsingOSC = false
                parsingEscape = false
                escBuffer.clear()
                return
            }
            if (ch == '\u001B') {
                oscEscSeen = true
                return
            }
            if (oscEscSeen && ch == '\\') { // ESC \ terminates OSC
                handleOsc()
                parsingOSC = false
                parsingEscape = false
                oscEscSeen = false
                escBuffer.clear()
                return
            }
            oscEscSeen = false
            if (escBuffer.length < 512) {
                escBuffer.append(ch)
            }
            return
        }

        if (parsingCharset) {
            parsingCharset = false
            parsingEscape = false
            escBuffer.clear()
            return
        }

        when {
            !parsingCSI && ch == '[' -> {
                parsingCSI = true
                escBuffer.append(ch)
            }
            !parsingCSI && ch == ']' -> {
                parsingOSC = true
                oscEscSeen = false
                escBuffer.clear()
            }
            !parsingCSI && (ch == '(' || ch == ')') -> {
                parsingCharset = true
            }
            !parsingCSI && (ch == 'P' || ch == 'X' || ch == '^' || ch == '_') -> {
                // DCS / SOS / PM / APC string sequence
                parsingString = true
                stringEscSeen = false
                escBuffer.clear()
            }
            parsingCSI && (ch.code in 0x40..0x7E) -> {
                escBuffer.append(ch)
                processCSI(escBuffer.toString())
                parsingEscape = false
                parsingCSI = false
                escBuffer.clear()
            }
            !parsingCSI && ch == 'c' -> {
                resetLocked()
                parsingEscape = false
            }
            !parsingCSI && ch == 'D' -> { // IND - Index
                newLine()
                parsingEscape = false
            }
            !parsingCSI && ch == 'E' -> { // NEL - Next Line
                cursorCol = 0
                newLine()
                parsingEscape = false
            }
            !parsingCSI && ch == 'M' -> { // RI - Reverse Index
                if (cursorRow == scrollTop) {
                    scrollDown()
                } else if (cursorRow > 0) {
                    cursorRow--
                }
                parsingEscape = false
            }
            !parsingCSI && ch == '=' -> { // Application keypad
                applicationKeypad = true
                parsingEscape = false
            }
            !parsingCSI && ch == '>' -> { // Normal keypad
                applicationKeypad = false
                parsingEscape = false
            }
            !parsingCSI && ch == '7' -> { // Save cursor
                savedCursorRow = cursorRow
                savedCursorCol = cursorCol
                parsingEscape = false
            }
            !parsingCSI && ch == '8' -> { // Restore cursor
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                parsingEscape = false
            }
            else -> {
                escBuffer.append(ch)
                // Bound the CSI parameter buffer: an unterminated sequence
                // must not grow without limit. Abort it and resync.
                if (escBuffer.length > 1024) {
                    // Abort and discard through the final byte so the tail
                    // of the sequence is not printed as text.
                    discardingOversizedCsi = true
                    parsingCSI = false
                    escBuffer.clear()
                } else if (escBuffer.length > 20 && !parsingCSI) {
                    parsingEscape = false
                    escBuffer.clear()
                }
            }
        }
    }

    private fun processCSI(seq: String) {
        wrapPending = false
        val inner = seq.substring(1, seq.length - 1)
        val cmd = seq.last()
        // Private sequences (CSI > / = / < ...) are not standard SGR/cursor
        // commands; interpreting them as such (e.g. modifyOtherKeys
        // CSI > 4 ; 2 m) corrupts attributes. Ignore them.
        if (inner.startsWith(">") || inner.startsWith("=") || inner.startsWith("<")) return
        val params = parseCsiParams(inner)

        fun p(i: Int, default: Int = 0): Int {
            val v = params.getOrNull(i) ?: default
            return if (v <= 0 && default > 0) default else v
        }

        when (cmd) {
            'A' -> {
                val count = max(1, p(0, 1))
                val minRow = if (cursorRow in scrollTop..scrollBottom) scrollTop else 0
                cursorRow = max(minRow, cursorRow - count)
            }
            'B' -> {
                val count = max(1, p(0, 1))
                val maxRow = if (cursorRow in scrollTop..scrollBottom) scrollBottom else rows - 1
                cursorRow = min(maxRow, cursorRow + count)
            }
            'C' -> cursorCol = min(cols - 1, cursorCol + max(1, p(0, 1)))
            'D' -> cursorCol = max(0, cursorCol - max(1, p(0, 1)))
            'E' -> { cursorRow = min(rows - 1, cursorRow + max(1, p(0, 1))); cursorCol = 0 }
            'F' -> { cursorRow = max(0, cursorRow - max(1, p(0, 1))); cursorCol = 0 }
            'G', '`' -> cursorCol = (p(0, 1) - 1).coerceIn(0, cols - 1) // HPA / CHA
            'd' -> cursorRow = (p(0, 1) - 1).coerceIn(0, rows - 1)      // VPA
            'H', 'f' -> {
                cursorRow = (p(0, 1) - 1).coerceIn(0, rows - 1)
                cursorCol = (p(1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> eraseDisplay(p(0, 0))
            'K' -> eraseLine(p(0, 0))
            'S' -> repeat(min(rows, max(1, p(0, 1)))) { scrollUp() }
            'T' -> repeat(min(rows, max(1, p(0, 1)))) { scrollDown() }
            'L' -> insertLines(max(1, p(0, 1)))
            'M' -> deleteLines(max(1, p(0, 1)))
            'P' -> deleteChars(max(1, p(0, 1)))
            '@' -> insertChars(max(1, p(0, 1)))
            'X' -> eraseChars(max(1, p(0, 1)))
            'r' -> { // DECSTBM - Set Top and Bottom Margins (1-based)
                val top = p(0, 1)
                val bottom = p(1, rows)
                if (top in 1..rows && bottom in 1..rows && top < bottom) {
                    scrollTop = top - 1
                    scrollBottom = bottom - 1
                } else {
                    scrollTop = 0
                    scrollBottom = rows - 1
                }
                // DECSTBM homes the cursor (origin mode is not implemented).
                cursorRow = 0
                cursorCol = 0
            }
            'm' -> processSGR(params)
            's' -> { savedCursorRow = cursorRow; savedCursorCol = cursorCol }
            'u' -> {
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
            }
            'n' -> {
                when (p(0, 0)) {
                    // Queued, not invoked: the caller holds the buffer lock
                    // and the response write to the PTY can block (chain9).
                    5 -> if (pendingResponses.size < MAX_PENDING_RESPONSES) pendingResponses.add("\u001B[0n".toByteArray(Charsets.UTF_8))
                    6 -> {
                        val r = cursorRow + 1
                        val c = cursorCol + 1
                        if (pendingResponses.size < MAX_PENDING_RESPONSES) pendingResponses.add("\u001B[$r;${c}R".toByteArray(Charsets.UTF_8))
                    }
                }
            }
            'h' -> {
                if (inner.startsWith("?")) {
                    val modes = inner.removePrefix("?").split(";").mapNotNull { it.toIntOrNull() }
                    for (mode in modes) {
                        when (mode) {
                            1 -> applicationCursorKeys = true
                            7 -> autoWrapMode = true
                            25 -> isCursorVisible = true
                            47, 1047, 1049 -> enterAlternateBuffer()
                            1000, 1002, 1003 -> mouseTrackingMode = mode
                            1004 -> focusReportingMode = true
                            1006 -> sgrMouseMode = true
                            1007 -> alternateScrollMode = true
                            1048 -> { savedCursorRow = cursorRow; savedCursorCol = cursorCol }
                            2004 -> bracketedPasteMode = true
                        }
                    }
                }
            }
            'l' -> {
                if (inner.startsWith("?")) {
                    val modes = inner.removePrefix("?").split(";").mapNotNull { it.toIntOrNull() }
                    for (mode in modes) {
                        when (mode) {
                            1 -> applicationCursorKeys = false
                            7 -> autoWrapMode = false
                            25 -> isCursorVisible = false
                            47, 1047, 1049 -> exitAlternateBuffer()
                            1000, 1002, 1003 -> if (mouseTrackingMode == mode) mouseTrackingMode = 0
                            1004 -> focusReportingMode = false
                            1006 -> sgrMouseMode = false
                            1007 -> alternateScrollMode = false
                            1048 -> {
                                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                            }
                            2004 -> bracketedPasteMode = false
                        }
                    }
                }
            }
            't', 'q' -> {
                // Window operations / cursor shape — safely ignore
            }
            else -> Log.v(TAG, "Unhandled CSI: $seq")
        }
    }

    /**
     * Parses CSI parameters, including colon sub-parameters used by SGR
     * truecolor (38:2::r:g:b and 38:2:r:g:b) which a plain ';' split would
     * turn into 0 (an attribute reset).
     */
    private fun parseCsiParams(inner: String): List<Int> {
        if (inner.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        for (segment in inner.removePrefix("?").split(";")) {
            if (!segment.contains(':')) {
                out.add(segment.toIntOrNull() ?: 0)
                continue
            }
            val parts = segment.split(":")
            val head = parts[0].toIntOrNull() ?: 0
            out.add(head)
            val rest = parts.drop(1)
            if ((head == 38 || head == 48) && rest.firstOrNull() == "2") {
                // 38:2:<colorspace>:r:g:b or 38:2:r:g:b
                val rgb = if (rest.size >= 5) rest.drop(2) else rest.drop(1)
                out.add(2)
                for (v in rgb.take(3)) out.add(v.toIntOrNull() ?: 0)
            } else {
                for (v in rest) out.add(v.toIntOrNull() ?: 0)
            }
        }
        return out
    }

    private fun processSGR(params: List<Int>) {
        if (params.isEmpty()) {
            currentFg = TerminalColors.DEFAULT_FG
            currentBg = TerminalColors.DEFAULT_BG
            currentAttr = 0
            return
        }
        var i = 0
        while (i < params.size) {
            when (val p = params[i]) {
                0 -> { currentFg = TerminalColors.DEFAULT_FG; currentBg = TerminalColors.DEFAULT_BG; currentAttr = 0 }
                1 -> currentAttr = currentAttr or 1  // bold
                2 -> currentAttr = currentAttr or 2  // dim
                3 -> currentAttr = currentAttr or 4  // italic
                4 -> currentAttr = currentAttr or 8  // underline
                7 -> currentAttr = currentAttr or 16 // reverse
                22 -> currentAttr = currentAttr and 1.inv() and 2.inv()
                23 -> currentAttr = currentAttr and 4.inv()
                24 -> currentAttr = currentAttr and 8.inv()
                27 -> currentAttr = currentAttr and 16.inv()
                in 30..37 -> currentFg = TerminalColors.ansi16(p - 30)
                38 -> {
                    if (params.getOrNull(i + 1) == 5 && i + 2 < params.size) {
                        currentFg = TerminalColors.color256(params[i + 2])
                        i += 2
                    } else if (params.getOrNull(i + 1) == 2 && i + 4 < params.size) {
                        currentFg = Color.rgb(params[i + 2].coerceIn(0, 255), params[i + 3].coerceIn(0, 255), params[i + 4].coerceIn(0, 255))
                        i += 4
                    }
                }
                39 -> currentFg = TerminalColors.DEFAULT_FG
                in 40..47 -> currentBg = TerminalColors.ansi16(p - 40)
                48 -> {
                    if (params.getOrNull(i + 1) == 5 && i + 2 < params.size) {
                        currentBg = TerminalColors.color256(params[i + 2])
                        i += 2
                    } else if (params.getOrNull(i + 1) == 2 && i + 4 < params.size) {
                        currentBg = Color.rgb(params[i + 2].coerceIn(0, 255), params[i + 3].coerceIn(0, 255), params[i + 4].coerceIn(0, 255))
                        i += 4
                    }
                }
                49 -> currentBg = TerminalColors.DEFAULT_BG
                in 90..97 -> currentFg = TerminalColors.ansi16(p - 90 + 8)
                in 100..107 -> currentBg = TerminalColors.ansi16(p - 100 + 8)
            }
            i++
        }
    }

    fun reset() {
        synchronized(this) { resetLocked() }
        flushPendingCallbacks()
    }

    private fun resetLocked() {
        exitAlternateBuffer()
        for (r in 0 until rows) clearLine(r)
        cursorRow = 0
        cursorCol = 0
        scrollTop = 0
        scrollBottom = rows - 1
        currentFg = TerminalColors.DEFAULT_FG
        currentBg = TerminalColors.DEFAULT_BG
        currentAttr = 0
        bracketedPasteMode = false
        isCursorVisible = true
        applicationCursorKeys = false
        applicationKeypad = false
        autoWrapMode = true
        mouseTrackingMode = 0
        sgrMouseMode = false
        focusReportingMode = false
        alternateScrollMode = false
        wrapPending = false
        history.clear()
        utf8Decoder.reset()
        pendingHistoryCleared = true
    }

    fun clearHistory() {
        synchronized(this) { history.clear() }
        onHistoryCleared?.invoke()
    }

    @Synchronized
    fun resize(newCols: Int, newRows: Int) {
        if (newCols <= 0 || newRows <= 0) return
        if (newCols == cols && newRows == rows) return

        for (line in history) {
            line.resizeCols(newCols)
        }

        val newScreen = Array(newRows) { CharArray(newCols) { ' ' } }
        val newFg = Array(newRows) { IntArray(newCols) { TerminalColors.DEFAULT_FG } }
        val newBg = Array(newRows) { IntArray(newCols) { TerminalColors.DEFAULT_BG } }
        val newAttr = Array(newRows) { IntArray(newCols) { 0 } }
        val newComb = Array(newRows) { HashMap<Int, String>() }

        if (newRows < rows) {
            val overflow = max(0, cursorRow - (newRows - 1))
            for (r in 0 until overflow) {
                if (r < screen.size && !isAlternateBuffer) {
                    val lineChars = CharArray(newCols) { ' ' }
                    val lineFg = IntArray(newCols) { TerminalColors.DEFAULT_FG }
                    val lineBg = IntArray(newCols) { TerminalColors.DEFAULT_BG }
                    val lineAttr = IntArray(newCols) { 0 }
                    val copyLen = min(cols, newCols)
                    System.arraycopy(screen[r], 0, lineChars, 0, copyLen)
                    System.arraycopy(fgColors[r], 0, lineFg, 0, copyLen)
                    System.arraycopy(bgColors[r], 0, lineBg, 0, copyLen)
                    System.arraycopy(attributes[r], 0, lineAttr, 0, copyLen)
                    val lineComb = HashMap<Int, String>()
                    for ((key, value) in combining[r]) {
                        if (key < newCols) lineComb[key] = value
                    }
                    val line = TerminalLine(lineChars, lineFg, lineBg, lineAttr, lineComb)
                    history.add(line)
                    trimHistoryOverflow()
                }
            }
            for (r in 0 until newRows) {
                val oldR = r + overflow
                if (oldR < screen.size) {
                    val copyCols = min(cols, newCols)
                    System.arraycopy(screen[oldR], 0, newScreen[r], 0, copyCols)
                    System.arraycopy(fgColors[oldR], 0, newFg[r], 0, copyCols)
                    System.arraycopy(bgColors[oldR], 0, newBg[r], 0, copyCols)
                    System.arraycopy(attributes[oldR], 0, newAttr[r], 0, copyCols)
                    for ((key, value) in combining[oldR]) {
                        if (key < newCols) newComb[r][key] = value
                    }
                }
            }
            cursorRow = (cursorRow - overflow).coerceIn(0, newRows - 1)
        } else {
            val copyRows = min(rows, newRows)
            val copyCols = min(cols, newCols)
            for (r in 0 until copyRows) {
                System.arraycopy(screen[r], 0, newScreen[r], 0, copyCols)
                System.arraycopy(fgColors[r], 0, newFg[r], 0, copyCols)
                System.arraycopy(bgColors[r], 0, newBg[r], 0, copyCols)
                System.arraycopy(attributes[r], 0, newAttr[r], 0, copyCols)
                for ((key, value) in combining[r]) {
                    if (key < newCols) newComb[r][key] = value
                }
            }
            cursorRow = cursorRow.coerceIn(0, newRows - 1)
        }

        // The saved main screen must follow the new size too: leaving it at
        // the old dimensions crashes on exitAlternateBuffer() after a
        // resize inside vim/nano/htop.
        mainScreen = mainScreen?.let { resizeCharGrid(it, newCols, newRows) }
        mainFg = mainFg?.let { resizeIntGrid(it, newCols, newRows, TerminalColors.DEFAULT_FG) }
        mainBg = mainBg?.let { resizeIntGrid(it, newCols, newRows, TerminalColors.DEFAULT_BG) }
        mainAttr = mainAttr?.let { resizeIntGrid(it, newCols, newRows, 0) }
        mainComb = mainComb?.let { old ->
            Array(newRows) { r ->
                val map = HashMap<Int, String>()
                if (r < old.size) for ((k, v) in old[r]) if (k < newCols) map[k] = v
                map
            }
        }
        mainCursorRow = mainCursorRow.coerceIn(0, newRows - 1)
        mainCursorCol = mainCursorCol.coerceIn(0, newCols - 1)
        mainScrollTop = mainScrollTop.coerceIn(0, newRows - 1)
        mainScrollBottom = mainScrollBottom.coerceIn(0, newRows - 1)
        if (mainScrollTop >= mainScrollBottom) { mainScrollTop = 0; mainScrollBottom = newRows - 1 }

        cols = newCols
        rows = newRows
        screen = newScreen
        fgColors = newFg
        bgColors = newBg
        attributes = newAttr
        combining = newComb

        cursorCol = cursorCol.coerceIn(0, cols - 1)
        savedCursorRow = savedCursorRow.coerceIn(0, rows - 1)
        savedCursorCol = savedCursorCol.coerceIn(0, cols - 1)
        scrollTop = scrollTop.coerceIn(0, rows - 1)
        scrollBottom = scrollBottom.coerceIn(0, rows - 1)
        if (scrollTop >= scrollBottom) { scrollTop = 0; scrollBottom = rows - 1 }
        wrapPending = false
    }

    private fun resizeCharGrid(old: Array<CharArray>, newCols: Int, newRows: Int): Array<CharArray> {
        val out = Array(newRows) { CharArray(newCols) { ' ' } }
        for (r in 0 until min(old.size, newRows)) {
            System.arraycopy(old[r], 0, out[r], 0, min(old[r].size, newCols))
        }
        return out
    }

    private fun resizeIntGrid(old: Array<IntArray>, newCols: Int, newRows: Int, fill: Int): Array<IntArray> {
        val out = Array(newRows) { IntArray(newCols) { fill } }
        for (r in 0 until min(old.size, newRows)) {
            System.arraycopy(old[r], 0, out[r], 0, min(old[r].size, newCols))
        }
        return out
    }

    @Synchronized
    fun getLine(absRow: Int): TerminalLine? {
        val hSize = history.size
        return when {
            absRow < 0 -> null
            absRow < hSize -> history[absRow]
            absRow < hSize + rows -> {
                val screenRow = absRow - hSize
                if (screenRow in 0 until rows) {
                    TerminalLine(screen[screenRow], fgColors[screenRow], bgColors[screenRow], attributes[screenRow], combining[screenRow])
                } else null
            }
            else -> null
        }
    }
}
