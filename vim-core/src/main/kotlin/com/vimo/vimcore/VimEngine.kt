package com.vimo.vimcore

class VimEngine(
    private var buffer: VimBuffer,
    private val host: VimHost = object : VimHost {},
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    var jkTimeoutMs: Long = 250L
    var tabStop: Int = 4
    var expandTab: Boolean = true

    private val undoManager = VimUndoManager()

    private var mode: VimMode = VimMode.NORMAL
    private var cursor: VimPos = VimPos(0, 0)
    private var desiredCol: Int = 0
    private var visualAnchor: VimPos? = null

    // Pending operator / count / multi-key state
    private var count1: StringBuilder = StringBuilder()
    private var pendingOperator: String? = null // "d", "c", "y", ">", "<", "gU", "gu", "g~"
    private var count2: StringBuilder = StringBuilder()
    private var pendingPrefix: String? = null // "g", "z", "r", "f", "F", "t", "T", "i", "a"

    // Last char-find for ; and ,
    private var lastFindChar: Char? = null
    private var lastFindForward: Boolean = true
    private var lastFindTill: Boolean = false

    // Command / search line
    private var commandPrefix: String = ""
    private var commandBuffer: StringBuilder = StringBuilder()
    private var commandVisualRange: Pair<Int, Int>? = null
    private var statusMessage: String = ""
    private var statusIsError: Boolean = false

    // Search state
    private var lastSearchPattern: String? = null
    private var lastSearchForward: Boolean = true
    private var searchHighlighted: Boolean = false
    private var cachedSearchMatches: List<SearchMatch> = emptyList()

    // Register (unnamed, synced with clipboard)
    private var unnamedRegister: VimRegisterEntry = VimRegisterEntry("")

    // Options
    private var relativeNumbers: Boolean = true
    private var wordWrap: Boolean = true

    // Insert mode helpers (jk escape & visual-block insert & dot-repeat recording)
    private var lastJInsertTimeMs: Long = -1L
    private var lastJInsertPos: VimPos? = null
    private var blockInsertContext: BlockInsertContext? = null

    private data class BlockInsertContext(
        val topLine: Int,
        val bottomLine: Int,
        val insertCol: Int,
        val appendAfter: Boolean,
        val typedText: StringBuilder = StringBuilder()
    )

    // Dot-repeat capture
    private var isReplayingDot: Boolean = false
    private var recordingKeys: MutableList<VimKey>? = null
    private var lastEditKeys: List<VimKey> = emptyList()

    val state: VimUiState
        get() = VimUiState(
            mode = mode,
            cursor = cursor,
            pendingKeys = buildPendingDisplay(),
            commandPrefix = commandPrefix,
            commandText = commandBuffer.toString(),
            statusMessage = statusMessage,
            isError = statusIsError,
            visualSelection = visualAnchor?.let {
                if (mode == VimMode.VISUAL_CHAR || mode == VimMode.VISUAL_LINE || mode == VimMode.VISUAL_BLOCK) {
                    VimVisualSelection(mode, it, cursor)
                } else null
            },
            searchPattern = lastSearchPattern,
            searchHighlighted = searchHighlighted,
            searchMatches = if (searchHighlighted) cachedSearchMatches else emptyList(),
            relativeNumbers = relativeNumbers,
            wordWrap = wordWrap
        )

    fun attachBuffer(newBuffer: VimBuffer, initialCursor: VimPos = VimPos(0, 0)) {
        buffer = newBuffer
        undoManager.clear()
        mode = VimMode.NORMAL
        visualAnchor = null
        clearPending()
        cursor = VimMotions.clampNormalPos(buffer, initialCursor)
        desiredCol = cursor.col
        statusMessage = ""
        statusIsError = false
        refreshSearchMatches()
    }

    fun setCursorFromTouch(pos: VimPos) {
        cursor = if (mode == VimMode.INSERT) {
            VimMotions.clampInsertPos(buffer, pos)
        } else {
            VimMotions.clampNormalPos(buffer, pos)
        }
        desiredCol = cursor.col
        lastJInsertTimeMs = -1L
    }

    fun setRelativeNumbers(enabled: Boolean) {
        relativeNumbers = enabled
    }

    fun setWordWrap(enabled: Boolean) {
        wordWrap = enabled
    }

    fun onKey(key: VimKey): VimUiState {
        statusMessage = ""
        statusIsError = false

        when (mode) {
            VimMode.NORMAL -> handleNormalKey(key)
            VimMode.INSERT -> handleInsertKey(key)
            VimMode.REPLACE -> handleReplaceKey(key)
            VimMode.VISUAL_CHAR, VimMode.VISUAL_LINE, VimMode.VISUAL_BLOCK -> handleVisualKey(key)
            VimMode.COMMAND, VimMode.SEARCH_FORWARD, VimMode.SEARCH_BACKWARD -> handleCommandLineKey(key)
        }
        return state
    }

    /** Convenience for Insert-mode bulk text commit from Android IME (e.g. swipe-typing a word). */
    fun onInsertCommitText(text: String): VimUiState {
        if (mode != VimMode.INSERT || text.isEmpty()) return state
        if (text.length == 1) {
            return onKey(VimKey.CharKey(text[0]))
        }
        lastJInsertTimeMs = -1L
        lastJInsertPos = null
        insertRawText(text)
        blockInsertContext?.typedText?.append(text)
        if (!isReplayingDot) {
            text.forEach { recordingKeys?.add(VimKey.CharKey(it)) }
        }
        refreshSearchMatches()
        return state
    }

    // ==================== NORMAL MODE ====================

    private fun handleNormalKey(key: VimKey) {
        if (key is VimKey.Special && key.key == SpecialKey.ESCAPE) {
            clearPending()
            recordingKeys = null
            return
        }

        // Dot repeat
        if (key is VimKey.CharKey && !key.ctrl && key.ch == '.' && pendingOperator == null && pendingPrefix == null) {
            val repeatCount = parseCount(count1)
            clearPending()
            replayLastEdit(repeatCount)
            return
        }

        // Undo / Redo
        if (pendingOperator == null && pendingPrefix == null && count1.isEmpty()) {
            if (key is VimKey.CharKey && !key.ctrl && key.ch == 'u') {
                val restored = undoManager.undo(buffer)
                if (restored != null) {
                    cursor = VimMotions.clampNormalPos(buffer, restored)
                    desiredCol = cursor.col
                    refreshSearchMatches()
                } else {
                    statusMessage = "Already at oldest change"
                }
                return
            }
            if (key is VimKey.CharKey && key.ctrl && (key.ch == 'r' || key.ch == 'R')) {
                val restored = undoManager.redo(buffer)
                if (restored != null) {
                    cursor = VimMotions.clampNormalPos(buffer, restored)
                    desiredCol = cursor.col
                    refreshSearchMatches()
                } else {
                    statusMessage = "Already at newest change"
                }
                return
            }
        }

        // Pending char argument for r / f / F / t / T
        if (pendingPrefix in listOf("r", "f", "F", "t", "T")) {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val prefix = pendingPrefix!!
            if (ch == null) {
                clearPending()
                return
            }
            val totalCount = effectiveCount()
            if (prefix == "r") {
                val op = pendingOperator
                clearPending()
                if (op == null) {
                    beginDotRecording(listOf(VimKey.CharKey('r'), key))
                    executeReplaceSingleChar(ch, totalCount)
                    finishDotRecording()
                }
                return
            }
            val forward = prefix == "f" || prefix == "t"
            val till = prefix == "t" || prefix == "T"
            lastFindChar = ch
            lastFindForward = forward
            lastFindTill = till
            val motion = VimMotions.findCharOnLine(buffer, cursor, ch, totalCount, forward, till)
            applyMotionOrOperator(motion, key)
            return
        }

        // Pending text object prefix ("i" or "a") when operator is active
        if (pendingPrefix == "i" || pendingPrefix == "a") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val inner = pendingPrefix == "i"
            if (ch == null) {
                clearPending()
                return
            }
            val op = pendingOperator
            recordingKeys?.add(key)
            val range = VimTextObjects.resolve(buffer, cursor, inner, ch)
            clearPending()
            if (op != null && range != null) {
                executeOperatorOnRange(op, range.start, range.endExclusive, range.linewise)
            } else {
                recordingKeys = null
            }
            return
        }

        // Pending 'g' prefix
        if (pendingPrefix == "g") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val totalCount = effectiveCount()
            when (ch) {
                'g' -> {
                    val targetLine = if (count1.isEmpty() && count2.isEmpty()) 0 else (totalCount - 1).coerceIn(0, buffer.lineCount - 1)
                    val target = VimPos(targetLine, VimMotions.firstNonBlankCol(buffer.getLine(targetLine)))
                    applyMotionOrOperator(MotionResult(target, linewise = true), key)
                }
                'e' -> applyMotionOrOperator(VimMotions.wordEndBackward(buffer, cursor, totalCount, bigWord = false), key)
                'E' -> applyMotionOrOperator(VimMotions.wordEndBackward(buffer, cursor, totalCount, bigWord = true), key)
                '_' -> {
                    val col = VimMotions.lastNonBlankCol(buffer.getLine(cursor.line))
                    applyMotionOrOperator(MotionResult(VimPos(cursor.line, col), inclusive = true), key)
                }
                'U', 'u', '~' -> {
                    val opStr = "g$ch"
                    if (pendingOperator == opStr) {
                        clearPending()
                        recordingKeys?.add(key)
                        executeLinewiseOperator(opStr, totalCount)
                        finishDotRecording()
                    } else if (pendingOperator == null) {
                        pendingPrefix = null
                        pendingOperator = opStr
                        beginDotRecording(listOf(VimKey.CharKey('g'), key))
                    } else {
                        clearPending()
                    }
                }
                else -> clearPending()
            }
            return
        }

        // Pending 'z' scroll prefix
        if (pendingPrefix == "z") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            clearPending()
            when (ch) {
                'z' -> host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.CENTER))
                't' -> host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.TOP))
                'b' -> host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.BOTTOM))
            }
            return
        }

        // Special keys in Normal mode
        if (key is VimKey.Special) {
            val totalCount = effectiveCount()
            when (key.key) {
                SpecialKey.LEFT, SpecialKey.BACKSPACE -> applyMotionOrOperator(VimMotions.moveLeft(buffer, cursor, totalCount), key)
                SpecialKey.RIGHT -> applyMotionOrOperator(VimMotions.moveRight(buffer, cursor, totalCount), key)
                SpecialKey.DOWN, SpecialKey.ENTER -> applyMotionOrOperator(VimMotions.moveDown(buffer, cursor, totalCount, desiredCol), key)
                SpecialKey.UP -> applyMotionOrOperator(VimMotions.moveUp(buffer, cursor, totalCount, desiredCol), key)
                SpecialKey.HOME -> applyMotionOrOperator(MotionResult(VimPos(cursor.line, 0)), key)
                SpecialKey.END -> {
                    val col = (buffer.getLineLength(cursor.line) - 1).coerceAtLeast(0)
                    applyMotionOrOperator(MotionResult(VimPos(cursor.line, col), inclusive = true), key)
                }
                SpecialKey.PAGE_DOWN -> {
                    val step = (host.getViewportLineCount() - 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveDown(buffer, cursor, step, desiredCol), key)
                }
                SpecialKey.PAGE_UP -> {
                    val step = (host.getViewportLineCount() - 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveUp(buffer, cursor, step, desiredCol), key)
                }
                else -> clearPending()
            }
            return
        }

        val ck = key as VimKey.CharKey

        // Ctrl combinations in Normal mode
        if (ck.ctrl) {
            val c = ck.ch.lowercaseChar()
            val totalCount = effectiveCount()
            when (c) {
                'v' -> {
                    clearPending()
                    mode = VimMode.VISUAL_BLOCK
                    visualAnchor = cursor
                }
                'd' -> {
                    val half = (host.getViewportLineCount() / 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveDown(buffer, cursor, half, desiredCol), key)
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.HALF_PAGE_DOWN))
                }
                'u' -> {
                    val half = (host.getViewportLineCount() / 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveUp(buffer, cursor, half, desiredCol), key)
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.HALF_PAGE_UP))
                }
                'f' -> {
                    val page = (host.getViewportLineCount() - 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveDown(buffer, cursor, page, desiredCol), key)
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.PAGE_DOWN))
                }
                'b' -> {
                    val page = (host.getViewportLineCount() - 2).coerceAtLeast(1) * totalCount
                    applyMotionOrOperator(VimMotions.moveUp(buffer, cursor, page, desiredCol), key)
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.PAGE_UP))
                }
                else -> clearPending()
            }
            return
        }

        val ch = ck.ch

        // Numeric count digits (0 is motion unless already accumulating a count)
        if (ch in '1'..'9' || (ch == '0' && ((pendingOperator == null && count1.isNotEmpty()) || (pendingOperator != null && count2.isNotEmpty())))) {
            if (pendingOperator == null) {
                count1.append(ch)
            } else {
                count2.append(ch)
                recordingKeys?.add(key)
            }
            return
        }

        // If operator is already pending, check doubled operator or text-object prefix
        if (pendingOperator != null) {
            val op = pendingOperator!!
            if ((op == "d" && ch == 'd') ||
                (op == "c" && ch == 'c') ||
                (op == "y" && ch == 'y') ||
                (op == ">" && ch == '>') ||
                (op == "<" && ch == '<')
            ) {
                val totalCount = effectiveCount()
                recordingKeys?.add(key)
                clearPending()
                executeLinewiseOperator(op, totalCount)
                if (op != "c") finishDotRecording()
                return
            }
            if (ch == 'i' || ch == 'a') {
                pendingPrefix = ch.toString()
                recordingKeys?.add(key)
                return
            }
        }

        val totalCount = effectiveCount()

        when (ch) {
            // Motions
            'h' -> applyMotionOrOperator(VimMotions.moveLeft(buffer, cursor, totalCount), key)
            'l' -> applyMotionOrOperator(VimMotions.moveRight(buffer, cursor, totalCount, allowPastEnd = pendingOperator != null), key)
            'j' -> applyMotionOrOperator(VimMotions.moveDown(buffer, cursor, totalCount, desiredCol), key)
            'k' -> applyMotionOrOperator(VimMotions.moveUp(buffer, cursor, totalCount, desiredCol), key)
            'w' -> applyMotionOrOperator(VimMotions.wordForward(buffer, cursor, totalCount, bigWord = false, forChangeOperator = pendingOperator == "c"), key)
            'W' -> applyMotionOrOperator(VimMotions.wordForward(buffer, cursor, totalCount, bigWord = true, forChangeOperator = pendingOperator == "c"), key)
            'e' -> applyMotionOrOperator(VimMotions.wordEnd(buffer, cursor, totalCount, bigWord = false), key)
            'E' -> applyMotionOrOperator(VimMotions.wordEnd(buffer, cursor, totalCount, bigWord = true), key)
            'b' -> applyMotionOrOperator(VimMotions.wordBackward(buffer, cursor, totalCount, bigWord = false), key)
            'B' -> applyMotionOrOperator(VimMotions.wordBackward(buffer, cursor, totalCount, bigWord = true), key)
            '0' -> applyMotionOrOperator(MotionResult(VimPos(cursor.line, 0)), key)
            '^' -> applyMotionOrOperator(MotionResult(VimPos(cursor.line, VimMotions.firstNonBlankCol(buffer.getLine(cursor.line)))), key)
            '$' -> {
                val targetLine = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                val len = buffer.getLineLength(targetLine)
                val col = if (pendingOperator != null) len else (len - 1).coerceAtLeast(0)
                applyMotionOrOperator(MotionResult(VimPos(targetLine, col), inclusive = pendingOperator == null), key)
            }
            'G' -> {
                val targetLine = if (count1.isEmpty() && count2.isEmpty()) {
                    (buffer.lineCount - 1).coerceAtLeast(0)
                } else {
                    (totalCount - 1).coerceIn(0, buffer.lineCount - 1)
                }
                val col = VimMotions.firstNonBlankCol(buffer.getLine(targetLine))
                applyMotionOrOperator(MotionResult(VimPos(targetLine, col), linewise = true), key)
            }
            '{' -> applyMotionOrOperator(VimMotions.paragraphBackward(buffer, cursor, totalCount), key)
            '}' -> applyMotionOrOperator(VimMotions.paragraphForward(buffer, cursor, totalCount), key)
            '%' -> applyMotionOrOperator(VimMotions.matchingBracket(buffer, cursor), key)
            'f', 'F', 't', 'T' -> {
                pendingPrefix = ch.toString()
                recordingKeys?.add(key)
            }
            ';', ',' -> {
                val fc = lastFindChar
                if (fc != null) {
                    val forward = if (ch == ';') lastFindForward else !lastFindForward
                    val motion = VimMotions.findCharOnLine(buffer, cursor, fc, totalCount, forward, lastFindTill)
                    applyMotionOrOperator(motion, key)
                } else {
                    clearPending()
                }
            }
            'g', 'z' -> {
                pendingPrefix = ch.toString()
                recordingKeys?.add(key)
            }

            // Operators
            'd', 'c', 'y', '>', '<' -> {
                pendingOperator = ch.toString()
                if (ch != 'y') {
                    val prefixKeys = mutableListOf<VimKey>()
                    count1.forEach { prefixKeys.add(VimKey.CharKey(it)) }
                    prefixKeys.add(key)
                    beginDotRecording(prefixKeys)
                }
            }

            // Visual modes
            'v' -> {
                clearPending()
                mode = VimMode.VISUAL_CHAR
                visualAnchor = cursor
            }
            'V' -> {
                clearPending()
                mode = VimMode.VISUAL_LINE
                visualAnchor = cursor
            }

            // Insert entries
            'i' -> {
                clearPending()
                enterInsertMode(cursor, listOf(key))
            }
            'I' -> {
                clearPending()
                val col = VimMotions.firstNonBlankCol(buffer.getLine(cursor.line))
                enterInsertMode(VimPos(cursor.line, col), listOf(key))
            }
            'a' -> {
                clearPending()
                val len = buffer.getLineLength(cursor.line)
                val col = if (len == 0) 0 else (cursor.col + 1).coerceAtMost(len)
                enterInsertMode(VimPos(cursor.line, col), listOf(key))
            }
            'A' -> {
                clearPending()
                val col = buffer.getLineLength(cursor.line)
                enterInsertMode(VimPos(cursor.line, col), listOf(key))
            }
            'o' -> {
                clearPending()
                beginDotRecording(listOf(key))
                undoManager.beginGroup(cursor)
                val indent = leadingIndent(buffer.getLine(cursor.line))
                val eol = VimPos(cursor.line, buffer.getLineLength(cursor.line))
                val newCursor = VimPos(cursor.line + 1, indent.length)
                undoManager.recordEdit(buffer, eol, eol, "\n$indent", newCursor)
                cursor = newCursor
                desiredCol = cursor.col
                mode = VimMode.INSERT
                refreshSearchMatches()
            }
            'O' -> {
                clearPending()
                beginDotRecording(listOf(key))
                undoManager.beginGroup(cursor)
                val indent = leadingIndent(buffer.getLine(cursor.line))
                val bol = VimPos(cursor.line, 0)
                val newCursor = VimPos(cursor.line, indent.length)
                undoManager.recordEdit(buffer, bol, bol, "$indent\n", newCursor)
                cursor = newCursor
                desiredCol = cursor.col
                mode = VimMode.INSERT
                refreshSearchMatches()
            }

            // Single-key edits
            'r' -> {
                pendingPrefix = "r"
            }
            'R' -> {
                clearPending()
                undoManager.beginGroup(cursor)
                mode = VimMode.REPLACE
            }
            'x' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                val lineLen = buffer.getLineLength(cursor.line)
                if (lineLen > 0) {
                    val endCol = (cursor.col + totalCount).coerceAtMost(lineLen)
                    executeOperatorOnRange("d", cursor, VimPos(cursor.line, endCol), linewise = false)
                }
                finishDotRecording()
            }
            'X' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                if (cursor.col > 0) {
                    val startCol = (cursor.col - totalCount).coerceAtLeast(0)
                    executeOperatorOnRange("d", VimPos(cursor.line, startCol), cursor, linewise = false)
                }
                finishDotRecording()
            }
            's' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                val lineLen = buffer.getLineLength(cursor.line)
                if (lineLen > 0) {
                    val endCol = (cursor.col + totalCount).coerceAtMost(lineLen)
                    executeOperatorOnRange("c", cursor, VimPos(cursor.line, endCol), linewise = false)
                } else {
                    enterInsertMode(cursor, listOf(key))
                }
            }
            'S' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                executeLinewiseOperator("c", totalCount)
            }
            'D' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                val endLine = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                val end = VimPos(endLine, buffer.getLineLength(endLine))
                executeOperatorOnRange("d", cursor, end, linewise = false)
                finishDotRecording()
            }
            'C' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                val endLine = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                val end = VimPos(endLine, buffer.getLineLength(endLine))
                executeOperatorOnRange("c", cursor, end, linewise = false)
            }
            'Y' -> {
                clearPending()
                executeLinewiseOperator("y", totalCount)
            }
            '~' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                val lineText = buffer.getLine(cursor.line)
                if (lineText.isNotEmpty()) {
                    val endCol = (cursor.col + totalCount).coerceAtMost(lineText.length)
                    val toggled = lineText.substring(cursor.col, endCol).map { toggleCase(it) }.joinToString("")
                    val newPos = VimMotions.clampNormalPos(buffer, VimPos(cursor.line, endCol))
                    undoManager.pushStandalone(cursor, newPos, { apply ->
                        apply(cursor, VimPos(cursor.line, endCol), toggled)
                    }, buffer)
                    cursor = newPos
                    desiredCol = cursor.col
                    refreshSearchMatches()
                }
                finishDotRecording()
            }
            'J' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                executeJoinLines(totalCount)
                finishDotRecording()
            }
            'p' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                executePaste(after = true, count = totalCount)
                finishDotRecording()
            }
            'P' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                executePaste(after = false, count = totalCount)
            }

            // Search & Command line
            '/' -> {
                clearPending()
                mode = VimMode.SEARCH_FORWARD
                commandPrefix = "/"
                commandBuffer.clear()
            }
            '?' -> {
                clearPending()
                mode = VimMode.SEARCH_BACKWARD
                commandPrefix = "?"
                commandBuffer.clear()
            }
            ':' -> {
                clearPending()
                mode = VimMode.COMMAND
                commandPrefix = ":"
                commandBuffer.clear()
                commandVisualRange = null
            }
            'n' -> {
                clearPending()
                repeatSearch(sameDirection = true, count = totalCount)
            }
            'N' -> {
                clearPending()
                repeatSearch(sameDirection = false, count = totalCount)
            }
            '*', '#' -> {
                clearPending()
                val word = VimSearch.wordUnderCursor(buffer, cursor)
                if (word != null) {
                    val pat = "\\b${Regex.escape(word)}\\b"
                    lastSearchPattern = pat
                    lastSearchForward = (ch == '*')
                    searchHighlighted = true
                    refreshSearchMatches()
                    val found = VimSearch.findNext(buffer, cursor, pat, forward = (ch == '*'))
                    if (found != null) {
                        cursor = found
                        desiredCol = cursor.col
                    } else {
                        statusMessage = "Pattern not found: $word"
                        statusIsError = true
                    }
                }
            }
            else -> clearPending()
        }
    }

    private fun applyMotionOrOperator(motion: MotionResult?, triggerKey: VimKey) {
        val op = pendingOperator
        if (motion == null) {
            clearPending()
            recordingKeys = null
            return
        }
        if (op == null) {
            clearPending()
            cursor = VimMotions.clampNormalPos(buffer, motion.target)
            if (motion.updateDesiredCol) desiredCol = cursor.col
            return
        }
        recordingKeys?.add(triggerKey)
        clearPending()

        val startPos = if (cursor <= motion.target) cursor else motion.target
        var endPos = if (cursor <= motion.target) motion.target else cursor
        if (motion.linewise) {
            executeOperatorOnRange(
                op,
                VimPos(startPos.line, 0),
                VimPos(endPos.line, buffer.getLineLength(endPos.line)),
                linewise = true
            )
        } else {
            if (motion.inclusive) {
                val len = buffer.getLineLength(endPos.line)
                endPos = VimPos(endPos.line, (endPos.col + 1).coerceAtMost(len))
            }
            executeOperatorOnRange(op, startPos, endPos, linewise = false)
        }
        if (op != "c") finishDotRecording()
    }

    private fun executeLinewiseOperator(op: String, count: Int) {
        val startLine = cursor.line
        val endLine = (startLine + count - 1).coerceAtMost(buffer.lineCount - 1)
        executeOperatorOnRange(
            op,
            VimPos(startLine, 0),
            VimPos(endLine, buffer.getLineLength(endLine)),
            linewise = true
        )
    }

    private fun executeOperatorOnRange(op: String, start: VimPos, endExclusive: VimPos, linewise: Boolean) {
        when (op) {
            "y" -> {
                val text = if (linewise) {
                    (start.line..endExclusive.line).joinToString("\n") { buffer.getLine(it) }
                } else {
                    buffer.getTextRange(start, endExclusive)
                }
                writeRegister(VimRegisterEntry(text, linewise = linewise))
                cursor = VimMotions.clampNormalPos(buffer, start)
                desiredCol = cursor.col
                val lineCount = endExclusive.line - start.line + 1
                if (linewise && lineCount > 1) {
                    statusMessage = "$lineCount lines yanked"
                }
            }
            "d" -> {
                if (linewise) {
                    val yanked = (start.line..endExclusive.line).joinToString("\n") { buffer.getLine(it) }
                    writeRegister(VimRegisterEntry(yanked, linewise = true))
                    deleteLineRange(start.line, endExclusive.line)
                } else {
                    val yanked = buffer.getTextRange(start, endExclusive)
                    writeRegister(VimRegisterEntry(yanked, linewise = false))
                    val afterCursor = VimPos(start.line, start.col)
                    undoManager.pushStandalone(cursor, afterCursor, { apply ->
                        apply(start, endExclusive, "")
                    }, buffer)
                    cursor = VimMotions.clampNormalPos(buffer, afterCursor)
                    desiredCol = cursor.col
                }
                refreshSearchMatches()
            }
            "c" -> {
                undoManager.beginGroup(cursor)
                if (linewise) {
                    val yanked = (start.line..endExclusive.line).joinToString("\n") { buffer.getLine(it) }
                    writeRegister(VimRegisterEntry(yanked, linewise = true))
                    val indent = leadingIndent(buffer.getLine(start.line))
                    val rangeStart = VimPos(start.line, 0)
                    val rangeEnd = VimPos(endExclusive.line, buffer.getLineLength(endExclusive.line))
                    val newCursor = VimPos(start.line, indent.length)
                    undoManager.recordEdit(buffer, rangeStart, rangeEnd, indent, newCursor)
                    cursor = newCursor
                } else {
                    val yanked = buffer.getTextRange(start, endExclusive)
                    writeRegister(VimRegisterEntry(yanked, linewise = false))
                    undoManager.recordEdit(buffer, start, endExclusive, "", start)
                    cursor = VimMotions.clampInsertPos(buffer, start)
                }
                desiredCol = cursor.col
                mode = VimMode.INSERT
                refreshSearchMatches()
            }
            ">" -> {
                val indentStr = if (expandTab) " ".repeat(tabStop) else "\t"
                val firstLine = start.line
                val lastLine = endExclusive.line
                undoManager.pushStandalone(cursor, cursor, { apply ->
                    for (l in firstLine..lastLine) {
                        if (buffer.getLineLength(l) > 0) {
                            apply(VimPos(l, 0), VimPos(l, 0), indentStr)
                        }
                    }
                }, buffer)
                cursor = VimPos(firstLine, VimMotions.firstNonBlankCol(buffer.getLine(firstLine)))
                desiredCol = cursor.col
                refreshSearchMatches()
            }
            "<" -> {
                val firstLine = start.line
                val lastLine = endExclusive.line
                undoManager.pushStandalone(cursor, cursor, { apply ->
                    for (l in firstLine..lastLine) {
                        val line = buffer.getLine(l)
                        val removeCount = when {
                            line.startsWith("\t") -> 1
                            else -> line.take(tabStop).takeWhile { it == ' ' }.length
                        }
                        if (removeCount > 0) {
                            apply(VimPos(l, 0), VimPos(l, removeCount), "")
                        }
                    }
                }, buffer)
                cursor = VimPos(firstLine, VimMotions.firstNonBlankCol(buffer.getLine(firstLine)))
                desiredCol = cursor.col
                refreshSearchMatches()
            }
            "gU", "gu", "g~" -> {
                val rangeStart = if (linewise) VimPos(start.line, 0) else start
                val rangeEnd = if (linewise) VimPos(endExclusive.line, buffer.getLineLength(endExclusive.line)) else endExclusive
                val oldText = buffer.getTextRange(rangeStart, rangeEnd)
                val newText = when (op) {
                    "gU" -> oldText.uppercase()
                    "gu" -> oldText.lowercase()
                    else -> oldText.map { toggleCase(it) }.joinToString("")
                }
                undoManager.pushStandalone(cursor, rangeStart, { apply ->
                    apply(rangeStart, rangeEnd, newText)
                }, buffer)
                cursor = VimMotions.clampNormalPos(buffer, rangeStart)
                desiredCol = cursor.col
                refreshSearchMatches()
            }
        }
    }

    private fun deleteLineRange(startLine: Int, endLine: Int) {
        val lastLineIdx = buffer.lineCount - 1
        val delStart: VimPos
        val delEnd: VimPos
        val targetLine: Int

        when {
            startLine == 0 && endLine >= lastLineIdx -> {
                delStart = VimPos(0, 0)
                delEnd = VimPos(lastLineIdx, buffer.getLineLength(lastLineIdx))
                targetLine = 0
            }
            endLine < lastLineIdx -> {
                delStart = VimPos(startLine, 0)
                delEnd = VimPos(endLine + 1, 0)
                targetLine = startLine
            }
            else -> {
                // Deleting through the last line, lines exist above
                delStart = VimPos(startLine - 1, buffer.getLineLength(startLine - 1))
                delEnd = VimPos(endLine, buffer.getLineLength(endLine))
                targetLine = startLine - 1
            }
        }
        val afterPos = VimPos(targetLine, 0)
        undoManager.pushStandalone(cursor, afterPos, { apply ->
            apply(delStart, delEnd, "")
        }, buffer)
        val clampedLine = targetLine.coerceIn(0, buffer.lineCount - 1)
        cursor = VimPos(clampedLine, VimMotions.firstNonBlankCol(buffer.getLine(clampedLine)))
        desiredCol = cursor.col
    }

    private fun executeReplaceSingleChar(ch: Char, count: Int) {
        val lineLen = buffer.getLineLength(cursor.line)
        if (cursor.col + count > lineLen) return
        val replacement = ch.toString().repeat(count)
        val endPos = VimPos(cursor.line, cursor.col + count)
        val newCursor = VimPos(cursor.line, cursor.col + count - 1)
        undoManager.pushStandalone(cursor, newCursor, { apply ->
            apply(cursor, endPos, replacement)
        }, buffer)
        cursor = newCursor
        desiredCol = cursor.col
        refreshSearchMatches()
    }

    private fun executeJoinLines(count: Int) {
        val joins = (if (count <= 1) 1 else count - 1)
        val targetEndLine = (cursor.line + joins).coerceAtMost(buffer.lineCount - 1)
        if (targetEndLine <= cursor.line) return

        val joined = StringBuilder(buffer.getLine(cursor.line))
        var joinCol = joined.length
        for (l in (cursor.line + 1)..targetEndLine) {
            val next = buffer.getLine(l).trimStart()
            if (joined.isNotEmpty() && !joined.last().isWhitespace() && next.isNotEmpty()) {
                joinCol = joined.length
                joined.append(' ')
            } else {
                joinCol = (joined.length - 1).coerceAtLeast(0)
            }
            joined.append(next)
        }
        val rangeStart = VimPos(cursor.line, 0)
        val rangeEnd = VimPos(targetEndLine, buffer.getLineLength(targetEndLine))
        val newCursor = VimPos(cursor.line, joinCol.coerceIn(0, (joined.length - 1).coerceAtLeast(0)))
        undoManager.pushStandalone(cursor, newCursor, { apply ->
            apply(rangeStart, rangeEnd, joined.toString())
        }, buffer)
        cursor = newCursor
        desiredCol = cursor.col
        refreshSearchMatches()
    }

    private fun executePaste(after: Boolean, count: Int) {
        val entry = readRegister()
        if (entry.text.isEmpty() && entry.blockLines == null) return

        if (entry.blockLines != null) {
            val block = entry.blockLines
            val baseCol = if (after) (cursor.col + 1) else cursor.col
            undoManager.pushStandalone(cursor, cursor, { apply ->
                // Ensure enough lines exist
                val neededLines = cursor.line + block.size - buffer.lineCount
                if (neededLines > 0) {
                    val last = buffer.lineCount - 1
                    val eof = VimPos(last, buffer.getLineLength(last))
                    apply(eof, eof, "\n".repeat(neededLines))
                }
                for (i in block.indices) {
                    val l = cursor.line + i
                    val len = buffer.getLineLength(l)
                    val pad = if (baseCol > len) " ".repeat(baseCol - len) else ""
                    val insPos = VimPos(l, baseCol.coerceAtMost(len))
                    apply(insPos, insPos, pad + block[i].repeat(count))
                }
            }, buffer)
            cursor = VimMotions.clampNormalPos(buffer, VimPos(cursor.line, baseCol))
            desiredCol = cursor.col
            refreshSearchMatches()
            return
        }

        if (entry.linewise) {
            val repeated = (1..count).joinToString("\n") { entry.text }
            if (after) {
                val eol = VimPos(cursor.line, buffer.getLineLength(cursor.line))
                val targetLine = cursor.line + 1
                undoManager.pushStandalone(cursor, VimPos(targetLine, 0), { apply ->
                    apply(eol, eol, "\n$repeated")
                }, buffer)
                cursor = VimPos(targetLine, VimMotions.firstNonBlankCol(buffer.getLine(targetLine)))
            } else {
                val bol = VimPos(cursor.line, 0)
                val targetLine = cursor.line
                undoManager.pushStandalone(cursor, VimPos(targetLine, 0), { apply ->
                    apply(bol, bol, "$repeated\n")
                }, buffer)
                cursor = VimPos(targetLine, VimMotions.firstNonBlankCol(buffer.getLine(targetLine)))
            }
            desiredCol = cursor.col
            refreshSearchMatches()
            return
        }

        val repeated = entry.text.repeat(count)
        val lineLen = buffer.getLineLength(cursor.line)
        val insertCol = if (after) {
            if (lineLen == 0) 0 else (cursor.col + 1).coerceAtMost(lineLen)
        } else {
            cursor.col.coerceAtMost(lineLen)
        }
        val insertPos = VimPos(cursor.line, insertCol)
        val endAfter = VimUndoManager.computeEndAfterInsert(insertPos, repeated)
        val finalCursor = if (endAfter.col > 0) VimPos(endAfter.line, endAfter.col - 1) else endAfter
        undoManager.pushStandalone(cursor, finalCursor, { apply ->
            apply(insertPos, insertPos, repeated)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, finalCursor)
        desiredCol = cursor.col
        refreshSearchMatches()
    }

    // ==================== INSERT MODE ====================

    private fun enterInsertMode(pos: VimPos, initialRecordKeys: List<VimKey>) {
        beginDotRecording(initialRecordKeys)
        undoManager.beginGroup(cursor)
        cursor = VimMotions.clampInsertPos(buffer, pos)
        desiredCol = cursor.col
        lastJInsertTimeMs = -1L
        lastJInsertPos = null
        mode = VimMode.INSERT
    }

    private fun handleInsertKey(key: VimKey) {
        if (!isReplayingDot) {
            recordingKeys?.add(key)
        }
        when (key) {
            is VimKey.Special -> {
                lastJInsertTimeMs = -1L
                lastJInsertPos = null
                when (key.key) {
                    SpecialKey.ESCAPE -> exitInsertMode()
                    SpecialKey.ENTER -> {
                        val indent = leadingIndent(buffer.getLine(cursor.line))
                        insertRawText("\n$indent")
                        blockInsertContext?.typedText?.append("\n$indent")
                    }
                    SpecialKey.BACKSPACE -> {
                        if (cursor.col > 0) {
                            val from = VimPos(cursor.line, cursor.col - 1)
                            undoManager.recordEdit(buffer, from, cursor, "", from)
                            cursor = from
                            desiredCol = cursor.col
                            blockInsertContext?.typedText?.let { if (it.isNotEmpty()) it.deleteCharAt(it.lastIndex) }
                        } else if (cursor.line > 0) {
                            val prevLine = cursor.line - 1
                            val prevLen = buffer.getLineLength(prevLine)
                            val from = VimPos(prevLine, prevLen)
                            undoManager.recordEdit(buffer, from, cursor, "", from)
                            cursor = from
                            desiredCol = cursor.col
                        }
                    }
                    SpecialKey.DELETE -> {
                        val lineLen = buffer.getLineLength(cursor.line)
                        if (cursor.col < lineLen) {
                            undoManager.recordEdit(buffer, cursor, VimPos(cursor.line, cursor.col + 1), "", cursor)
                        } else if (cursor.line < buffer.lineCount - 1) {
                            undoManager.recordEdit(buffer, cursor, VimPos(cursor.line + 1, 0), "", cursor)
                        }
                    }
                    SpecialKey.TAB -> {
                        val tabText = if (expandTab) " ".repeat(tabStop) else "\t"
                        insertRawText(tabText)
                        blockInsertContext?.typedText?.append(tabText)
                    }
                    SpecialKey.LEFT -> {
                        cursor = VimPos(cursor.line, (cursor.col - 1).coerceAtLeast(0))
                        desiredCol = cursor.col
                    }
                    SpecialKey.RIGHT -> {
                        cursor = VimPos(cursor.line, (cursor.col + 1).coerceAtMost(buffer.getLineLength(cursor.line)))
                        desiredCol = cursor.col
                    }
                    SpecialKey.UP -> {
                        val l = (cursor.line - 1).coerceAtLeast(0)
                        cursor = VimPos(l, desiredCol.coerceAtMost(buffer.getLineLength(l)))
                    }
                    SpecialKey.DOWN -> {
                        val l = (cursor.line + 1).coerceAtMost(buffer.lineCount - 1)
                        cursor = VimPos(l, desiredCol.coerceAtMost(buffer.getLineLength(l)))
                    }
                    SpecialKey.HOME -> {
                        cursor = VimPos(cursor.line, 0)
                        desiredCol = 0
                    }
                    SpecialKey.END -> {
                        cursor = VimPos(cursor.line, buffer.getLineLength(cursor.line))
                        desiredCol = cursor.col
                    }
                    else -> {}
                }
            }
            is VimKey.CharKey -> {
                if (key.ctrl) {
                    lastJInsertTimeMs = -1L
                    lastJInsertPos = null
                    when (key.ch.lowercaseChar()) {
                        '[', 'c' -> exitInsertMode()
                        'w' -> deleteWordBeforeCursorInInsert()
                        'u' -> {
                            val from = VimPos(cursor.line, 0)
                            undoManager.recordEdit(buffer, from, cursor, "", from)
                            cursor = from
                            desiredCol = 0
                        }
                        'h' -> handleInsertKey(VimKey.Special(SpecialKey.BACKSPACE))
                    }
                    return
                }

                // Hardcoded timed jk -> Esc
                val now = clockMs()
                if (!isReplayingDot &&
                    jkTimeoutMs > 0L &&
                    key.ch == 'k' &&
                    lastJInsertTimeMs >= 0L &&
                    (now - lastJInsertTimeMs) <= jkTimeoutMs &&
                    lastJInsertPos != null &&
                    cursor.line == lastJInsertPos!!.line &&
                    cursor.col == lastJInsertPos!!.col + 1 &&
                    cursor.col > 0 &&
                    buffer.getLine(cursor.line).getOrNull(cursor.col - 1) == 'j'
                ) {
                    // Delete the 'j' we just inserted and exit to Normal mode
                    val jPos = VimPos(cursor.line, cursor.col - 1)
                    undoManager.recordEdit(buffer, jPos, cursor, "", jPos)
                    cursor = jPos
                    blockInsertContext?.typedText?.let { if (it.isNotEmpty()) it.deleteCharAt(it.lastIndex) }
                    // Fix dot-recording so replay sees ESC instead of j, k
                    recordingKeys?.let { rec ->
                        if (rec.size >= 2) {
                            rec.removeAt(rec.lastIndex) // 'k'
                            rec.removeAt(rec.lastIndex) // 'j'
                            rec.add(VimKey.Special(SpecialKey.ESCAPE))
                        }
                    }
                    lastJInsertTimeMs = -1L
                    lastJInsertPos = null
                    exitInsertMode()
                    return
                }

                if (key.ch == 'j' && !isReplayingDot) {
                    lastJInsertTimeMs = now
                    lastJInsertPos = cursor
                } else {
                    lastJInsertTimeMs = -1L
                    lastJInsertPos = null
                }

                val str = key.ch.toString()
                insertRawText(str)
                blockInsertContext?.typedText?.append(str)
            }
        }
        refreshSearchMatches()
    }

    private fun deleteWordBeforeCursorInInsert() {
        if (cursor.col == 0) return
        val line = buffer.getLine(cursor.line)
        var i = cursor.col - 1
        while (i > 0 && line[i].isWhitespace()) i--
        val cls = VimMotions.charClass(line[i])
        while (i > 0 && VimMotions.charClass(line[i - 1]) == cls) i--
        val from = VimPos(cursor.line, i)
        undoManager.recordEdit(buffer, from, cursor, "", from)
        cursor = from
        desiredCol = cursor.col
    }

    private fun insertRawText(text: String) {
        val endAfter = VimUndoManager.computeEndAfterInsert(cursor, text)
        undoManager.recordEdit(buffer, cursor, cursor, text, endAfter)
        cursor = endAfter
        desiredCol = cursor.col
    }

    private fun exitInsertMode() {
        // Complete visual-block I / A replication across remaining lines
        val blk = blockInsertContext
        blockInsertContext = null
        if (blk != null && blk.typedText.isNotEmpty()) {
            val inserted = blk.typedText.toString()
            for (l in (blk.topLine + 1)..blk.bottomLine) {
                val len = buffer.getLineLength(l)
                if (!blk.appendAfter && len < blk.insertCol) continue
                val col = if (blk.appendAfter) {
                    if (len < blk.insertCol) {
                        val pad = " ".repeat(blk.insertCol - len)
                        val eol = VimPos(l, len)
                        undoManager.recordEdit(buffer, eol, eol, pad + inserted, VimPos(l, blk.insertCol))
                        continue
                    }
                    blk.insertCol
                } else {
                    blk.insertCol.coerceAtMost(len)
                }
                val pos = VimPos(l, col)
                undoManager.recordEdit(buffer, pos, pos, inserted, pos)
            }
            cursor = VimMotions.clampNormalPos(buffer, VimPos(blk.topLine, blk.insertCol))
        } else {
            val newCol = (cursor.col - 1).coerceAtLeast(0)
            cursor = VimMotions.clampNormalPos(buffer, VimPos(cursor.line, newCol))
        }
        desiredCol = cursor.col
        undoManager.endGroup(cursor)
        mode = VimMode.NORMAL
        lastJInsertTimeMs = -1L
        lastJInsertPos = null
        finishDotRecording()
        refreshSearchMatches()
    }

    // ==================== REPLACE MODE ====================

    private fun handleReplaceKey(key: VimKey) {
        when (key) {
            is VimKey.Special -> when (key.key) {
                SpecialKey.ESCAPE -> {
                    cursor = VimMotions.clampNormalPos(buffer, VimPos(cursor.line, (cursor.col - 1).coerceAtLeast(0)))
                    desiredCol = cursor.col
                    undoManager.endGroup(cursor)
                    mode = VimMode.NORMAL
                }
                SpecialKey.BACKSPACE -> {
                    if (cursor.col > 0) {
                        cursor = VimPos(cursor.line, cursor.col - 1)
                        desiredCol = cursor.col
                    }
                }
                SpecialKey.ENTER -> insertRawText("\n")
                else -> {}
            }
            is VimKey.CharKey -> {
                if (key.ctrl && (key.ch == '[' || key.ch == 'c')) {
                    handleReplaceKey(VimKey.Special(SpecialKey.ESCAPE))
                    return
                }
                val lineLen = buffer.getLineLength(cursor.line)
                val endPos = if (cursor.col < lineLen) VimPos(cursor.line, cursor.col + 1) else cursor
                val nextPos = VimPos(cursor.line, cursor.col + 1)
                undoManager.recordEdit(buffer, cursor, endPos, key.ch.toString(), nextPos)
                cursor = nextPos
                desiredCol = cursor.col
                refreshSearchMatches()
            }
        }
    }

    // ==================== VISUAL MODES ====================

    private fun handleVisualKey(key: VimKey) {
        if (key is VimKey.Special && key.key == SpecialKey.ESCAPE) {
            exitVisualMode()
            return
        }

        // Pending char argument in visual mode (f/F/t/T/r)
        if (pendingPrefix in listOf("r", "f", "F", "t", "T")) {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val prefix = pendingPrefix!!
            val totalCount = effectiveCount()
            clearPending()
            if (ch == null) return
            if (prefix == "r") {
                replaceVisualSelection(ch)
                return
            }
            val forward = prefix == "f" || prefix == "t"
            val till = prefix == "t" || prefix == "T"
            lastFindChar = ch
            lastFindForward = forward
            lastFindTill = till
            VimMotions.findCharOnLine(buffer, cursor, ch, totalCount, forward, till)?.let {
                cursor = VimMotions.clampNormalPos(buffer, it.target)
                desiredCol = cursor.col
            }
            return
        }

        // Pending text object in visual mode (viw, va", ...)
        if (pendingPrefix == "i" || pendingPrefix == "a") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val inner = pendingPrefix == "i"
            clearPending()
            if (ch == null) return
            VimTextObjects.resolve(buffer, cursor, inner, ch)?.let { range ->
                visualAnchor = range.start
                val endCol = if (range.endExclusive.col > 0) range.endExclusive.col - 1 else 0
                cursor = VimMotions.clampNormalPos(buffer, VimPos(range.endExclusive.line, endCol))
                desiredCol = cursor.col
            }
            return
        }

        if (pendingPrefix == "g") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val totalCount = effectiveCount()
            clearPending()
            when (ch) {
                'g' -> {
                    val l = if (count1.isEmpty()) 0 else (totalCount - 1).coerceIn(0, buffer.lineCount - 1)
                    cursor = VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))
                    desiredCol = cursor.col
                }
                'e' -> moveVisualCursor(VimMotions.wordEndBackward(buffer, cursor, totalCount, false))
                'E' -> moveVisualCursor(VimMotions.wordEndBackward(buffer, cursor, totalCount, true))
                else -> {}
            }
            return
        }

        if (key is VimKey.Special) {
            val totalCount = effectiveCount()
            clearPending()
            when (key.key) {
                SpecialKey.LEFT -> moveVisualCursor(VimMotions.moveLeft(buffer, cursor, totalCount))
                SpecialKey.RIGHT -> moveVisualCursor(VimMotions.moveRight(buffer, cursor, totalCount))
                SpecialKey.DOWN -> moveVisualCursor(VimMotions.moveDown(buffer, cursor, totalCount, desiredCol))
                SpecialKey.UP -> moveVisualCursor(VimMotions.moveUp(buffer, cursor, totalCount, desiredCol))
                SpecialKey.HOME -> moveVisualCursor(MotionResult(VimPos(cursor.line, 0)))
                SpecialKey.END -> moveVisualCursor(MotionResult(VimPos(cursor.line, (buffer.getLineLength(cursor.line) - 1).coerceAtLeast(0))))
                else -> {}
            }
            return
        }

        val ck = key as VimKey.CharKey
        if (ck.ctrl) {
            when (ck.ch.lowercaseChar()) {
                '[', 'c' -> exitVisualMode()
                'v' -> if (mode == VimMode.VISUAL_BLOCK) exitVisualMode() else mode = VimMode.VISUAL_BLOCK
                'd' -> {
                    val half = (host.getViewportLineCount() / 2).coerceAtLeast(1) * effectiveCount()
                    clearPending()
                    moveVisualCursor(VimMotions.moveDown(buffer, cursor, half, desiredCol))
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.HALF_PAGE_DOWN))
                }
                'u' -> {
                    val half = (host.getViewportLineCount() / 2).coerceAtLeast(1) * effectiveCount()
                    clearPending()
                    moveVisualCursor(VimMotions.moveUp(buffer, cursor, half, desiredCol))
                    host.onExAction(ExCommandAction.ScrollCommand(ScrollKind.HALF_PAGE_UP))
                }
            }
            return
        }

        val ch = ck.ch
        if (ch in '1'..'9' || (ch == '0' && count1.isNotEmpty())) {
            count1.append(ch)
            return
        }

        val totalCount = effectiveCount()
        when (ch) {
            // Switch visual modes
            'v' -> if (mode == VimMode.VISUAL_CHAR) exitVisualMode() else mode = VimMode.VISUAL_CHAR
            'V' -> if (mode == VimMode.VISUAL_LINE) exitVisualMode() else mode = VimMode.VISUAL_LINE
            'o' -> {
                val anc = visualAnchor ?: return
                visualAnchor = cursor
                cursor = anc
                desiredCol = cursor.col
            }

            // Text objects
            'i', 'a' -> {
                pendingPrefix = ch.toString()
            }
            'f', 'F', 't', 'T', 'r', 'g' -> {
                pendingPrefix = ch.toString()
            }

            // Motions
            'h' -> { clearPending(); moveVisualCursor(VimMotions.moveLeft(buffer, cursor, totalCount)) }
            'l' -> { clearPending(); moveVisualCursor(VimMotions.moveRight(buffer, cursor, totalCount)) }
            'j' -> { clearPending(); moveVisualCursor(VimMotions.moveDown(buffer, cursor, totalCount, desiredCol)) }
            'k' -> { clearPending(); moveVisualCursor(VimMotions.moveUp(buffer, cursor, totalCount, desiredCol)) }
            'w' -> { clearPending(); moveVisualCursor(VimMotions.wordForward(buffer, cursor, totalCount, false)) }
            'W' -> { clearPending(); moveVisualCursor(VimMotions.wordForward(buffer, cursor, totalCount, true)) }
            'e' -> { clearPending(); moveVisualCursor(VimMotions.wordEnd(buffer, cursor, totalCount, false)) }
            'E' -> { clearPending(); moveVisualCursor(VimMotions.wordEnd(buffer, cursor, totalCount, true)) }
            'b' -> { clearPending(); moveVisualCursor(VimMotions.wordBackward(buffer, cursor, totalCount, false)) }
            'B' -> { clearPending(); moveVisualCursor(VimMotions.wordBackward(buffer, cursor, totalCount, true)) }
            '0' -> { clearPending(); moveVisualCursor(MotionResult(VimPos(cursor.line, 0))) }
            '^' -> { clearPending(); moveVisualCursor(MotionResult(VimPos(cursor.line, VimMotions.firstNonBlankCol(buffer.getLine(cursor.line))))) }
            '$' -> { clearPending(); moveVisualCursor(MotionResult(VimPos(cursor.line, (buffer.getLineLength(cursor.line) - 1).coerceAtLeast(0)))) }
            'G' -> {
                val targetLine = if (count1.isEmpty()) buffer.lineCount - 1 else (totalCount - 1).coerceIn(0, buffer.lineCount - 1)
                clearPending()
                moveVisualCursor(MotionResult(VimPos(targetLine, VimMotions.firstNonBlankCol(buffer.getLine(targetLine)))))
            }
            '{' -> { clearPending(); moveVisualCursor(VimMotions.paragraphBackward(buffer, cursor, totalCount)) }
            '}' -> { clearPending(); moveVisualCursor(VimMotions.paragraphForward(buffer, cursor, totalCount)) }
            '%' -> { clearPending(); VimMotions.matchingBracket(buffer, cursor)?.let { moveVisualCursor(it) } }
            ';', ',' -> {
                clearPending()
                val fc = lastFindChar
                if (fc != null) {
                    val forward = if (ch == ';') lastFindForward else !lastFindForward
                    VimMotions.findCharOnLine(buffer, cursor, fc, totalCount, forward, lastFindTill)?.let { moveVisualCursor(it) }
                }
            }

            // Visual operators
            'd', 'x' -> { clearPending(); executeVisualDeleteOrYank(delete = true, change = false) }
            'c', 's' -> { clearPending(); executeVisualDeleteOrYank(delete = true, change = true) }
            'y' -> { clearPending(); executeVisualDeleteOrYank(delete = false, change = false) }
            '>', '<' -> {
                val sel = currentVisualSelection() ?: return
                clearPending()
                exitVisualMode()
                executeOperatorOnRange(ch.toString(), VimPos(sel.topLine, 0), VimPos(sel.bottomLine, buffer.getLineLength(sel.bottomLine)), linewise = true)
            }
            '~', 'u', 'U' -> {
                val op = when (ch) {
                    'u' -> "gu"
                    'U' -> "gU"
                    else -> "g~"
                }
                applyCaseToVisual(op)
            }
            'I', 'A' -> {
                if (mode == VimMode.VISUAL_BLOCK) {
                    val sel = currentVisualSelection() ?: return
                    val append = (ch == 'A')
                    val col = if (append) sel.rightCol + 1 else sel.leftCol
                    exitVisualMode()
                    undoManager.beginGroup(cursor)
                    val topLen = buffer.getLineLength(sel.topLine)
                    val startPos = if (append && col > topLen) {
                        val pad = " ".repeat(col - topLen)
                        val eol = VimPos(sel.topLine, topLen)
                        undoManager.recordEdit(buffer, eol, eol, pad, VimPos(sel.topLine, col))
                        VimPos(sel.topLine, col)
                    } else {
                        VimPos(sel.topLine, col.coerceAtMost(topLen))
                    }
                    blockInsertContext = BlockInsertContext(sel.topLine, sel.bottomLine, col, append)
                    cursor = startPos
                    desiredCol = cursor.col
                    mode = VimMode.INSERT
                }
            }
            ':' -> {
                val sel = currentVisualSelection()
                clearPending()
                exitVisualMode()
                mode = VimMode.COMMAND
                commandPrefix = ":"
                commandBuffer.clear()
                if (sel != null) {
                    commandVisualRange = sel.topLine to sel.bottomLine
                    commandBuffer.append("'<,'>")
                }
            }
            else -> clearPending()
        }
    }

    private fun moveVisualCursor(motion: MotionResult) {
        cursor = VimMotions.clampNormalPos(buffer, motion.target)
        if (motion.updateDesiredCol) desiredCol = cursor.col
    }

    private fun currentVisualSelection(): VimVisualSelection? {
        val anc = visualAnchor ?: return null
        return VimVisualSelection(mode, anc, cursor)
    }

    private fun exitVisualMode() {
        visualAnchor = null
        clearPending()
        mode = VimMode.NORMAL
        cursor = VimMotions.clampNormalPos(buffer, cursor)
        desiredCol = cursor.col
    }

    private fun executeVisualDeleteOrYank(delete: Boolean, change: Boolean) {
        val sel = currentVisualSelection() ?: return
        val activeMode = mode
        exitVisualMode()

        when (activeMode) {
            VimMode.VISUAL_LINE -> {
                val op = when {
                    change -> "c"
                    delete -> "d"
                    else -> "y"
                }
                executeOperatorOnRange(
                    op,
                    VimPos(sel.topLine, 0),
                    VimPos(sel.bottomLine, buffer.getLineLength(sel.bottomLine)),
                    linewise = true
                )
            }
            VimMode.VISUAL_CHAR -> {
                val endLen = buffer.getLineLength(sel.end.line)
                val endExcl = VimPos(sel.end.line, (sel.end.col + 1).coerceAtMost(endLen))
                val op = when {
                    change -> "c"
                    delete -> "d"
                    else -> "y"
                }
                executeOperatorOnRange(op, sel.start, endExcl, linewise = false)
            }
            VimMode.VISUAL_BLOCK -> {
                val blockLines = mutableListOf<String>()
                for (l in sel.topLine..sel.bottomLine) {
                    val line = buffer.getLine(l)
                    val s = sel.leftCol.coerceAtMost(line.length)
                    val e = (sel.rightCol + 1).coerceAtMost(line.length)
                    blockLines.add(if (s < e) line.substring(s, e) else "")
                }
                writeRegister(VimRegisterEntry(blockLines.joinToString("\n"), linewise = false, blockLines = blockLines))
                if (!delete) {
                    cursor = VimMotions.clampNormalPos(buffer, VimPos(sel.topLine, sel.leftCol))
                    desiredCol = cursor.col
                    return
                }

                if (change) {
                    undoManager.beginGroup(cursor)
                    for (l in sel.topLine..sel.bottomLine) {
                        val len = buffer.getLineLength(l)
                        val s = sel.leftCol.coerceAtMost(len)
                        val e = (sel.rightCol + 1).coerceAtMost(len)
                        if (s < e) {
                            undoManager.recordEdit(buffer, VimPos(l, s), VimPos(l, e), "", VimPos(l, s))
                        }
                    }
                    blockInsertContext = BlockInsertContext(sel.topLine, sel.bottomLine, sel.leftCol, appendAfter = false)
                    cursor = VimPos(sel.topLine, sel.leftCol.coerceAtMost(buffer.getLineLength(sel.topLine)))
                    desiredCol = cursor.col
                    mode = VimMode.INSERT
                } else {
                    val afterPos = VimPos(sel.topLine, sel.leftCol)
                    undoManager.pushStandalone(cursor, afterPos, { apply ->
                        for (l in sel.topLine..sel.bottomLine) {
                            val len = buffer.getLineLength(l)
                            val s = sel.leftCol.coerceAtMost(len)
                            val e = (sel.rightCol + 1).coerceAtMost(len)
                            if (s < e) {
                                apply(VimPos(l, s), VimPos(l, e), "")
                            }
                        }
                    }, buffer)
                    cursor = VimMotions.clampNormalPos(buffer, afterPos)
                    desiredCol = cursor.col
                }
                refreshSearchMatches()
            }
            else -> {}
        }
    }

    private fun replaceVisualSelection(ch: Char) {
        val sel = currentVisualSelection() ?: return
        val activeMode = mode
        exitVisualMode()
        undoManager.pushStandalone(cursor, sel.start, { apply ->
            when (activeMode) {
                VimMode.VISUAL_BLOCK -> {
                    for (l in sel.topLine..sel.bottomLine) {
                        val len = buffer.getLineLength(l)
                        val s = sel.leftCol.coerceAtMost(len)
                        val e = (sel.rightCol + 1).coerceAtMost(len)
                        if (s < e) {
                            apply(VimPos(l, s), VimPos(l, e), ch.toString().repeat(e - s))
                        }
                    }
                }
                VimMode.VISUAL_LINE -> {
                    for (l in sel.topLine..sel.bottomLine) {
                        val len = buffer.getLineLength(l)
                        if (len > 0) apply(VimPos(l, 0), VimPos(l, len), ch.toString().repeat(len))
                    }
                }
                else -> {
                    val endExcl = VimPos(sel.end.line, (sel.end.col + 1).coerceAtMost(buffer.getLineLength(sel.end.line)))
                    val old = buffer.getTextRange(sel.start, endExcl)
                    val rep = old.map { if (it == '\n') '\n' else ch }.joinToString("")
                    apply(sel.start, endExcl, rep)
                }
            }
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, sel.start)
        desiredCol = cursor.col
        refreshSearchMatches()
    }

    private fun applyCaseToVisual(op: String) {
        val sel = currentVisualSelection() ?: return
        val activeMode = mode
        exitVisualMode()
        when (activeMode) {
            VimMode.VISUAL_LINE -> executeOperatorOnRange(op, VimPos(sel.topLine, 0), VimPos(sel.bottomLine, buffer.getLineLength(sel.bottomLine)), linewise = true)
            VimMode.VISUAL_CHAR -> {
                val endExcl = VimPos(sel.end.line, (sel.end.col + 1).coerceAtMost(buffer.getLineLength(sel.end.line)))
                executeOperatorOnRange(op, sel.start, endExcl, linewise = false)
            }
            VimMode.VISUAL_BLOCK -> {
                undoManager.pushStandalone(cursor, VimPos(sel.topLine, sel.leftCol), { apply ->
                    for (l in sel.topLine..sel.bottomLine) {
                        val line = buffer.getLine(l)
                        val s = sel.leftCol.coerceAtMost(line.length)
                        val e = (sel.rightCol + 1).coerceAtMost(line.length)
                        if (s < e) {
                            val slice = line.substring(s, e)
                            val rep = when (op) {
                                "gU" -> slice.uppercase()
                                "gu" -> slice.lowercase()
                                else -> slice.map { toggleCase(it) }.joinToString("")
                            }
                            apply(VimPos(l, s), VimPos(l, e), rep)
                        }
                    }
                }, buffer)
                cursor = VimMotions.clampNormalPos(buffer, VimPos(sel.topLine, sel.leftCol))
                desiredCol = cursor.col
                refreshSearchMatches()
            }
            else -> {}
        }
    }

    // ==================== COMMAND LINE & SEARCH ====================

    private fun handleCommandLineKey(key: VimKey) {
        when (key) {
            is VimKey.Special -> when (key.key) {
                SpecialKey.ESCAPE -> {
                    mode = VimMode.NORMAL
                    commandPrefix = ""
                    commandBuffer.clear()
                }
                SpecialKey.BACKSPACE -> {
                    if (commandBuffer.isNotEmpty()) {
                        commandBuffer.deleteCharAt(commandBuffer.lastIndex)
                    } else {
                        mode = VimMode.NORMAL
                        commandPrefix = ""
                    }
                }
                SpecialKey.ENTER -> {
                    val cmd = commandBuffer.toString()
                    val activeMode = mode
                    mode = VimMode.NORMAL
                    commandPrefix = ""
                    commandBuffer.clear()
                    when (activeMode) {
                        VimMode.COMMAND -> executeExCommand(cmd)
                        VimMode.SEARCH_FORWARD -> executeSearch(cmd, forward = true)
                        VimMode.SEARCH_BACKWARD -> executeSearch(cmd, forward = false)
                        else -> {}
                    }
                }
                else -> {}
            }
            is VimKey.CharKey -> {
                if (key.ctrl && (key.ch == '[' || key.ch == 'c')) {
                    mode = VimMode.NORMAL
                    commandPrefix = ""
                    commandBuffer.clear()
                } else if (!key.ctrl) {
                    commandBuffer.append(key.ch)
                }
            }
        }
    }

    private fun executeSearch(pattern: String, forward: Boolean) {
        val pat = if (pattern.isEmpty()) (lastSearchPattern ?: return) else pattern
        lastSearchPattern = pat
        lastSearchForward = forward
        searchHighlighted = true
        refreshSearchMatches()
        val found = VimSearch.findNext(buffer, cursor, pat, forward = forward)
        if (found != null) {
            cursor = found
            desiredCol = cursor.col
        } else {
            statusMessage = "Pattern not found: $pat"
            statusIsError = true
        }
    }

    private fun repeatSearch(sameDirection: Boolean, count: Int) {
        val pat = lastSearchPattern ?: return
        val forward = if (sameDirection) lastSearchForward else !lastSearchForward
        searchHighlighted = true
        refreshSearchMatches()
        var pos = cursor
        repeat(count) {
            val found = VimSearch.findNext(buffer, pos, pat, forward = forward)
            if (found == null) {
                statusMessage = "Pattern not found: $pat"
                statusIsError = true
                return
            }
            pos = found
        }
        cursor = pos
        desiredCol = cursor.col
    }

    private fun executeExCommand(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return

        // Pure line number :<n>
        cmd.toIntOrNull()?.let { lineNum ->
            val target = (lineNum - 1).coerceIn(0, buffer.lineCount - 1)
            cursor = VimPos(target, VimMotions.firstNonBlankCol(buffer.getLine(target)))
            desiredCol = cursor.col
            return
        }

        // Substitute: [%|'<,'>]s/pat/rep/[flags]
        if (tryExecuteSubstitute(cmd)) return

        when {
            cmd == "w" -> host.onExAction(ExCommandAction.Save)
            cmd == "q" -> host.onExAction(ExCommandAction.Quit(force = false))
            cmd == "q!" -> host.onExAction(ExCommandAction.Quit(force = true))
            cmd == "wq" || cmd == "x" -> host.onExAction(ExCommandAction.SaveAndQuit)
            cmd == "noh" || cmd == "nohlsearch" -> {
                searchHighlighted = false
            }
            cmd.startsWith("e ") -> {
                val path = cmd.removePrefix("e ").trim()
                if (path.isNotEmpty()) host.onExAction(ExCommandAction.EditFile(path))
            }
            cmd.startsWith("set ") -> {
                handleSetOption(cmd.removePrefix("set ").trim())
            }
            else -> {
                statusMessage = "Not an editor command: $cmd"
                statusIsError = true
            }
        }
    }

    private fun handleSetOption(arg: String) {
        for (token in arg.split(Regex("\\s+"))) {
            when (token) {
                "rnu", "relativenumber" -> {
                    relativeNumbers = true
                    host.onExAction(ExCommandAction.SetOption("relativenumber", true))
                }
                "nornu", "norelativenumber" -> {
                    relativeNumbers = false
                    host.onExAction(ExCommandAction.SetOption("relativenumber", false))
                }
                "wrap" -> {
                    wordWrap = true
                    host.onExAction(ExCommandAction.SetOption("wrap", true))
                }
                "nowrap" -> {
                    wordWrap = false
                    host.onExAction(ExCommandAction.SetOption("wrap", false))
                }
                else -> {
                    statusMessage = "Unknown option: $token"
                    statusIsError = true
                }
            }
        }
    }

    private fun tryExecuteSubstitute(cmd: String): Boolean {
        val rangeAndRest = when {
            cmd.startsWith("%s") -> Triple(0, buffer.lineCount - 1, cmd.removePrefix("%s"))
            cmd.startsWith("'<,'>s") -> {
                val (s, e) = commandVisualRange ?: (cursor.line to cursor.line)
                Triple(s.coerceIn(0, buffer.lineCount - 1), e.coerceIn(0, buffer.lineCount - 1), cmd.removePrefix("'<,'>s"))
            }
            cmd.startsWith("s") && cmd.length > 1 && !cmd[1].isLetterOrDigit() -> {
                Triple(cursor.line, cursor.line, cmd.removePrefix("s"))
            }
            else -> return false
        }
        val (startLine, endLine, rest) = rangeAndRest
        if (rest.isEmpty()) return false
        val delim = rest[0]
        val parts = splitEscaped(rest.substring(1), delim)
        if (parts.size < 2) {
            statusMessage = "Invalid substitute syntax"
            statusIsError = true
            return true
        }
        val pattern = parts[0]
        val replacement = parts[1]
        val flags = parts.getOrElse(2) { "" }
        val global = 'g' in flags
        val ignoreCase = 'i' in flags

        val regex = try {
            if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
        } catch (e: Exception) {
            statusMessage = "Invalid regex: ${e.message}"
            statusIsError = true
            return true
        }

        var count = 0
        var lastChangedLine = startLine
        undoManager.pushStandalone(cursor, cursor, { apply ->
            for (l in startLine..endLine) {
                val line = buffer.getLine(l)
                val newLine = if (global) {
                    var lineMatches = 0
                    val res = regex.replace(line) {
                        lineMatches++
                        Regex.escapeReplacement(replacement)
                    }
                    count += lineMatches
                    res
                } else {
                    val m = regex.find(line)
                    if (m != null) {
                        count++
                        line.substring(0, m.range.first) + replacement + line.substring(m.range.last + 1)
                    } else line
                }
                if (newLine != line) {
                    apply(VimPos(l, 0), VimPos(l, line.length), newLine)
                    lastChangedLine = l
                }
            }
        }, buffer)

        if (count > 0) {
            cursor = VimPos(lastChangedLine, VimMotions.firstNonBlankCol(buffer.getLine(lastChangedLine)))
            desiredCol = cursor.col
            statusMessage = "$count substitution${if (count == 1) "" else "s"}"
            refreshSearchMatches()
        } else {
            statusMessage = "Pattern not found: $pattern"
            statusIsError = true
        }
        return true
    }

    private fun splitEscaped(text: String, delim: Char): List<String> {
        val result = mutableListOf<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] == delim) {
                sb.append(delim)
                i += 2
            } else if (c == delim) {
                result.add(sb.toString())
                sb.clear()
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        result.add(sb.toString())
        return result
    }

    // ==================== DOT REPEAT & HELPERS ====================

    private fun beginDotRecording(initial: List<VimKey>) {
        if (isReplayingDot) return
        recordingKeys = initial.toMutableList()
    }

    private fun finishDotRecording() {
        if (isReplayingDot) return
        val rec = recordingKeys
        recordingKeys = null
        if (rec != null && rec.isNotEmpty()) {
            lastEditKeys = rec.toList()
        }
    }

    private fun replayLastEdit(repeatCount: Int) {
        if (lastEditKeys.isEmpty()) return
        isReplayingDot = true
        try {
            repeat(repeatCount) {
                for (k in lastEditKeys) {
                    onKey(k)
                }
            }
        } finally {
            isReplayingDot = false
        }
    }

    private fun writeRegister(entry: VimRegisterEntry) {
        unnamedRegister = entry
        host.setClipboardText(entry.text)
    }

    private fun readRegister(): VimRegisterEntry {
        val clip = host.getClipboardText()
        if (clip != null && clip != unnamedRegister.text) {
            return VimRegisterEntry(clip, linewise = false)
        }
        return unnamedRegister
    }

    private fun refreshSearchMatches() {
        val pat = lastSearchPattern
        cachedSearchMatches = if (pat != null && searchHighlighted) {
            VimSearch.findAllMatches(buffer, pat)
        } else {
            emptyList()
        }
    }

    private fun effectiveCount(): Int {
        val c1 = parseCount(count1)
        val c2 = parseCount(count2)
        return (c1 * c2).coerceAtLeast(1)
    }

    private fun parseCount(sb: StringBuilder): Int =
        if (sb.isEmpty()) 1 else (sb.toString().toIntOrNull() ?: 1).coerceAtLeast(1)

    private fun countKeys(count: Int): List<VimKey> =
        if (count <= 1) emptyList() else count.toString().map { VimKey.CharKey(it) }

    private fun clearPending() {
        count1.clear()
        pendingOperator = null
        count2.clear()
        pendingPrefix = null
    }

    private fun buildPendingDisplay(): String {
        val sb = StringBuilder()
        sb.append(count1)
        pendingOperator?.let { sb.append(it) }
        sb.append(count2)
        pendingPrefix?.let { sb.append(it) }
        return sb.toString()
    }

    private fun leadingIndent(line: String): String =
        line.takeWhile { it == ' ' || it == '\t' }

    private fun toggleCase(c: Char): Char =
        if (c.isUpperCase()) c.lowercaseChar() else c.uppercaseChar()
}
