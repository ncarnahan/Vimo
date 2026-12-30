package com.vimo.vimcore

class VimEngine(
    private var buffer: VimBuffer,
    private val host: VimHost = object : VimHost {},
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    var jkTimeoutMs: Long = 250L
    var tabStop: Int = 4
    var expandTab: Boolean = true
    var textWidth: Int = 80

    private val undoManager = VimUndoManager()

    private var mode: VimMode = VimMode.NORMAL
    private var cursor: VimPos = VimPos(0, 0)
    private var desiredCol: Int = 0
    private var visualAnchor: VimPos? = null

    // Pending operator / count / multi-key state
    private var count1: StringBuilder = StringBuilder()
    private var pendingOperator: String? = null // "d", "c", "y", ">", "<", "gU", "gu", "g~"
    private var count2: StringBuilder = StringBuilder()
    private var pendingPrefix: String? = null // "g", "z", "r", "f", "F", "t", "T", "i", "a", "\""
    private var selectedRegister: Char? = null
    private var insertPendingCtrlR: Boolean = false

    // Last char-find for ; and ,
    private var lastFindChar: Char? = null
    private var lastFindForward: Boolean = true
    private var lastFindTill: Boolean = false

    // Command / search line & history & incsearch state
    private var commandPrefix: String = ""
    private var commandBuffer: StringBuilder = StringBuilder()
    private var commandVisualRange: Pair<Int, Int>? = null
    private var statusMessage: String = ""
    private var statusIsError: Boolean = false
    private val commandHistory: MutableList<String> = mutableListOf()
    private val searchHistory: MutableList<String> = mutableListOf()
    private var historyIndex: Int = -1
    private var historyDraft: String = ""
    private var searchOriginCursor: VimPos = VimPos(0, 0)
    private var prevSearchHighlighted: Boolean = false

    // Search state
    private var lastSearchPattern: String? = null
    private var lastSearchForward: Boolean = true
    private var searchHighlighted: Boolean = false
    private var cachedSearchMatches: List<SearchMatch> = emptyList()

    // Registers (unnamed, yank "0, named "a-"z)
    private var unnamedRegister: VimRegisterEntry = VimRegisterEntry("")
    private var yankRegister: VimRegisterEntry = VimRegisterEntry("")
    private val namedRegisters: MutableMap<Char, VimRegisterEntry> = mutableMapOf()

    // Marks, Jump List & Change List
    private val marks: MutableMap<Char, VimPos> = mutableMapOf()
    private var lastJumpMark: VimPos = VimPos(0, 0)
    private val jumpList: MutableList<VimPos> = mutableListOf()
    private var jumpIndex: Int = 0
    private val changeList: MutableList<VimPos> = mutableListOf()
    private var changeIndex: Int = 0

    // Options
    private var relativeNumbers: Boolean = true
    private var wordWrap: Boolean = true

    // Insert mode helpers (jk escape, visual-block insert, counted insert, Ctrl-o, gi)
    private var lastJInsertTimeMs: Long = -1L
    private var lastJInsertPos: VimPos? = null
    private var lastInsertExitPos: VimPos = VimPos(0, 0)
    private var insertRepeatCount: Int = 1
    private var insertRepeatLinewise: Boolean = false
    private var insertSessionTyped: StringBuilder = StringBuilder()
    private var insertOneNormalPending: Boolean = false
    private var blockInsertContext: BlockInsertContext? = null

    // Last visual selection for gv & visual dot-repeat
    private var lastVisualSelection: VimVisualSelection? = null
    private var lastVisualRepeat: VisualRepeatRecord? = null

    private data class VisualRepeatRecord(
        val mode: VimMode,
        val lineSpan: Int,
        val colSpan: Int,
        val op: String,
        val argChar: Char? = null
    )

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

    // Macro recording & playback
    private val macroRegisters: MutableMap<Char, List<VimKey>> = mutableMapOf()
    private var recordingMacroReg: Char? = null
    private var recordingMacroAppend: Boolean = false
    private var activeMacroKeys: MutableList<VimKey>? = null
    private var lastPlayedMacroReg: Char? = null
    private var macroPlaybackDepth: Int = 0
    private var macroStepBudget: Int = 0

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
            wordWrap = wordWrap,
            recordingMacro = recordingMacroReg?.lowercaseChar()
        )

    fun attachBuffer(newBuffer: VimBuffer, initialCursor: VimPos = VimPos(0, 0)) {
        buffer = newBuffer
        undoManager.clear()
        marks.clear()
        jumpList.clear()
        jumpIndex = 0
        changeList.clear()
        changeIndex = 0
        mode = VimMode.NORMAL
        visualAnchor = null
        clearPending()
        cursor = VimMotions.clampNormalPos(buffer, initialCursor)
        lastJumpMark = cursor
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

    fun setVisualSelectionFromTouch(start: VimPos, endExclusive: VimPos) {
        if (mode == VimMode.INSERT) return
        val s = VimMotions.clampNormalPos(buffer, start)
        val eLine = endExclusive.line.coerceIn(0, (buffer.lineCount - 1).coerceAtLeast(0))
        val eCol = if (endExclusive.col > 0) endExclusive.col - 1 else 0
        val e = VimMotions.clampNormalPos(buffer, VimPos(eLine, eCol))
        mode = VimMode.VISUAL_CHAR
        visualAnchor = s
        cursor = e
        desiredCol = cursor.col
        clearPending()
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

        // Ctrl+Tab / Ctrl+Shift+Tab switch open buffers/tabs across Normal, Insert & Visual modes
        if (key is VimKey.Special && key.key == SpecialKey.TAB && key.ctrl) {
            host.onExAction(if (key.shift) ExCommandAction.PrevBuffer else ExCommandAction.NextBuffer)
            return state
        }

        // Stop macro recording if 'q' is pressed cleanly in Normal mode
        if (recordingMacroReg != null &&
            mode == VimMode.NORMAL &&
            pendingOperator == null &&
            pendingPrefix == null &&
            key is VimKey.CharKey &&
            !key.ctrl &&
            key.ch == 'q'
        ) {
            stopMacroRecording()
            return state
        }

        // Capture key into active macro buffer (when not replaying a nested macro)
        if (recordingMacroReg != null && macroPlaybackDepth == 0) {
            activeMacroKeys?.add(key)
        }

        when (mode) {
            VimMode.NORMAL -> {
                handleNormalKey(key)
                if (insertOneNormalPending &&
                    mode == VimMode.NORMAL &&
                    pendingOperator == null &&
                    pendingPrefix == null &&
                    count1.isEmpty() &&
                    count2.isEmpty() &&
                    selectedRegister == null
                ) {
                    insertOneNormalPending = false
                    mode = VimMode.INSERT
                    undoManager.beginGroup(cursor)
                }
            }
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
        insertSessionTyped.append(text)
        if (!isReplayingDot) {
            text.forEach { recordingKeys?.add(VimKey.CharKey(it)) }
        }
        if (recordingMacroReg != null && macroPlaybackDepth == 0) {
            text.forEach { activeMacroKeys?.add(VimKey.CharKey(it)) }
        }
        refreshSearchMatches()
        return state
    }

    /**
     * Replaces [start, end) with [replacement] inside the active Insert undo group.
     * Used by Android IME post-correction (Gboard replaceText / setComposingRegion / suggestion tap).
     */
    fun onInsertReplaceRange(
        start: VimPos,
        end: VimPos,
        replacement: String,
        newCursor: VimPos? = null
    ): VimUiState {
        if (mode != VimMode.INSERT) return state
        lastJInsertTimeMs = -1L
        lastJInsertPos = null
        val from = VimMotions.clampInsertPos(buffer, if (start <= end) start else end)
        val to = VimMotions.clampInsertPos(buffer, if (start <= end) end else start)
        val endAfter = VimUndoManager.computeEndAfterInsert(from, replacement)
        val targetCursor = newCursor?.let { VimMotions.clampInsertPos(buffer, it) } ?: endAfter
        undoManager.recordEdit(buffer, from, to, replacement, targetCursor)
        cursor = targetCursor
        desiredCol = cursor.col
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

        // Pending macro record register after 'q'
        if (pendingPrefix == "q") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            clearPending()
            if (ch != null && (ch in 'a'..'z' || ch in 'A'..'Z')) {
                recordingMacroReg = ch
                recordingMacroAppend = ch in 'A'..'Z'
                activeMacroKeys = mutableListOf()
            }
            return
        }

        // Pending macro playback register after '@'
        if (pendingPrefix == "@") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val repeatCount = effectiveCount()
            clearPending()
            if (ch != null) {
                val targetReg = when {
                    ch == '@' -> lastPlayedMacroReg
                    ch in 'a'..'z' || ch in 'A'..'Z' -> ch.lowercaseChar()
                    else -> null
                }
                if (targetReg != null) {
                    replayMacro(targetReg, repeatCount)
                }
            }
            return
        }

        // Pending mark set after 'm'
        if (pendingPrefix == "m") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            clearPending()
            if (ch != null && ch in 'a'..'z') {
                marks[ch] = cursor
            }
            return
        }

        // Pending mark jump after '\'' or '`'
        if (pendingPrefix == "'" || pendingPrefix == "`") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val linewiseMark = pendingPrefix == "'"
            if (ch == null) {
                clearPending()
                return
            }
            val targetRaw = resolveMark(ch)
            if (targetRaw == null) {
                clearPending()
                statusMessage = "Mark not set: $ch"
                statusIsError = true
                return
            }
            val clamped = VimMotions.clampNormalPos(buffer, targetRaw)
            val dest = if (linewiseMark) {
                VimPos(clamped.line, VimMotions.firstNonBlankCol(buffer.getLine(clamped.line)))
            } else {
                clamped
            }
            if (pendingOperator == null) {
                recordJump(cursor)
            }
            applyMotionOrOperator(MotionResult(dest, inclusive = !linewiseMark, linewise = linewiseMark), key)
            return
        }

        // Pending register argument after '"'
        if (pendingPrefix == "\"") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            pendingPrefix = null
            if (ch != null && isValidRegisterName(ch)) {
                selectedRegister = ch
                recordingKeys?.add(key)
            } else {
                clearPending()
            }
            return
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
            val reg = selectedRegister
            recordingKeys?.add(key)
            val range = VimTextObjects.resolve(buffer, cursor, inner, ch)
            clearPending()
            if (op != null && range != null) {
                executeOperatorOnRange(op, range.start, range.endExclusive, range.linewise, explicitReg = reg)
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
                    if (pendingOperator == null) recordJump(cursor)
                    applyMotionOrOperator(MotionResult(target, linewise = true), key)
                }
                'e' -> applyMotionOrOperator(VimMotions.wordEndBackward(buffer, cursor, totalCount, bigWord = false), key)
                'E' -> applyMotionOrOperator(VimMotions.wordEndBackward(buffer, cursor, totalCount, bigWord = true), key)
                '_' -> {
                    val col = VimMotions.lastNonBlankCol(buffer.getLine(cursor.line))
                    applyMotionOrOperator(MotionResult(VimPos(cursor.line, col), inclusive = true), key)
                }
                'j' -> {
                    val target = host.moveDisplayLine(cursor, totalCount, desiredCol)
                        ?: VimMotions.moveDown(buffer, cursor, totalCount, desiredCol).target
                    applyMotionOrOperator(MotionResult(target, inclusive = false, linewise = false, updateDesiredCol = false), key)
                }
                'k' -> {
                    val target = host.moveDisplayLine(cursor, -totalCount, desiredCol)
                        ?: VimMotions.moveUp(buffer, cursor, totalCount, desiredCol).target
                    applyMotionOrOperator(MotionResult(target, inclusive = false, linewise = false, updateDesiredCol = false), key)
                }
                '0' -> {
                    val target = host.displayLineStart(cursor) ?: VimPos(cursor.line, 0)
                    applyMotionOrOperator(MotionResult(target, inclusive = false), key)
                }
                '$' -> {
                    val fallback = VimPos(cursor.line, (buffer.getLineLength(cursor.line) - 1).coerceAtLeast(0))
                    val target = host.displayLineEnd(cursor) ?: fallback
                    applyMotionOrOperator(MotionResult(target, inclusive = true), key)
                }
                ';' -> {
                    clearPending()
                    stepChangeList(-totalCount)
                }
                ',' -> {
                    clearPending()
                    stepChangeList(totalCount)
                }
                'U', 'u', '~', 'q' -> {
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
                'v' -> {
                    clearPending()
                    lastVisualSelection?.let { prev ->
                        mode = prev.mode
                        visualAnchor = VimMotions.clampNormalPos(buffer, prev.anchor)
                        cursor = VimMotions.clampNormalPos(buffer, prev.cursor)
                        desiredCol = cursor.col
                    }
                }
                'i' -> {
                    clearPending()
                    val pos = VimMotions.clampInsertPos(buffer, lastInsertExitPos)
                    enterInsertMode(pos, listOf(VimKey.CharKey('g'), key), repeatCount = totalCount)
                }
                'J' -> {
                    clearPending()
                    beginDotRecording(countKeys(totalCount) + listOf(VimKey.CharKey('g'), key))
                    executeJoinLines(totalCount, preserveSpaces = true)
                    finishDotRecording()
                }
                'p' -> {
                    val reg = selectedRegister
                    clearPending()
                    beginDotRecording(regKeys(reg) + countKeys(totalCount) + listOf(VimKey.CharKey('g'), key))
                    executePaste(after = true, count = totalCount, explicitReg = reg, cursorAfter = true)
                    finishDotRecording()
                }
                'P' -> {
                    val reg = selectedRegister
                    clearPending()
                    beginDotRecording(regKeys(reg) + countKeys(totalCount) + listOf(VimKey.CharKey('g'), key))
                    executePaste(after = false, count = totalCount, explicitReg = reg, cursorAfter = true)
                    finishDotRecording()
                }
                else -> clearPending()
            }
            return
        }

        // Pending '[' / ']' bracket/section jumps ([[, ]], [{, ]})
        if (pendingPrefix == "[" || pendingPrefix == "]") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val prefix = pendingPrefix!!
            val totalCount = effectiveCount()
            when {
                prefix == "[" && ch == '[' -> {
                    if (pendingOperator == null) recordJump(cursor)
                    applyMotionOrOperator(VimMotions.sectionJump(buffer, cursor, totalCount, forward = false), key)
                }
                prefix == "]" && ch == ']' -> {
                    if (pendingOperator == null) recordJump(cursor)
                    applyMotionOrOperator(VimMotions.sectionJump(buffer, cursor, totalCount, forward = true), key)
                }
                prefix == "[" && ch == '{' -> {
                    val m = VimMotions.unmatchedBraceJump(buffer, cursor, totalCount, forward = false)
                    if (m != null && pendingOperator == null) recordJump(cursor)
                    applyMotionOrOperator(m, key)
                }
                prefix == "]" && ch == '}' -> {
                    val m = VimMotions.unmatchedBraceJump(buffer, cursor, totalCount, forward = true)
                    if (m != null && pendingOperator == null) recordJump(cursor)
                    applyMotionOrOperator(m, key)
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
                'a' -> {
                    clearPending()
                    beginDotRecording(countKeys(totalCount) + key)
                    executeIncrementNumber(delta = totalCount)
                    finishDotRecording()
                }
                'x' -> {
                    clearPending()
                    beginDotRecording(countKeys(totalCount) + key)
                    executeIncrementNumber(delta = -totalCount)
                    finishDotRecording()
                }
                'v' -> {
                    clearPending()
                    mode = VimMode.VISUAL_BLOCK
                    visualAnchor = cursor
                }
                'o' -> {
                    clearPending()
                    stepJumpList(-totalCount)
                }
                'i' -> {
                    clearPending()
                    stepJumpList(totalCount)
                }
                'p' -> {
                    clearPending()
                    host.onExAction(ExCommandAction.QuickOpen)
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
                (op == "<" && ch == '<') ||
                (op == "=" && ch == '=') ||
                (op == "gq" && ch == 'q')
            ) {
                val totalCount = effectiveCount()
                val reg = selectedRegister
                recordingKeys?.add(key)
                clearPending()
                executeLinewiseOperator(op, totalCount, explicitReg = reg)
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
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(MotionResult(VimPos(targetLine, col), linewise = true), key)
            }
            '{' -> {
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(VimMotions.paragraphBackward(buffer, cursor, totalCount), key)
            }
            '}' -> {
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(VimMotions.paragraphForward(buffer, cursor, totalCount), key)
            }
            '%' -> {
                val m = VimMotions.matchingBracket(buffer, cursor)
                if (m != null && pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(m, key)
            }
            '(' -> {
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(VimMotions.sentenceBackward(buffer, cursor, totalCount), key)
            }
            ')' -> {
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(VimMotions.sentenceForward(buffer, cursor, totalCount), key)
            }
            '+' -> {
                val l = (cursor.line + totalCount).coerceAtMost(buffer.lineCount - 1)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            '-' -> {
                val l = (cursor.line - totalCount).coerceAtLeast(0)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            '_' -> {
                val l = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            'H' -> {
                val first = host.getViewportFirstLine().coerceIn(0, buffer.lineCount - 1)
                val last = host.getViewportLastLine().coerceIn(first, buffer.lineCount - 1)
                val l = (first + totalCount - 1).coerceIn(first, last)
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            'M' -> {
                val first = host.getViewportFirstLine().coerceIn(0, buffer.lineCount - 1)
                val last = host.getViewportLastLine().coerceIn(first, buffer.lineCount - 1)
                val l = (first + last) / 2
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            'L' -> {
                val first = host.getViewportFirstLine().coerceIn(0, buffer.lineCount - 1)
                val last = host.getViewportLastLine().coerceIn(first, buffer.lineCount - 1)
                val l = (last - (totalCount - 1)).coerceIn(first, last)
                if (pendingOperator == null) recordJump(cursor)
                applyMotionOrOperator(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l))), linewise = true), key)
            }
            '[', ']' -> {
                pendingPrefix = ch.toString()
                recordingKeys?.add(key)
            }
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
            '"' -> {
                pendingPrefix = "\""
                recordingKeys?.add(key)
            }
            'q' -> {
                clearPending()
                pendingPrefix = "q"
            }
            '@' -> {
                pendingPrefix = "@"
            }
            'm' -> {
                clearPending()
                pendingPrefix = "m"
            }
            '\'', '`' -> {
                pendingPrefix = ch.toString()
                recordingKeys?.add(key)
            }

            // Operators
            'd', 'c', 'y', '>', '<', '=' -> {
                pendingOperator = ch.toString()
                if (ch != 'y') {
                    val prefixKeys = mutableListOf<VimKey>()
                    selectedRegister?.let { r ->
                        prefixKeys.add(VimKey.CharKey('"'))
                        prefixKeys.add(VimKey.CharKey(r))
                    }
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
                enterInsertMode(cursor, countKeys(totalCount) + key, repeatCount = totalCount)
            }
            'I' -> {
                clearPending()
                val col = VimMotions.firstNonBlankCol(buffer.getLine(cursor.line))
                enterInsertMode(VimPos(cursor.line, col), countKeys(totalCount) + key, repeatCount = totalCount)
            }
            'a' -> {
                clearPending()
                val len = buffer.getLineLength(cursor.line)
                val col = if (len == 0) 0 else (cursor.col + 1).coerceAtMost(len)
                enterInsertMode(VimPos(cursor.line, col), countKeys(totalCount) + key, repeatCount = totalCount)
            }
            'A' -> {
                clearPending()
                val col = buffer.getLineLength(cursor.line)
                enterInsertMode(VimPos(cursor.line, col), countKeys(totalCount) + key, repeatCount = totalCount)
            }
            'o' -> {
                clearPending()
                beginDotRecording(countKeys(totalCount) + key)
                undoManager.beginGroup(cursor)
                insertRepeatCount = totalCount
                insertRepeatLinewise = true
                insertSessionTyped.clear()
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
                beginDotRecording(countKeys(totalCount) + key)
                undoManager.beginGroup(cursor)
                insertRepeatCount = totalCount
                insertRepeatLinewise = true
                insertSessionTyped.clear()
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
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                val lineLen = buffer.getLineLength(cursor.line)
                if (lineLen > 0) {
                    val endCol = (cursor.col + totalCount).coerceAtMost(lineLen)
                    executeOperatorOnRange("d", cursor, VimPos(cursor.line, endCol), linewise = false, explicitReg = reg)
                }
                finishDotRecording()
            }
            'X' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                if (cursor.col > 0) {
                    val startCol = (cursor.col - totalCount).coerceAtLeast(0)
                    executeOperatorOnRange("d", VimPos(cursor.line, startCol), cursor, linewise = false, explicitReg = reg)
                }
                finishDotRecording()
            }
            's' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                val lineLen = buffer.getLineLength(cursor.line)
                if (lineLen > 0) {
                    val endCol = (cursor.col + totalCount).coerceAtMost(lineLen)
                    executeOperatorOnRange("c", cursor, VimPos(cursor.line, endCol), linewise = false, explicitReg = reg)
                } else {
                    enterInsertMode(cursor, listOf(key))
                }
            }
            'S' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                executeLinewiseOperator("c", totalCount, explicitReg = reg)
            }
            'D' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                val endLine = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                val end = VimPos(endLine, buffer.getLineLength(endLine))
                executeOperatorOnRange("d", cursor, end, linewise = false, explicitReg = reg)
                finishDotRecording()
            }
            'C' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                val endLine = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                val end = VimPos(endLine, buffer.getLineLength(endLine))
                executeOperatorOnRange("c", cursor, end, linewise = false, explicitReg = reg)
            }
            'Y' -> {
                val reg = selectedRegister
                clearPending()
                executeLinewiseOperator("y", totalCount, explicitReg = reg)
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
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                executePaste(after = true, count = totalCount, explicitReg = reg)
                finishDotRecording()
            }
            'P' -> {
                val reg = selectedRegister
                clearPending()
                beginDotRecording(regKeys(reg) + countKeys(totalCount) + key)
                executePaste(after = false, count = totalCount, explicitReg = reg)
                finishDotRecording()
            }

            // Search & Command line
            '/' -> {
                clearPending()
                enterSearchMode(forward = true)
            }
            '?' -> {
                clearPending()
                enterSearchMode(forward = false)
            }
            ':' -> {
                clearPending()
                enterCommandMode(initialText = "", visualRange = null)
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
                        recordJump(cursor)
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
        val reg = selectedRegister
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
                linewise = true,
                explicitReg = reg
            )
        } else {
            if (motion.inclusive) {
                val len = buffer.getLineLength(endPos.line)
                endPos = VimPos(endPos.line, (endPos.col + 1).coerceAtMost(len))
            }
            executeOperatorOnRange(op, startPos, endPos, linewise = false, explicitReg = reg)
        }
        if (op != "c") finishDotRecording()
    }

    private fun executeLinewiseOperator(op: String, count: Int, explicitReg: Char? = null) {
        val startLine = cursor.line
        val endLine = (startLine + count - 1).coerceAtMost(buffer.lineCount - 1)
        executeOperatorOnRange(
            op,
            VimPos(startLine, 0),
            VimPos(endLine, buffer.getLineLength(endLine)),
            linewise = true,
            explicitReg = explicitReg
        )
    }

    private fun executeOperatorOnRange(
        op: String,
        start: VimPos,
        endExclusive: VimPos,
        linewise: Boolean,
        explicitReg: Char? = null
    ) {
        when (op) {
            "y" -> {
                val text = if (linewise) {
                    (start.line..endExclusive.line).joinToString("\n") { buffer.getLine(it) }
                } else {
                    buffer.getTextRange(start, endExclusive)
                }
                writeRegister(VimRegisterEntry(text, linewise = linewise), isYank = true, explicitReg = explicitReg)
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
                    writeRegister(VimRegisterEntry(yanked, linewise = true), isYank = false, explicitReg = explicitReg)
                    deleteLineRange(start.line, endExclusive.line)
                } else {
                    val yanked = buffer.getTextRange(start, endExclusive)
                    writeRegister(VimRegisterEntry(yanked, linewise = false), isYank = false, explicitReg = explicitReg)
                    val afterCursor = VimPos(start.line, start.col)
                    undoManager.pushStandalone(cursor, afterCursor, { apply ->
                        apply(start, endExclusive, "")
                    }, buffer)
                    cursor = VimMotions.clampNormalPos(buffer, afterCursor)
                    desiredCol = cursor.col
                }
                recordChange(cursor)
                refreshSearchMatches()
            }
            "c" -> {
                undoManager.beginGroup(cursor)
                if (linewise) {
                    val yanked = (start.line..endExclusive.line).joinToString("\n") { buffer.getLine(it) }
                    writeRegister(VimRegisterEntry(yanked, linewise = true), isYank = false, explicitReg = explicitReg)
                    val indent = leadingIndent(buffer.getLine(start.line))
                    val rangeStart = VimPos(start.line, 0)
                    val rangeEnd = VimPos(endExclusive.line, buffer.getLineLength(endExclusive.line))
                    val newCursor = VimPos(start.line, indent.length)
                    undoManager.recordEdit(buffer, rangeStart, rangeEnd, indent, newCursor)
                    cursor = newCursor
                } else {
                    val yanked = buffer.getTextRange(start, endExclusive)
                    writeRegister(VimRegisterEntry(yanked, linewise = false), isYank = false, explicitReg = explicitReg)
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
                recordChange(cursor)
                refreshSearchMatches()
            }
            "gq" -> {
                executeReflowLines(start.line, endExclusive.line)
            }
            "=" -> {
                executeAutoIndentLines(start.line, endExclusive.line)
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

    private fun executeJoinLines(count: Int, preserveSpaces: Boolean = false) {
        val joins = (if (count <= 1) 1 else count - 1)
        val targetEndLine = (cursor.line + joins).coerceAtMost(buffer.lineCount - 1)
        if (targetEndLine <= cursor.line) return

        val joined = StringBuilder(buffer.getLine(cursor.line))
        var joinCol = joined.length
        for (l in (cursor.line + 1)..targetEndLine) {
            val rawNext = buffer.getLine(l)
            if (preserveSpaces) {
                joinCol = joined.length
                joined.append(rawNext)
            } else {
                val next = rawNext.trimStart()
                if (joined.isNotEmpty() && !joined.last().isWhitespace() && next.isNotEmpty()) {
                    joinCol = joined.length
                    joined.append(' ')
                } else {
                    joinCol = (joined.length - 1).coerceAtLeast(0)
                }
                joined.append(next)
            }
        }
        val rangeStart = VimPos(cursor.line, 0)
        val rangeEnd = VimPos(targetEndLine, buffer.getLineLength(targetEndLine))
        val newCursor = VimPos(cursor.line, joinCol.coerceIn(0, (joined.length - 1).coerceAtLeast(0)))
        undoManager.pushStandalone(cursor, newCursor, { apply ->
            apply(rangeStart, rangeEnd, joined.toString())
        }, buffer)
        cursor = newCursor
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun executePaste(after: Boolean, count: Int, explicitReg: Char? = null, cursorAfter: Boolean = false) {
        val entry = readRegister(explicitReg)
        if (entry.text.isEmpty() && entry.blockLines == null) return

        if (entry.blockLines != null) {
            val block = entry.blockLines
            val baseCol = if (after) (cursor.col + 1) else cursor.col
            undoManager.pushStandalone(cursor, cursor, { apply ->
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
            recordChange(cursor)
            refreshSearchMatches()
            return
        }

        if (entry.linewise) {
            val repeated = (1..count).joinToString("\n") { entry.text }
            val pastedLines = repeated.count { it == '\n' } + 1
            if (after) {
                val eol = VimPos(cursor.line, buffer.getLineLength(cursor.line))
                val targetLine = cursor.line + 1
                undoManager.pushStandalone(cursor, VimPos(targetLine, 0), { apply ->
                    apply(eol, eol, "\n$repeated")
                }, buffer)
                val destLine = if (cursorAfter) (targetLine + pastedLines).coerceAtMost(buffer.lineCount - 1) else targetLine
                cursor = VimPos(destLine, VimMotions.firstNonBlankCol(buffer.getLine(destLine)))
            } else {
                val bol = VimPos(cursor.line, 0)
                val targetLine = cursor.line
                undoManager.pushStandalone(cursor, VimPos(targetLine, 0), { apply ->
                    apply(bol, bol, "$repeated\n")
                }, buffer)
                val destLine = if (cursorAfter) (targetLine + pastedLines).coerceAtMost(buffer.lineCount - 1) else targetLine
                cursor = VimPos(destLine, VimMotions.firstNonBlankCol(buffer.getLine(destLine)))
            }
            desiredCol = cursor.col
            recordChange(cursor)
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
        val finalCursor = if (cursorAfter) {
            endAfter
        } else {
            if (endAfter.col > 0) VimPos(endAfter.line, endAfter.col - 1) else endAfter
        }
        undoManager.pushStandalone(cursor, finalCursor, { apply ->
            apply(insertPos, insertPos, repeated)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, finalCursor)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun executeIncrementNumber(delta: Int) {
        val line = buffer.getLine(cursor.line)
        val match = findNumberOnLine(line, cursor.col) ?: return
        val newStr = addToNumberString(match.value, delta)
        val startPos = VimPos(cursor.line, match.range.first)
        val endPos = VimPos(cursor.line, match.range.last + 1)
        val newCursor = VimPos(cursor.line, (match.range.first + newStr.length - 1).coerceAtLeast(0))
        undoManager.pushStandalone(cursor, newCursor, { apply ->
            apply(startPos, endPos, newStr)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, newCursor)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun executeVisualIncrement(delta: Int, sequential: Boolean) {
        val sel = currentVisualSelection() ?: return
        exitVisualMode()
        undoManager.pushStandalone(cursor, sel.start, { apply ->
            var step = 1
            for (l in sel.topLine..sel.bottomLine) {
                val line = buffer.getLine(l)
                val searchFrom = if (sel.mode == VimMode.VISUAL_BLOCK) sel.leftCol.coerceAtMost(line.length) else 0
                val m = findNumberOnLine(line, searchFrom) ?: continue
                val amount = if (sequential) delta * step else delta
                val newStr = addToNumberString(m.value, amount)
                apply(VimPos(l, m.range.first), VimPos(l, m.range.last + 1), newStr)
                step++
            }
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, sel.start)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun findNumberOnLine(line: String, fromCol: Int): MatchResult? {
        val regex = Regex("0[xX][0-9a-fA-F]+|-?\\d+")
        val matches = regex.findAll(line).toList()
        return matches.firstOrNull { fromCol in it.range }
            ?: matches.firstOrNull { it.range.first >= fromCol }
    }

    private fun addToNumberString(raw: String, delta: Int): String {
        if (raw.startsWith("0x") || raw.startsWith("0X")) {
            val prefix = raw.substring(0, 2)
            val digits = raw.substring(2)
            val value = digits.toLongOrNull(16) ?: return raw
            val next = (value + delta).coerceAtLeast(0L)
            var hex = next.toString(16)
            if (digits.startsWith("0") && hex.length < digits.length) {
                hex = hex.padStart(digits.length, '0')
            }
            return prefix + if (digits.any { it in 'A'..'F' }) hex.uppercase() else hex
        }
        val value = raw.toLongOrNull() ?: return raw
        return (value + delta).toString()
    }

    private fun executeReflowLines(startLine: Int, endLine: Int) {
        val from = startLine.coerceIn(0, buffer.lineCount - 1)
        val to = endLine.coerceIn(from, buffer.lineCount - 1)
        val indent = leadingIndent(buffer.getLine(from))
        val paragraphs = mutableListOf<String>()
        val curWords = mutableListOf<String>()

        fun flushParagraph() {
            if (curWords.isEmpty()) return
            val lineOut = StringBuilder(indent)
            for (w in curWords) {
                if (lineOut.length > indent.length && lineOut.length + 1 + w.length > textWidth) {
                    paragraphs.add(lineOut.toString())
                    lineOut.clear()
                    lineOut.append(indent).append(w)
                } else {
                    if (lineOut.length > indent.length) lineOut.append(' ')
                    lineOut.append(w)
                }
            }
            if (lineOut.isNotEmpty()) paragraphs.add(lineOut.toString())
            curWords.clear()
        }

        for (l in from..to) {
            val text = buffer.getLine(l)
            if (text.isBlank()) {
                flushParagraph()
                paragraphs.add("")
            } else {
                curWords.addAll(text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
            }
        }
        flushParagraph()

        val replacement = paragraphs.joinToString("\n")
        val endPos = VimPos(to, buffer.getLineLength(to))
        val afterCursor = VimPos(from, VimMotions.firstNonBlankCol(paragraphs.firstOrNull().orEmpty()))
        undoManager.pushStandalone(cursor, afterCursor, { apply ->
            apply(VimPos(from, 0), endPos, replacement)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, afterCursor)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun executeAutoIndentLines(startLine: Int, endLine: Int) {
        val from = startLine.coerceIn(0, buffer.lineCount - 1)
        val to = endLine.coerceIn(from, buffer.lineCount - 1)
        val unit = if (expandTab) " ".repeat(tabStop) else "\t"

        // Determine baseline indent level from closest non-blank line above `from`
        var level = 0
        for (prev in (from - 1) downTo 0) {
            val pLine = buffer.getLine(prev)
            if (pLine.isNotBlank()) {
                val lead = leadingIndent(pLine)
                val spaces = lead.sumOf { if (it == '\t') tabStop else 1 }
                level = spaces / tabStop
                if (pLine.trimEnd().endsWith("{") || pLine.trimEnd().endsWith("(") || pLine.trimEnd().endsWith("[")) {
                    level++
                }
                break
            }
        }

        val indented = mutableListOf<String>()
        for (l in from..to) {
            val trimmed = buffer.getLine(l).trim()
            if (trimmed.isEmpty()) {
                indented.add("")
                continue
            }
            if (trimmed.startsWith("}") || trimmed.startsWith(")") || trimmed.startsWith("]")) {
                level = (level - 1).coerceAtLeast(0)
            }
            indented.add(unit.repeat(level) + trimmed)
            val opens = trimmed.count { it == '{' }
            val closes = trimmed.count { it == '}' } - if (trimmed.startsWith("}")) 1 else 0
            level = (level + opens - closes).coerceAtLeast(0)
        }

        val replacement = indented.joinToString("\n")
        val endPos = VimPos(to, buffer.getLineLength(to))
        val afterCursor = VimPos(from, VimMotions.firstNonBlankCol(indented.firstOrNull().orEmpty()))
        undoManager.pushStandalone(cursor, afterCursor, { apply ->
            apply(VimPos(from, 0), endPos, replacement)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, afterCursor)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    // ==================== INSERT MODE ====================

    private fun enterInsertMode(pos: VimPos, initialRecordKeys: List<VimKey>, repeatCount: Int = 1) {
        beginDotRecording(initialRecordKeys)
        undoManager.beginGroup(cursor)
        insertRepeatCount = repeatCount.coerceAtLeast(1)
        insertRepeatLinewise = false
        insertSessionTyped.clear()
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
        // Pending Ctrl-r {reg} paste in Insert mode
        if (insertPendingCtrlR) {
            insertPendingCtrlR = false
            val regChar = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            if (regChar != null && isValidRegisterName(regChar)) {
                val entry = readRegister(regChar)
                if (entry.text.isNotEmpty()) {
                    insertRawText(entry.text)
                    blockInsertContext?.typedText?.append(entry.text)
                    refreshSearchMatches()
                }
            }
            return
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
                        insertSessionTyped.append("\n$indent")
                    }
                    SpecialKey.BACKSPACE -> {
                        if (cursor.col > 0) {
                            val from = VimPos(cursor.line, cursor.col - 1)
                            undoManager.recordEdit(buffer, from, cursor, "", from)
                            cursor = from
                            desiredCol = cursor.col
                            blockInsertContext?.typedText?.let { if (it.isNotEmpty()) it.deleteCharAt(it.lastIndex) }
                            if (insertSessionTyped.isNotEmpty()) insertSessionTyped.deleteCharAt(insertSessionTyped.lastIndex)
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
                        insertSessionTyped.append(tabText)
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
                        'r' -> insertPendingCtrlR = true
                        't' -> {
                            val indentStr = if (expandTab) " ".repeat(tabStop) else "\t"
                            val bol = VimPos(cursor.line, 0)
                            val newCur = VimPos(cursor.line, cursor.col + indentStr.length)
                            undoManager.recordEdit(buffer, bol, bol, indentStr, newCur)
                            cursor = newCur
                            desiredCol = cursor.col
                        }
                        'd' -> {
                            val line = buffer.getLine(cursor.line)
                            val rem = if (line.startsWith("\t")) 1 else line.take(tabStop).takeWhile { it == ' ' }.length
                            if (rem > 0) {
                                val newCur = VimPos(cursor.line, (cursor.col - rem).coerceAtLeast(0))
                                undoManager.recordEdit(buffer, VimPos(cursor.line, 0), VimPos(cursor.line, rem), "", newCur)
                                cursor = newCur
                                desiredCol = cursor.col
                            }
                        }
                        'o' -> {
                            // Execute a single Normal-mode command, then return to Insert mode
                            undoManager.endGroup(cursor)
                            insertOneNormalPending = true
                            mode = VimMode.NORMAL
                            clearPending()
                        }
                        'p' -> {
                            host.onExAction(ExCommandAction.QuickOpen)
                        }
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
                    if (insertSessionTyped.isNotEmpty()) insertSessionTyped.deleteCharAt(insertSessionTyped.lastIndex)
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
                insertSessionTyped.append(str)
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
        lastInsertExitPos = cursor
        // Complete counted insert (e.g. 5i-<Esc> or 3o---<Esc>)
        val repCount = insertRepeatCount
        val repLinewise = insertRepeatLinewise
        val typed = insertSessionTyped.toString()
        insertRepeatCount = 1
        insertRepeatLinewise = false
        insertSessionTyped.clear()

        if (repCount > 1 && blockInsertContext == null && (typed.isNotEmpty() || repLinewise)) {
            val extra = if (repLinewise) {
                val indent = leadingIndent(buffer.getLine(cursor.line))
                ("\n$indent$typed").repeat(repCount - 1)
            } else {
                typed.repeat(repCount - 1)
            }
            if (extra.isNotEmpty()) {
                insertRawText(extra)
                lastInsertExitPos = cursor
            }
        }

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
        recordChange(cursor)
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

        // Pending mark jump in visual mode ('a / `a)
        if (pendingPrefix == "'" || pendingPrefix == "`") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            val linewiseMark = pendingPrefix == "'"
            clearPending()
            if (ch != null) {
                resolveMark(ch)?.let { raw ->
                    val clamped = VimMotions.clampNormalPos(buffer, raw)
                    cursor = if (linewiseMark) {
                        VimPos(clamped.line, VimMotions.firstNonBlankCol(buffer.getLine(clamped.line)))
                    } else {
                        clamped
                    }
                    desiredCol = cursor.col
                }
            }
            return
        }

        // Pending register in visual mode ("a)
        if (pendingPrefix == "\"") {
            val ch = (key as? VimKey.CharKey)?.takeIf { !it.ctrl }?.ch
            pendingPrefix = null
            if (ch != null && isValidRegisterName(ch)) {
                selectedRegister = ch
            } else {
                clearPending()
            }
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
            val ckG = key as? VimKey.CharKey
            val ch = ckG?.takeIf { !it.ctrl }?.ch
            val totalCount = effectiveCount()
            clearPending()
            if (ckG != null && ckG.ctrl && ckG.ch.lowercaseChar() == 'a') {
                executeVisualIncrement(delta = totalCount, sequential = true)
                return
            }
            if (ckG != null && ckG.ctrl && ckG.ch.lowercaseChar() == 'x') {
                executeVisualIncrement(delta = -totalCount, sequential = true)
                return
            }
            when (ch) {
                'g' -> {
                    val l = if (count1.isEmpty()) 0 else (totalCount - 1).coerceIn(0, buffer.lineCount - 1)
                    cursor = VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))
                    desiredCol = cursor.col
                }
                'e' -> moveVisualCursor(VimMotions.wordEndBackward(buffer, cursor, totalCount, false))
                'E' -> moveVisualCursor(VimMotions.wordEndBackward(buffer, cursor, totalCount, true))
                'q' -> {
                    val sel = currentVisualSelection() ?: return
                    recordVisualRepeat(sel, "gq")
                    exitVisualMode()
                    executeReflowLines(sel.topLine, sel.bottomLine)
                }
                'j' -> {
                    val target = host.moveDisplayLine(cursor, totalCount, desiredCol)
                        ?: VimMotions.moveDown(buffer, cursor, totalCount, desiredCol).target
                    moveVisualCursor(MotionResult(target, updateDesiredCol = false))
                }
                'k' -> {
                    val target = host.moveDisplayLine(cursor, -totalCount, desiredCol)
                        ?: VimMotions.moveUp(buffer, cursor, totalCount, desiredCol).target
                    moveVisualCursor(MotionResult(target, updateDesiredCol = false))
                }
                '0' -> moveVisualCursor(MotionResult(host.displayLineStart(cursor) ?: VimPos(cursor.line, 0)))
                '$' -> {
                    val fb = VimPos(cursor.line, (buffer.getLineLength(cursor.line) - 1).coerceAtLeast(0))
                    moveVisualCursor(MotionResult(host.displayLineEnd(cursor) ?: fb))
                }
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
                'a' -> {
                    val c = effectiveCount()
                    clearPending()
                    executeVisualIncrement(delta = c, sequential = false)
                }
                'x' -> {
                    val c = effectiveCount()
                    clearPending()
                    executeVisualIncrement(delta = -c, sequential = false)
                }
                'p' -> {
                    clearPending()
                    host.onExAction(ExCommandAction.QuickOpen)
                }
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
            'f', 'F', 't', 'T', 'r', 'g', '"', '\'', '`' -> {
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
            '(' -> { clearPending(); moveVisualCursor(VimMotions.sentenceBackward(buffer, cursor, totalCount)) }
            ')' -> { clearPending(); moveVisualCursor(VimMotions.sentenceForward(buffer, cursor, totalCount)) }
            '+' -> {
                clearPending()
                val l = (cursor.line + totalCount).coerceAtMost(buffer.lineCount - 1)
                moveVisualCursor(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))))
            }
            '-' -> {
                clearPending()
                val l = (cursor.line - totalCount).coerceAtLeast(0)
                moveVisualCursor(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))))
            }
            '_' -> {
                clearPending()
                val l = (cursor.line + totalCount - 1).coerceAtMost(buffer.lineCount - 1)
                moveVisualCursor(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))))
            }
            'H', 'M', 'L' -> {
                clearPending()
                val first = host.getViewportFirstLine().coerceIn(0, buffer.lineCount - 1)
                val last = host.getViewportLastLine().coerceIn(first, buffer.lineCount - 1)
                val l = when (ch) {
                    'H' -> (first + totalCount - 1).coerceIn(first, last)
                    'M' -> (first + last) / 2
                    else -> (last - (totalCount - 1)).coerceIn(first, last)
                }
                moveVisualCursor(MotionResult(VimPos(l, VimMotions.firstNonBlankCol(buffer.getLine(l)))))
            }
            ';', ',' -> {
                clearPending()
                val fc = lastFindChar
                if (fc != null) {
                    val forward = if (ch == ';') lastFindForward else !lastFindForward
                    VimMotions.findCharOnLine(buffer, cursor, fc, totalCount, forward, lastFindTill)?.let { moveVisualCursor(it) }
                }
            }

            // Visual operators
            'd', 'x' -> { val reg = selectedRegister; clearPending(); executeVisualDeleteOrYank(delete = true, change = false, explicitReg = reg) }
            'c', 's' -> { val reg = selectedRegister; clearPending(); executeVisualDeleteOrYank(delete = true, change = true, explicitReg = reg) }
            'y' -> { val reg = selectedRegister; clearPending(); executeVisualDeleteOrYank(delete = false, change = false, explicitReg = reg) }
            'p', 'P' -> {
                val reg = selectedRegister
                clearPending()
                executeVisualPaste(explicitReg = reg)
            }
            '>', '<' -> {
                val sel = currentVisualSelection() ?: return
                recordVisualRepeat(sel, ch.toString())
                clearPending()
                exitVisualMode()
                executeOperatorOnRange(ch.toString(), VimPos(sel.topLine, 0), VimPos(sel.bottomLine, buffer.getLineLength(sel.bottomLine)), linewise = true)
            }
            '=' -> {
                val sel = currentVisualSelection() ?: return
                recordVisualRepeat(sel, "=")
                clearPending()
                exitVisualMode()
                executeAutoIndentLines(sel.topLine, sel.bottomLine)
            }
            '~', 'u', 'U' -> {
                val op = when (ch) {
                    'u' -> "gu"
                    'U' -> "gU"
                    else -> "g~"
                }
                currentVisualSelection()?.let { recordVisualRepeat(it, op) }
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
                if (sel != null) {
                    enterCommandMode(initialText = "'<,'>", visualRange = sel.topLine to sel.bottomLine)
                } else {
                    enterCommandMode(initialText = "", visualRange = null)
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
        visualAnchor?.let { anc ->
            if (mode == VimMode.VISUAL_CHAR || mode == VimMode.VISUAL_LINE || mode == VimMode.VISUAL_BLOCK) {
                lastVisualSelection = VimVisualSelection(mode, anc, cursor)
            }
        }
        visualAnchor = null
        clearPending()
        mode = VimMode.NORMAL
        cursor = VimMotions.clampNormalPos(buffer, cursor)
        desiredCol = cursor.col
    }

    private fun executeVisualDeleteOrYank(delete: Boolean, change: Boolean, explicitReg: Char? = null) {
        val sel = currentVisualSelection() ?: return
        val activeMode = mode
        if (delete && !change) {
            recordVisualRepeat(sel, "d")
        }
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
                    linewise = true,
                    explicitReg = explicitReg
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
                executeOperatorOnRange(op, sel.start, endExcl, linewise = false, explicitReg = explicitReg)
            }
            VimMode.VISUAL_BLOCK -> {
                val blockLines = mutableListOf<String>()
                for (l in sel.topLine..sel.bottomLine) {
                    val line = buffer.getLine(l)
                    val s = sel.leftCol.coerceAtMost(line.length)
                    val e = (sel.rightCol + 1).coerceAtMost(line.length)
                    blockLines.add(if (s < e) line.substring(s, e) else "")
                }
                writeRegister(
                    VimRegisterEntry(blockLines.joinToString("\n"), linewise = false, blockLines = blockLines),
                    isYank = !delete,
                    explicitReg = explicitReg
                )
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

    private fun executeVisualPaste(explicitReg: Char?) {
        val entry = readRegister(explicitReg)
        val sel = currentVisualSelection() ?: return
        val activeMode = mode
        exitVisualMode()

        val start: VimPos
        val endExcl: VimPos
        when (activeMode) {
            VimMode.VISUAL_LINE -> {
                start = VimPos(sel.topLine, 0)
                endExcl = VimPos(sel.bottomLine, buffer.getLineLength(sel.bottomLine))
            }
            else -> {
                start = sel.start
                endExcl = VimPos(sel.end.line, (sel.end.col + 1).coerceAtMost(buffer.getLineLength(sel.end.line)))
            }
        }
        val replaced = buffer.getTextRange(start, endExcl)
        val newEnd = VimUndoManager.computeEndAfterInsert(start, entry.text)
        val finalPos = if (newEnd.col > 0) VimPos(newEnd.line, newEnd.col - 1) else newEnd
        undoManager.pushStandalone(cursor, finalPos, { apply ->
            apply(start, endExcl, entry.text)
        }, buffer)
        // Put overwritten text into unnamed register (unless black hole was requested)
        if (explicitReg != '_') {
            unnamedRegister = VimRegisterEntry(replaced, linewise = activeMode == VimMode.VISUAL_LINE)
        }
        cursor = VimMotions.clampNormalPos(buffer, finalPos)
        desiredCol = cursor.col
        refreshSearchMatches()
    }

    private fun replaceVisualSelection(ch: Char) {
        val sel = currentVisualSelection() ?: return
        recordVisualRepeat(sel, "r", ch)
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

    private fun enterCommandMode(initialText: String, visualRange: Pair<Int, Int>?) {
        mode = VimMode.COMMAND
        commandPrefix = ":"
        commandBuffer.clear()
        commandBuffer.append(initialText)
        commandVisualRange = visualRange
        historyIndex = -1
        historyDraft = initialText
    }

    private fun enterSearchMode(forward: Boolean) {
        mode = if (forward) VimMode.SEARCH_FORWARD else VimMode.SEARCH_BACKWARD
        commandPrefix = if (forward) "/" else "?"
        commandBuffer.clear()
        historyIndex = -1
        historyDraft = ""
        searchOriginCursor = cursor
        prevSearchHighlighted = searchHighlighted
    }

    private fun handleCommandLineKey(key: VimKey) {
        val isSearch = mode == VimMode.SEARCH_FORWARD || mode == VimMode.SEARCH_BACKWARD
        when (key) {
            is VimKey.Special -> when (key.key) {
                SpecialKey.ESCAPE -> cancelCommandLine(isSearch)
                SpecialKey.UP -> stepCommandHistory(isSearch, older = true)
                SpecialKey.DOWN -> stepCommandHistory(isSearch, older = false)
                SpecialKey.BACKSPACE -> {
                    if (commandBuffer.isNotEmpty()) {
                        commandBuffer.deleteCharAt(commandBuffer.lastIndex)
                        if (isSearch) updateIncrementalSearchPreview()
                    } else {
                        cancelCommandLine(isSearch)
                    }
                }
                SpecialKey.ENTER -> {
                    val cmd = commandBuffer.toString()
                    val activeMode = mode
                    mode = VimMode.NORMAL
                    commandPrefix = ""
                    commandBuffer.clear()
                    historyIndex = -1
                    when (activeMode) {
                        VimMode.COMMAND -> {
                            pushHistory(commandHistory, cmd)
                            executeExCommand(cmd)
                        }
                        VimMode.SEARCH_FORWARD -> {
                            pushHistory(searchHistory, cmd)
                            executeSearch(cmd, forward = true, origin = searchOriginCursor)
                        }
                        VimMode.SEARCH_BACKWARD -> {
                            pushHistory(searchHistory, cmd)
                            executeSearch(cmd, forward = false, origin = searchOriginCursor)
                        }
                        else -> {}
                    }
                }
                else -> {}
            }
            is VimKey.CharKey -> {
                if (key.ctrl) {
                    when (key.ch.lowercaseChar()) {
                        '[', 'c' -> cancelCommandLine(isSearch)
                        'p' -> stepCommandHistory(isSearch, older = true)
                        'n' -> stepCommandHistory(isSearch, older = false)
                        'u' -> {
                            commandBuffer.clear()
                            if (isSearch) updateIncrementalSearchPreview()
                        }
                    }
                } else {
                    commandBuffer.append(key.ch)
                    if (isSearch) updateIncrementalSearchPreview()
                }
            }
        }
    }

    private fun cancelCommandLine(isSearch: Boolean) {
        mode = VimMode.NORMAL
        commandPrefix = ""
        commandBuffer.clear()
        historyIndex = -1
        if (isSearch) {
            cursor = VimMotions.clampNormalPos(buffer, searchOriginCursor)
            desiredCol = cursor.col
            searchHighlighted = prevSearchHighlighted
            refreshSearchMatches()
        }
    }

    private fun pushHistory(list: MutableList<String>, entry: String) {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) return
        if (list.lastOrNull() != trimmed) {
            list.add(trimmed)
            while (list.size > 100) list.removeAt(0)
        }
    }

    private fun stepCommandHistory(isSearch: Boolean, older: Boolean) {
        val list = if (isSearch) searchHistory else commandHistory
        if (list.isEmpty()) return
        if (older) {
            if (historyIndex == -1) {
                historyDraft = commandBuffer.toString()
                historyIndex = list.lastIndex
            } else if (historyIndex > 0) {
                historyIndex--
            }
            commandBuffer.clear()
            commandBuffer.append(list[historyIndex])
        } else {
            if (historyIndex == -1) return
            if (historyIndex < list.lastIndex) {
                historyIndex++
                commandBuffer.clear()
                commandBuffer.append(list[historyIndex])
            } else {
                historyIndex = -1
                commandBuffer.clear()
                commandBuffer.append(historyDraft)
            }
        }
        if (isSearch) updateIncrementalSearchPreview()
    }

    private fun updateIncrementalSearchPreview() {
        val pat = commandBuffer.toString()
        if (pat.isEmpty()) {
            searchHighlighted = false
            cachedSearchMatches = emptyList()
            cursor = VimMotions.clampNormalPos(buffer, searchOriginCursor)
            desiredCol = cursor.col
            return
        }
        searchHighlighted = true
        cachedSearchMatches = VimSearch.findAllMatches(buffer, pat)
        val forward = mode == VimMode.SEARCH_FORWARD
        val found = VimSearch.findNext(buffer, searchOriginCursor, pat, forward = forward)
        cursor = VimMotions.clampNormalPos(buffer, found ?: searchOriginCursor)
        desiredCol = cursor.col
    }

    private fun executeSearch(pattern: String, forward: Boolean, origin: VimPos = cursor) {
        val pat = if (pattern.isEmpty()) (lastSearchPattern ?: return) else pattern
        lastSearchPattern = pat
        lastSearchForward = forward
        searchHighlighted = true
        refreshSearchMatches()
        val found = VimSearch.findNext(buffer, origin, pat, forward = forward)
        if (found != null) {
            recordJump(origin)
            cursor = found
            desiredCol = cursor.col
        } else {
            cursor = VimMotions.clampNormalPos(buffer, origin)
            desiredCol = cursor.col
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
        recordJump(cursor)
        cursor = pos
        desiredCol = cursor.col
    }

    private data class ParsedExRange(
        val startLine: Int,
        val endLine: Int,
        val hasRange: Boolean,
        val rest: String
    )

    private fun parseExRange(rawCmd: String): ParsedExRange {
        val cmd = rawCmd.trim()
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)
        if (cmd.startsWith("%")) {
            return ParsedExRange(0, lastLine, hasRange = true, rest = cmd.substring(1).trimStart())
        }
        if (cmd.startsWith("'<,'>")) {
            val (s, e) = commandVisualRange
                ?: lastVisualSelection?.let { it.topLine to it.bottomLine }
                ?: (cursor.line to cursor.line)
            return ParsedExRange(s.coerceIn(0, lastLine), e.coerceIn(0, lastLine), hasRange = true, rest = cmd.removePrefix("'<,'>").trimStart())
        }

        // Parse address[,address] where address is ., $, <num>, or '<mark>
        val addrRegex = Regex("^(\\.|\\$|\\d+|'[a-z'])(?:,(\\.|\\$|\\d+|'[a-z']))?(.*)$")
        val m = addrRegex.matchEntire(cmd) ?: return ParsedExRange(cursor.line, cursor.line, hasRange = false, rest = cmd)
        val firstAddr = resolveExAddress(m.groupValues[1], lastLine) ?: return ParsedExRange(cursor.line, cursor.line, hasRange = false, rest = cmd)
        val secondStr = m.groupValues[2]
        val secondAddr = if (secondStr.isNotEmpty()) {
            resolveExAddress(secondStr, lastLine) ?: firstAddr
        } else {
            firstAddr
        }
        val lo = minOf(firstAddr, secondAddr).coerceIn(0, lastLine)
        val hi = maxOf(firstAddr, secondAddr).coerceIn(lo, lastLine)
        return ParsedExRange(lo, hi, hasRange = true, rest = m.groupValues[3].trimStart())
    }

    private fun resolveExAddress(token: String, lastLine: Int): Int? = when {
        token == "." -> cursor.line
        token == "$" -> lastLine
        token.startsWith("'") && token.length == 2 -> resolveMark(token[1])?.line?.coerceIn(0, lastLine)
        else -> token.toIntOrNull()?.let { (it - 1).coerceIn(0, lastLine) }
    }

    private fun executeExCommand(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return

        // Pure line number :<n>
        cmd.toIntOrNull()?.let { lineNum ->
            recordJump(cursor)
            val target = (lineNum - 1).coerceIn(0, buffer.lineCount - 1)
            cursor = VimPos(target, VimMotions.firstNonBlankCol(buffer.getLine(target)))
            desiredCol = cursor.col
            return
        }

        val parsed = parseExRange(cmd)
        val rangeStart = parsed.startLine
        val rangeEnd = parsed.endLine
        val body = parsed.rest

        // Substitute: [range]s/pat/rep/[g][i]
        if (body.startsWith("s") && body.length > 1 && !body[1].isLetterOrDigit()) {
            executeSubstituteOnRange(rangeStart, rangeEnd, body.substring(1))
            return
        }

        // Global delete: [range]g/pat/d or [range]v/pat/d
        if ((body.startsWith("g") || body.startsWith("v")) && body.length > 1 && !body[1].isLetterOrDigit()) {
            val gStart = if (parsed.hasRange) rangeStart else 0
            val gEnd = if (parsed.hasRange) rangeEnd else (buffer.lineCount - 1).coerceAtLeast(0)
            executeGlobalCommand(gStart, gEnd, invert = body.startsWith("v"), spec = body.substring(1))
            return
        }

        // Sort: [range]sort[!] [u] [i] [n]
        if (body == "sort" || body.startsWith("sort ") || body.startsWith("sort!")) {
            val sStart = if (parsed.hasRange) rangeStart else 0
            val sEnd = if (parsed.hasRange) rangeEnd else (buffer.lineCount - 1).coerceAtLeast(0)
            executeSortLines(sStart, sEnd, body.removePrefix("sort").trim())
            return
        }

        // Range delete / yank: :10,20d or :2,5y
        if (parsed.hasRange && (body == "d" || body == "delete")) {
            executeOperatorOnRange("d", VimPos(rangeStart, 0), VimPos(rangeEnd, buffer.getLineLength(rangeEnd)), linewise = true)
            return
        }
        if (parsed.hasRange && (body == "y" || body == "yank")) {
            executeOperatorOnRange("y", VimPos(rangeStart, 0), VimPos(rangeEnd, buffer.getLineLength(rangeEnd)), linewise = true)
            return
        }

        when {
            cmd == "w" -> host.onExAction(ExCommandAction.Save)
            cmd.startsWith("w ") -> {
                val path = cmd.removePrefix("w ").trim()
                if (path.isNotEmpty()) host.onExAction(ExCommandAction.SaveAs(path))
            }
            cmd.startsWith("saveas ") -> {
                val path = cmd.removePrefix("saveas ").trim()
                if (path.isNotEmpty()) host.onExAction(ExCommandAction.SaveAs(path))
            }
            cmd == "q" -> host.onExAction(ExCommandAction.Quit(force = false))
            cmd == "q!" -> host.onExAction(ExCommandAction.Quit(force = true))
            cmd == "wq" || cmd == "x" -> host.onExAction(ExCommandAction.SaveAndQuit)
            cmd == "bn" || cmd == "bnext" -> host.onExAction(ExCommandAction.NextBuffer)
            cmd == "bp" || cmd == "bprev" || cmd == "bprevious" -> host.onExAction(ExCommandAction.PrevBuffer)
            cmd == "bd" || cmd == "bdelete" -> host.onExAction(ExCommandAction.CloseBuffer(force = false))
            cmd == "bd!" || cmd == "bdelete!" -> host.onExAction(ExCommandAction.CloseBuffer(force = true))
            cmd == "ls" || cmd == "buffers" -> host.onExAction(ExCommandAction.ListBuffers)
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

    private fun executeSortLines(startLine: Int, endLine: Int, rawFlags: String) {
        val from = startLine.coerceIn(0, buffer.lineCount - 1)
        val to = endLine.coerceIn(from, buffer.lineCount - 1)
        val reverse = rawFlags.startsWith("!")
        val flags = rawFlags.removePrefix("!").trim()
        val unique = 'u' in flags
        val ignoreCase = 'i' in flags
        val numeric = 'n' in flags

        val lines = (from..to).map { buffer.getLine(it) }
        val numRegex = Regex("-?\\d+")
        var sorted = when {
            numeric -> lines.sortedBy { line -> numRegex.find(line)?.value?.toLongOrNull() ?: Long.MAX_VALUE }
            ignoreCase -> lines.sortedBy { it.lowercase() }
            else -> lines.sorted()
        }
        if (reverse) sorted = sorted.reversed()
        if (unique) {
            sorted = if (ignoreCase) sorted.distinctBy { it.lowercase() } else sorted.distinct()
        }
        val replacement = sorted.joinToString("\n")
        val endPos = VimPos(to, buffer.getLineLength(to))
        val afterPos = VimPos(from, 0)
        undoManager.pushStandalone(cursor, afterPos, { apply ->
            apply(VimPos(from, 0), endPos, replacement)
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, afterPos)
        desiredCol = cursor.col
        recordChange(cursor)
        refreshSearchMatches()
    }

    private fun executeGlobalCommand(startLine: Int, endLine: Int, invert: Boolean, spec: String) {
        if (spec.isEmpty()) return
        val delim = spec[0]
        val parts = splitEscaped(spec.substring(1), delim)
        if (parts.isEmpty() || parts[0].isEmpty()) {
            statusMessage = "Invalid global command syntax"
            statusIsError = true
            return
        }
        val pattern = parts[0]
        val action = parts.getOrElse(1) { "" }.trim()
        if (action != "d" && action != "delete") {
            statusMessage = "Supported global action: d (delete)"
            statusIsError = true
            return
        }
        val regex = try {
            Regex(pattern)
        } catch (e: Exception) {
            statusMessage = "Invalid regex: ${e.message}"
            statusIsError = true
            return
        }

        val from = startLine.coerceIn(0, buffer.lineCount - 1)
        val to = endLine.coerceIn(from, buffer.lineCount - 1)
        val kept = mutableListOf<String>()
        var deletedCount = 0
        for (l in from..to) {
            val text = buffer.getLine(l)
            val matched = regex.containsMatchIn(text)
            val shouldDelete = if (invert) !matched else matched
            if (shouldDelete) deletedCount++ else kept.add(text)
        }
        if (deletedCount == 0) {
            statusMessage = "Pattern not found: $pattern"
            statusIsError = true
            return
        }

        val allLinesDeleted = kept.isEmpty()
        val afterPos = VimPos(from.coerceAtMost((buffer.lineCount - deletedCount - 1).coerceAtLeast(0)), 0)
        undoManager.pushStandalone(cursor, afterPos, { apply ->
            if (allLinesDeleted) {
                if (from == 0 && to >= buffer.lineCount - 1) {
                    apply(VimPos(0, 0), VimPos(to, buffer.getLineLength(to)), "")
                } else if (to < buffer.lineCount - 1) {
                    apply(VimPos(from, 0), VimPos(to + 1, 0), "")
                } else {
                    apply(VimPos(from - 1, buffer.getLineLength(from - 1)), VimPos(to, buffer.getLineLength(to)), "")
                }
            } else {
                apply(VimPos(from, 0), VimPos(to, buffer.getLineLength(to)), kept.joinToString("\n"))
            }
        }, buffer)
        cursor = VimMotions.clampNormalPos(buffer, afterPos)
        desiredCol = cursor.col
        statusMessage = "$deletedCount fewer line${if (deletedCount == 1) "" else "s"}"
        recordChange(cursor)
        refreshSearchMatches()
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

    private fun executeSubstituteOnRange(startLine: Int, endLine: Int, rest: String) {
        if (rest.isEmpty()) return
        val delim = rest[0]
        val parts = splitEscaped(rest.substring(1), delim)
        if (parts.size < 2) {
            statusMessage = "Invalid substitute syntax"
            statusIsError = true
            return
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
            return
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
            recordChange(cursor)
            refreshSearchMatches()
        } else {
            statusMessage = "Pattern not found: $pattern"
            statusIsError = true
        }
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

    // ==================== MARKS, JUMP LIST & CHANGE LIST ====================

    private fun resolveMark(ch: Char): VimPos? = when (ch) {
        '\'', '`' -> lastJumpMark
        else -> marks[ch]
    }

    private fun recordJump(from: VimPos) {
        lastJumpMark = from
        if (jumpIndex < jumpList.size) {
            while (jumpList.size > jumpIndex) jumpList.removeAt(jumpList.lastIndex)
        }
        if (jumpList.lastOrNull() != from) {
            jumpList.add(from)
            while (jumpList.size > 100) jumpList.removeAt(0)
        }
        jumpIndex = jumpList.size
    }

    private fun stepJumpList(delta: Int) {
        if (jumpList.isEmpty()) return
        if (delta < 0 && jumpIndex == jumpList.size) {
            if (jumpList.lastOrNull() != cursor) {
                jumpList.add(cursor)
                while (jumpList.size > 100) jumpList.removeAt(0)
            }
            jumpIndex = jumpList.lastIndex
        }
        val nextIdx = (jumpIndex + delta).coerceIn(0, jumpList.lastIndex)
        if (nextIdx == jumpIndex && delta > 0) return
        jumpIndex = nextIdx
        cursor = VimMotions.clampNormalPos(buffer, jumpList[jumpIndex])
        desiredCol = cursor.col
    }

    private fun recordChange(pos: VimPos) {
        if (changeList.lastOrNull()?.line == pos.line) {
            changeList[changeList.lastIndex] = pos
        } else {
            changeList.add(pos)
            while (changeList.size > 100) changeList.removeAt(0)
        }
        changeIndex = changeList.size
    }

    private fun stepChangeList(delta: Int) {
        if (changeList.isEmpty()) return
        val nextIdx = (changeIndex + delta).coerceIn(0, changeList.lastIndex)
        changeIndex = nextIdx
        cursor = VimMotions.clampNormalPos(buffer, changeList[changeIndex])
        desiredCol = cursor.col
    }

    // ==================== DOT REPEAT & HELPERS ====================

    private fun recordVisualRepeat(sel: VimVisualSelection, op: String, argChar: Char? = null) {
        if (isReplayingDot) return
        val lineSpan = sel.bottomLine - sel.topLine
        val colSpan = when (sel.mode) {
            VimMode.VISUAL_BLOCK -> sel.rightCol - sel.leftCol
            VimMode.VISUAL_CHAR -> if (lineSpan == 0) sel.end.col - sel.start.col else sel.end.col
            else -> 0
        }
        lastVisualRepeat = VisualRepeatRecord(sel.mode, lineSpan, colSpan, op, argChar)
        lastEditKeys = emptyList()
    }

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
            lastVisualRepeat = null
        }
    }

    private fun stopMacroRecording() {
        val reg = recordingMacroReg ?: return
        val lower = reg.lowercaseChar()
        val recorded = activeMacroKeys?.toList().orEmpty()
        recordingMacroReg = null
        activeMacroKeys = null
        macroRegisters[lower] = if (recordingMacroAppend) {
            macroRegisters[lower].orEmpty() + recorded
        } else {
            recorded
        }
        recordingMacroAppend = false
    }

    private fun replayMacro(reg: Char, repeatCount: Int) {
        val keys = macroRegisters[reg]
        if (keys.isNullOrEmpty()) {
            statusMessage = "Macro @$reg is empty"
            return
        }
        if (macroPlaybackDepth >= 20) {
            statusMessage = "Macro recursion limit reached"
            statusIsError = true
            return
        }
        lastPlayedMacroReg = reg
        val isOutermost = (macroPlaybackDepth == 0)
        if (isOutermost) {
            macroStepBudget = 50000
            undoManager.beginGroup(cursor)
        }
        macroPlaybackDepth++
        try {
            outer@ for (i in 0 until repeatCount) {
                for (k in keys) {
                    if (macroStepBudget <= 0) {
                        statusMessage = "Macro step limit reached"
                        statusIsError = true
                        break@outer
                    }
                    macroStepBudget--
                    onKey(k)
                }
            }
        } finally {
            macroPlaybackDepth--
            if (isOutermost) {
                undoManager.endGroup(cursor)
            }
        }
    }

    private fun replayLastEdit(repeatCount: Int) {
        val visRep = lastVisualRepeat
        if (visRep != null && lastEditKeys.isEmpty()) {
            isReplayingDot = true
            undoManager.beginGroup(cursor)
            try {
                repeat(repeatCount) {
                    val startLine = cursor.line
                    val endLine = (startLine + visRep.lineSpan).coerceAtMost(buffer.lineCount - 1)
                    val endCol = when (visRep.mode) {
                        VimMode.VISUAL_BLOCK -> cursor.col + visRep.colSpan
                        VimMode.VISUAL_CHAR -> if (visRep.lineSpan == 0) cursor.col + visRep.colSpan else visRep.colSpan
                        else -> 0
                    }
                    mode = visRep.mode
                    visualAnchor = cursor
                    cursor = VimMotions.clampNormalPos(buffer, VimPos(endLine, endCol))
                    when (visRep.op) {
                        "d" -> executeVisualDeleteOrYank(delete = true, change = false)
                        ">", "<" -> {
                            val s = currentVisualSelection()!!
                            exitVisualMode()
                            executeOperatorOnRange(visRep.op, VimPos(s.topLine, 0), VimPos(s.bottomLine, buffer.getLineLength(s.bottomLine)), linewise = true)
                        }
                        "=" -> {
                            val s = currentVisualSelection()!!
                            exitVisualMode()
                            executeAutoIndentLines(s.topLine, s.bottomLine)
                        }
                        "gq" -> {
                            val s = currentVisualSelection()!!
                            exitVisualMode()
                            executeReflowLines(s.topLine, s.bottomLine)
                        }
                        "r" -> replaceVisualSelection(visRep.argChar ?: ' ')
                        "gu", "gU", "g~" -> applyCaseToVisual(visRep.op)
                        else -> exitVisualMode()
                    }
                }
            } finally {
                undoManager.endGroup(cursor)
                isReplayingDot = false
            }
            return
        }
        if (lastEditKeys.isEmpty()) return
        isReplayingDot = true
        undoManager.beginGroup(cursor)
        try {
            repeat(repeatCount) {
                for (k in lastEditKeys) {
                    onKey(k)
                }
            }
        } finally {
            undoManager.endGroup(cursor)
            isReplayingDot = false
        }
    }

    private fun isValidRegisterName(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '0' || ch == '+' || ch == '*' || ch == '"'

    private fun regKeys(reg: Char?): List<VimKey> =
        if (reg == null) emptyList() else listOf(VimKey.CharKey('"'), VimKey.CharKey(reg))

    private fun writeRegister(entry: VimRegisterEntry, isYank: Boolean = false, explicitReg: Char? = null) {
        if (explicitReg == '_') return // Black-hole register: discard without touching unnamed/clipboard

        unnamedRegister = entry
        if (isYank && (explicitReg == null || explicitReg == '"' || explicitReg == '+' || explicitReg == '*')) {
            yankRegister = entry
        }

        val reg = explicitReg ?: return
        when (reg) {
            '+', '*' -> {
                host.setClipboardText(entry.text)
            }
            in 'a'..'z' -> {
                namedRegisters[reg] = entry
            }
            in 'A'..'Z' -> {
                val lower = reg.lowercaseChar()
                val existing = namedRegisters[lower]
                if (existing == null) {
                    namedRegisters[lower] = entry
                } else {
                    val sep = if (existing.linewise || entry.linewise) "\n" else ""
                    namedRegisters[lower] = VimRegisterEntry(
                        text = existing.text + sep + entry.text,
                        linewise = existing.linewise || entry.linewise
                    )
                }
            }
        }
    }

    private fun readRegister(explicitReg: Char? = null): VimRegisterEntry {
        return when {
            explicitReg == '_' -> VimRegisterEntry("")
            explicitReg == '0' -> yankRegister
            explicitReg == '+' || explicitReg == '*' -> {
                VimRegisterEntry(host.getClipboardText().orEmpty(), linewise = false)
            }
            explicitReg != null && (explicitReg in 'a'..'z' || explicitReg in 'A'..'Z') -> {
                namedRegisters[explicitReg.lowercaseChar()] ?: VimRegisterEntry("")
            }
            else -> unnamedRegister
        }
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
        selectedRegister = null
    }

    private fun buildPendingDisplay(): String {
        val sb = StringBuilder()
        selectedRegister?.let { sb.append('"').append(it) }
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
