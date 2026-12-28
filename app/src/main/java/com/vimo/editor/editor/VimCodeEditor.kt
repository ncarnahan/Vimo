package com.vimo.editor.editor

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import androidx.core.view.inputmethod.EditorInfoCompat
import com.vimo.editor.ui.VimoTheme
import com.vimo.editor.ui.VimoThemes
import com.vimo.vimcore.ExCommandAction
import com.vimo.vimcore.ScrollKind
import com.vimo.vimcore.SpecialKey
import com.vimo.vimcore.VimEngine
import com.vimo.vimcore.VimHost
import com.vimo.vimcore.VimKey
import com.vimo.vimcore.VimMode
import com.vimo.vimcore.VimPos
import com.vimo.vimcore.VimUiState
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.ScrollEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import kotlin.math.max

class VimCodeEditor @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : CodeEditor(context, attrs) {

    var onVimStateChanged: ((VimUiState) -> Unit)? = null
    var onExAction: ((ExCommandAction) -> Unit)? = null
    var onBufferModified: (() -> Unit)? = null
    var onCtrlStickyConsumed: (() -> Unit)? = null
    var linkedGutter: RelativeLineNumberView? = null

    var ctrlStickyArmed: Boolean = false

    private var internalSync = false
    private var loadingDocument = false
    private var contentChangedDuringDispatch = false
    private var lastMode: VimMode = VimMode.NORMAL
    private var currentTheme: VimoTheme = VimoThemes.CATPPUCCIN_MOCHA
    private var lastGutterOffsetY: Int = Int.MIN_VALUE
    private var lastGutterCursorLine: Int = Int.MIN_VALUE
    private var lastGutterRowCount: Int = Int.MIN_VALUE
    private var pendingScrollCommand: ScrollKind? = null

    // IME composing & selection state (document char offsets, Insert mode only)
    private var imeComposingStart: Int = -1
    private var imeComposingEnd: Int = -1
    private var imeSelStart: Int = -1
    private var imeSelEnd: Int = -1
    private var imeBatchDepth: Int = 0
    private var imePendingSelectionUpdate: Boolean = false

    private val blockCursorPaint = Paint().apply { style = Paint.Style.FILL }
    private val visualSelPaint = Paint().apply { style = Paint.Style.FILL }
    private val searchMatchPaint = Paint().apply { style = Paint.Style.FILL }
    private val activeSearchPaint = Paint().apply { style = Paint.Style.FILL }
    private val composingUnderlinePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val vimHost = object : VimHost {
        override fun getClipboardText(): String? {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            return cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        }

        override fun setClipboardText(text: String) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Vimo", text))
        }

        override fun getViewportLineCount(): Int {
            val rh = rowHeight.coerceAtLeast(1)
            return (height / rh).coerceAtLeast(10)
        }

        override fun getViewportFirstLine(): Int =
            firstVisibleLine.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))

        override fun getViewportLastLine(): Int =
            lastVisibleLine.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))

        override fun moveDisplayLine(cursor: VimPos, deltaRows: Int, desiredCol: Int): VimPos? {
            val rowCount = layout.rowCount
            if (rowCount <= 0) return null
            val safeLine = cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
            val safeCol = cursor.col.coerceIn(0, text.getColumnCount(safeLine))
            val curRowIdx = layout.getRowIndexForPosition(text.getCharIndex(safeLine, safeCol))
            val curRow = layout.getRowAt(curRowIdx.coerceIn(0, rowCount - 1))
            val visualOffset = (safeCol - curRow.startColumn).coerceAtLeast(0)
            val targetRowIdx = (curRowIdx + deltaRows).coerceIn(0, rowCount - 1)
            val targetRow = layout.getRowAt(targetRowIdx)
            val maxColInRow = (targetRow.endColumn - 1).coerceAtLeast(targetRow.startColumn)
            val targetCol = (targetRow.startColumn + visualOffset).coerceIn(targetRow.startColumn, maxColInRow)
            return VimPos(targetRow.lineIndex, targetCol.coerceIn(0, text.getColumnCount(targetRow.lineIndex)))
        }

        override fun displayLineStart(cursor: VimPos): VimPos? {
            val rowCount = layout.rowCount
            if (rowCount <= 0) return null
            val safeLine = cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
            val safeCol = cursor.col.coerceIn(0, text.getColumnCount(safeLine))
            val rowIdx = layout.getRowIndexForPosition(text.getCharIndex(safeLine, safeCol)).coerceIn(0, rowCount - 1)
            val row = layout.getRowAt(rowIdx)
            return VimPos(row.lineIndex, row.startColumn)
        }

        override fun displayLineEnd(cursor: VimPos): VimPos? {
            val rowCount = layout.rowCount
            if (rowCount <= 0) return null
            val safeLine = cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
            val safeCol = cursor.col.coerceIn(0, text.getColumnCount(safeLine))
            val rowIdx = layout.getRowIndexForPosition(text.getCharIndex(safeLine, safeCol)).coerceIn(0, rowCount - 1)
            val row = layout.getRowAt(rowIdx)
            val endCol = (row.endColumn - 1).coerceAtLeast(row.startColumn)
            return VimPos(row.lineIndex, endCol.coerceIn(0, text.getColumnCount(row.lineIndex)))
        }

        override fun onExAction(action: ExCommandAction) {
            when (action) {
                is ExCommandAction.ScrollCommand -> {
                    pendingScrollCommand = action.kind
                }
                is ExCommandAction.SetOption -> {
                    when (action.name) {
                        "relativenumber" -> linkedGutter?.setRelativeMode(action.boolValue)
                        "wrap" -> setWordwrap(action.boolValue)
                    }
                    onExAction?.invoke(action)
                }
                else -> onExAction?.invoke(action)
            }
        }
    }

    val vimEngine: VimEngine = VimEngine(SoraVimBuffer(text), vimHost)

    val vimState: VimUiState
        get() = vimEngine.state

    init {
        isLineNumberEnabled = false
        isScalable = false
        isCursorAnimationEnabled = false
        isStickyTextSelection = true
        applyTheme(VimoThemes.CATPPUCCIN_MOCHA)
        updateCursorStyle(VimMode.NORMAL)

        subscribeAlways(SelectionChangeEvent::class.java) { ev ->
            if (internalSync) return@subscribeAlways
            val isUserTouchCause = ev.cause == SelectionChangeEvent.CAUSE_TAP ||
                ev.cause == SelectionChangeEvent.CAUSE_SELECTION_HANDLE ||
                ev.cause == SelectionChangeEvent.CAUSE_LONG_PRESS ||
                ev.cause == SelectionChangeEvent.CAUSE_MOUSE_INPUT
            if (!isUserTouchCause) return@subscribeAlways

            clearImeComposingState()
            val curMode = vimEngine.state.mode
            if (ev.isSelected) {
                if (curMode == VimMode.INSERT) {
                    imeSelStart = ev.left.index.coerceIn(0, text.length)
                    imeSelEnd = ev.right.index.coerceIn(imeSelStart, text.length)
                    vimEngine.setCursorFromTouch(VimPos(ev.right.line, ev.right.column))
                } else {
                    vimEngine.setVisualSelectionFromTouch(
                        VimPos(ev.left.line, ev.left.column),
                        VimPos(ev.right.line, ev.right.column)
                    )
                }
            } else {
                if (curMode == VimMode.VISUAL_CHAR || curMode == VimMode.VISUAL_LINE || curMode == VimMode.VISUAL_BLOCK) {
                    vimEngine.onKey(VimKey.Special(SpecialKey.ESCAPE))
                }
                vimEngine.setCursorFromTouch(VimPos(ev.left.line, ev.left.column))
            }

            // During handle dragging / long-press, avoid calling setSelection() back into Sora
            // so we don't cancel or fight the active drag gesture; just sync overlays, gutter & UI.
            val isHandleDrag = ev.cause == SelectionChangeEvent.CAUSE_SELECTION_HANDLE ||
                ev.cause == SelectionChangeEvent.CAUSE_LONG_PRESS
            syncFromEngine(scrollToCursor = false, updateSoraSelection = !isHandleDrag)
        }

        subscribeAlways(ScrollEvent::class.java) {
            linkedGutter?.invalidate()
        }

        subscribeAlways(ContentChangeEvent::class.java) {
            linkedGutter?.syncMetrics()
            linkedGutter?.invalidate()
            if (!loadingDocument) {
                contentChangedDuringDispatch = true
                if (!internalSync) {
                    onBufferModified?.invoke()
                }
            }
        }
    }

    fun applyTheme(theme: VimoTheme) {
        currentTheme = theme
        blockCursorPaint.color = theme.cursorColor
        visualSelPaint.color = theme.visualSelColor
        searchMatchPaint.color = theme.searchMatchColor
        activeSearchPaint.color = theme.activeSearchColor
        composingUnderlinePaint.color = theme.accent
        composingUnderlinePaint.strokeWidth = resources.displayMetrics.density * 1.5f
        colorScheme.setColor(EditorColorScheme.SELECTION_HANDLE, theme.accent)
        updateCursorStyle(vimEngine.state.mode)
        invalidate()
    }

    fun loadDocumentText(contentText: String, initialCursor: VimPos = VimPos(0, 0)) {
        clearImeComposingState()
        internalSync = true
        loadingDocument = true
        try {
            setText(contentText)
            vimEngine.attachBuffer(SoraVimBuffer(text), initialCursor)
        } finally {
            loadingDocument = false
            internalSync = false
        }
        syncFromEngine(scrollToCursor = true)
        linkedGutter?.syncMetrics()
        linkedGutter?.invalidate()
    }

    fun dispatchVimKey(key: VimKey) {
        contentChangedDuringDispatch = false
        internalSync = true
        try {
            vimEngine.onKey(key)
        } finally {
            internalSync = false
        }
        if (contentChangedDuringDispatch) {
            onBufferModified?.invoke()
        }
        syncFromEngine(scrollToCursor = true)
    }

    fun dispatchInsertCommit(committed: String) {
        if (committed.isEmpty()) return
        internalSync = true
        try {
            vimEngine.onInsertCommitText(committed)
        } finally {
            internalSync = false
        }
        onBufferModified?.invoke()
        syncFromEngine(scrollToCursor = true)
    }

    private fun currentCursorOffset(): Int {
        val st = vimEngine.state
        val safeLine = st.cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
        val safeCol = st.cursor.col.coerceIn(0, text.getColumnCount(safeLine))
        return text.getCharIndex(safeLine, safeCol).coerceIn(0, text.length)
    }

    private fun offsetToVimPos(offset: Int): VimPos {
        val clamped = offset.coerceIn(0, text.length)
        val cp = text.indexer.getCharPosition(clamped)
        return VimPos(cp.line, cp.column)
    }

    private fun clearImeComposingState() {
        imeComposingStart = -1
        imeComposingEnd = -1
        imeSelStart = -1
        imeSelEnd = -1
    }

    private fun notifyImmSelection() {
        if (imeBatchDepth > 0) {
            imePendingSelectionUpdate = true
            return
        }
        imePendingSelectionUpdate = false
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (vimEngine.state.mode == VimMode.INSERT) {
            val cur = currentCursorOffset()
            val sStart = if (imeSelStart >= 0) imeSelStart.coerceIn(0, text.length) else cur
            val sEnd = if (imeSelEnd >= 0) imeSelEnd.coerceIn(0, text.length) else cur
            val cStart = if (imeComposingStart >= 0) imeComposingStart.coerceIn(0, text.length) else -1
            val cEnd = if (imeComposingEnd >= 0) imeComposingEnd.coerceIn(0, text.length) else -1
            imm.updateSelection(this, sStart, sEnd, cStart, cEnd)
        }
    }

    private fun dispatchInsertReplaceOffsets(
        startOff: Int,
        endOff: Int,
        replacement: String,
        newCursorOffset: Int? = null
    ) {
        val docLen = text.length
        val fromOff = minOf(startOff, endOff).coerceIn(0, docLen)
        val toOff = maxOf(startOff, endOff).coerceIn(fromOff, docLen)
        val startPos = offsetToVimPos(fromOff)
        val endPos = offsetToVimPos(toOff)

        internalSync = true
        try {
            vimEngine.onInsertReplaceRange(startPos, endPos, replacement)
            if (newCursorOffset != null) {
                vimEngine.setCursorFromTouch(offsetToVimPos(newCursorOffset))
            }
        } finally {
            internalSync = false
        }
        onBufferModified?.invoke()
        syncFromEngine(scrollToCursor = true)
    }

    private fun setInsertCursorFromIme(offset: Int) {
        val pos = offsetToVimPos(offset)
        vimEngine.setCursorFromTouch(pos)
        syncFromEngine(scrollToCursor = true)
    }

    fun vimJumpToLine(lineIndex: Int) {
        vimEngine.setCursorFromTouch(VimPos(lineIndex, 0))
        syncFromEngine(scrollToCursor = true)
    }

    private fun keyEditedMode(prevMode: VimMode, key: VimKey): Boolean {
        if (prevMode == VimMode.INSERT || prevMode == VimMode.REPLACE) return true
        if (key is VimKey.CharKey && key.ch in setOf('x', 'X', 'd', 'c', 'p', 'P', 'u', 'r', 'J', '~', '.', 'o', 'O', '>', '<')) return true
        return false
    }

    private fun syncFromEngine(scrollToCursor: Boolean, updateSoraSelection: Boolean = true) {
        val st = vimEngine.state
        val safeLine = st.cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
        val safeCol = st.cursor.col.coerceIn(0, text.getColumnCount(safeLine))

        val scrollCmd = pendingScrollCommand
        pendingScrollCommand = null

        if (updateSoraSelection) {
            internalSync = true
            try {
                setSelection(safeLine, safeCol, scrollToCursor && scrollCmd == null)
            } finally {
                internalSync = false
            }
        }

        if (scrollCmd != null) {
            handleScrollCommand(scrollCmd)
        }

        if (st.mode != lastMode) {
            val wasRaw = isRawImeMode(lastMode)
            val nowRaw = isRawImeMode(st.mode)
            lastMode = st.mode
            clearImeComposingState()
            updateCursorStyle(st.mode)
            if (wasRaw != nowRaw) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.restartInput(this)
            }
        } else if (st.mode == VimMode.INSERT) {
            notifyImmSelection()
        }

        linkedGutter?.syncMetrics()
        linkedGutter?.invalidate()
        invalidate()
        onVimStateChanged?.invoke(st)
    }

    private fun isRawImeMode(mode: VimMode): Boolean =
        mode != VimMode.INSERT

    private fun updateCursorStyle(mode: VimMode) {
        val dp = resources.displayMetrics.density
        if (mode == VimMode.INSERT) {
            setCursorWidth(2.2f * dp)
            colorScheme.setColor(EditorColorScheme.SELECTION_INSERT, currentTheme.accent)
        } else {
            // Android Paint.setStrokeWidth(0f) still renders a 1px hairline; make SELECTION_INSERT
            // transparent in non-Insert modes so only our crisp block/underline cursor renders.
            setCursorWidth(0f)
            colorScheme.setColor(EditorColorScheme.SELECTION_INSERT, Color.TRANSPARENT)
        }
    }

    private fun handleScrollCommand(kind: ScrollKind) {
        val st = vimEngine.state
        val safeLine = st.cursor.line.coerceIn(0, (text.lineCount - 1).coerceAtLeast(0))
        val safeCol = st.cursor.col.coerceIn(0, text.getColumnCount(safeLine))
        val row = layout.getRowIndexForPosition(text.getCharIndex(safeLine, safeCol))
        val rowTop = getRowTop(row)
        val maxY = (layout.rowCount * rowHeight - height / 2).coerceAtLeast(0)
        val halfPagePx = (height / 2).coerceAtLeast(rowHeight)
        val fullPagePx = (height - rowHeight * 2).coerceAtLeast(rowHeight)

        val minVisY = (rowTop - height + rowHeight * 2).coerceIn(0, maxY)
        val maxVisY = rowTop.coerceIn(0, maxY)
        val low = minOf(minVisY, maxVisY)
        val high = maxOf(minVisY, maxVisY)

        val targetY = when (kind) {
            ScrollKind.CENTER -> (rowTop - height / 2 + rowHeight / 2).coerceIn(0, maxY)
            ScrollKind.TOP -> maxVisY
            ScrollKind.BOTTOM -> minVisY
            ScrollKind.HALF_PAGE_DOWN -> (offsetY + halfPagePx).coerceIn(low, high)
            ScrollKind.HALF_PAGE_UP -> (offsetY - halfPagePx).coerceIn(low, high)
            ScrollKind.PAGE_DOWN -> (offsetY + fullPagePx).coerceIn(low, high)
            ScrollKind.PAGE_UP -> (offsetY - fullPagePx).coerceIn(low, high)
        }
        scroller.forceFinished(true)
        scroller.startScroll(offsetX, offsetY, 0, targetY - offsetY, 110)
        postInvalidateOnAnimation()
        linkedGutter?.postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        val prevY = offsetY
        super.computeScroll()
        if (offsetY != prevY) {
            linkedGutter?.invalidate()
        }
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (t != oldt) {
            linkedGutter?.invalidate()
        }
    }

    // ==================== INPUT CONNECTION (SOFT KEYBOARD) ====================

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        val mode = vimEngine.state.mode
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        if (mode == VimMode.INSERT) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            val curOff = currentCursorOffset()
            outAttrs.initialSelStart = curOff
            outAttrs.initialSelEnd = curOff
            val docLen = text.length
            val winStart = (curOff - 512).coerceAtLeast(0)
            val winEnd = (curOff + 512).coerceAtMost(docLen)
            if (winEnd >= winStart) {
                val sub = text.subSequence(winStart, winEnd)
                EditorInfoCompat.setInitialSurroundingSubText(outAttrs, sub, winStart)
            }
        } else {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            outAttrs.initialSelStart = 0
            outAttrs.initialSelEnd = 0
        }
        return VimInputConnection(this)
    }

    private class VimInputConnection(
        private val target: VimCodeEditor
    ) : BaseInputConnection(target, false) {

        private var rawComposingText: String = ""
        private var composingLastJMs: Long = -1L

        private fun selStartOff(): Int {
            val cur = target.currentCursorOffset()
            return if (target.imeSelStart >= 0) target.imeSelStart.coerceIn(0, target.text.length) else cur
        }

        private fun selEndOff(): Int {
            val cur = target.currentCursorOffset()
            return if (target.imeSelEnd >= 0) target.imeSelEnd.coerceIn(0, target.text.length) else cur
        }

        private fun computeNewCursorOffset(replaceStart: Int, insertedLen: Int, newCursorPosition: Int): Int {
            return if (newCursorPosition > 0) {
                (replaceStart + insertedLen + newCursorPosition - 1).coerceIn(0, target.text.length + insertedLen)
            } else {
                (replaceStart + newCursorPosition).coerceAtLeast(0)
            }
        }

        override fun beginBatchEdit(): Boolean {
            target.imeBatchDepth++
            return true
        }

        override fun endBatchEdit(): Boolean {
            if (target.imeBatchDepth > 0) target.imeBatchDepth--
            if (target.imeBatchDepth == 0 && target.imePendingSelectionUpdate) {
                target.notifyImmSelection()
            }
            return target.imeBatchDepth > 0
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (target.vimEngine.state.mode != VimMode.INSERT || n <= 0) return ""
            val end = selStartOff()
            val start = (end - n).coerceAtLeast(0)
            return target.text.subSequence(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            if (target.vimEngine.state.mode != VimMode.INSERT || n <= 0) return ""
            val start = selEndOff()
            val end = (start + n).coerceAtMost(target.text.length)
            return target.text.subSequence(start, end)
        }

        override fun getSelectedText(flags: Int): CharSequence? {
            if (target.vimEngine.state.mode != VimMode.INSERT) return null
            val s = target.imeSelStart
            val e = target.imeSelEnd
            if (s >= 0 && e > s && e <= target.text.length) {
                return target.text.subSequence(s, e)
            }
            return null
        }

        @RequiresApi(Build.VERSION_CODES.S)
        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText {
            if (target.vimEngine.state.mode != VimMode.INSERT) {
                return SurroundingText("", 0, 0, 0)
            }
            val docLen = target.text.length
            val s = selStartOff().coerceIn(0, docLen)
            val e = selEndOff().coerceIn(s, docLen)
            val start = (s - beforeLength.coerceAtLeast(0)).coerceAtLeast(0)
            val end = (e + afterLength.coerceAtLeast(0)).coerceAtMost(docLen)
            val slice = target.text.subSequence(start, end)
            return SurroundingText(slice, s - start, e - start, start)
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            val out = ExtractedText()
            if (target.vimEngine.state.mode != VimMode.INSERT) {
                out.text = ""
                out.startOffset = 0
                out.selectionStart = 0
                out.selectionEnd = 0
                return out
            }
            val docLen = target.text.length
            val s = selStartOff().coerceIn(0, docLen)
            val e = selEndOff().coerceIn(s, docLen)
            val winStart = (s - 1024).coerceAtLeast(0)
            val winEnd = (e + 1024).coerceAtMost(docLen)
            out.text = target.text.subSequence(winStart, winEnd)
            out.startOffset = winStart
            out.selectionStart = s - winStart
            out.selectionEnd = e - winStart
            return out
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            if (target.vimEngine.state.mode != VimMode.INSERT) return true
            val docLen = target.text.length
            val s = minOf(start, end).coerceIn(0, docLen)
            val e = maxOf(start, end).coerceIn(s, docLen)
            if (s == e) {
                target.imeSelStart = -1
                target.imeSelEnd = -1
                target.setInsertCursorFromIme(s)
            } else {
                target.imeSelStart = s
                target.imeSelEnd = e
                target.setInsertCursorFromIme(e)
            }
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            if (target.vimEngine.state.mode != VimMode.INSERT) return true
            val docLen = target.text.length
            val s = minOf(start, end).coerceIn(0, docLen)
            val e = maxOf(start, end).coerceIn(s, docLen)
            if (s == e) {
                target.imeComposingStart = -1
                target.imeComposingEnd = -1
            } else {
                target.imeComposingStart = s
                target.imeComposingEnd = e
            }
            composingLastJMs = -1L
            target.notifyImmSelection()
            target.invalidate()
            return true
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        override fun replaceText(
            start: Int,
            end: Int,
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?
        ): Boolean {
            if (target.vimEngine.state.mode != VimMode.INSERT) {
                return commitText(text, newCursorPosition)
            }
            val s = text.toString()
            val docLen = target.text.length
            val from = minOf(start, end).coerceIn(0, docLen)
            val to = maxOf(start, end).coerceIn(from, docLen)
            target.clearImeComposingState()
            composingLastJMs = -1L
            val targetCur = computeNewCursorOffset(from, s.length, newCursorPosition)
            target.dispatchInsertReplaceOffsets(from, to, s, targetCur)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val s = text?.toString().orEmpty()
            val mode = target.vimEngine.state.mode
            if (mode == VimMode.INSERT) {
                if (target.ctrlStickyArmed && s.length == 1) {
                    target.ctrlStickyArmed = false
                    target.onCtrlStickyConsumed?.invoke()
                    target.clearImeComposingState()
                    target.dispatchVimKey(VimKey.CharKey(s[0], ctrl = true))
                    return true
                }

                val hasComposing = target.imeComposingStart >= 0 && target.imeComposingEnd >= target.imeComposingStart
                val hasSelection = target.imeSelStart >= 0 && target.imeSelEnd > target.imeSelStart
                if (!hasComposing && !hasSelection && s.length == 1 && newCursorPosition == 1) {
                    // Single character commit with no active region: route through VimEngine for jk -> Esc
                    target.dispatchVimKey(VimKey.CharKey(s[0]))
                    return true
                }

                val docLen = target.text.length
                val (rStart, rEnd) = when {
                    hasComposing -> target.imeComposingStart.coerceIn(0, docLen) to target.imeComposingEnd.coerceIn(0, docLen)
                    hasSelection -> target.imeSelStart.coerceIn(0, docLen) to target.imeSelEnd.coerceIn(0, docLen)
                    else -> {
                        val cur = target.currentCursorOffset()
                        cur to cur
                    }
                }
                target.clearImeComposingState()
                composingLastJMs = -1L
                val targetCur = computeNewCursorOffset(rStart, s.length, newCursorPosition)
                target.dispatchInsertReplaceOffsets(rStart, rEnd, s, targetCur)
                return true
            }

            // Raw modes (Normal / Visual / Replace / Command / Search)
            rawComposingText = ""
            for (ch in s) {
                if (ch == '\n') {
                    target.dispatchVimKey(VimKey.Special(SpecialKey.ENTER))
                } else {
                    val ctrl = target.ctrlStickyArmed
                    if (ctrl) {
                        target.ctrlStickyArmed = false
                        target.onCtrlStickyConsumed?.invoke()
                    }
                    target.dispatchVimKey(VimKey.CharKey(ch, ctrl = ctrl))
                }
            }
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val s = text?.toString().orEmpty()
            val mode = target.vimEngine.state.mode
            if (mode != VimMode.INSERT) {
                val delta = if (s.startsWith(rawComposingText)) s.substring(rawComposingText.length) else s
                rawComposingText = s
                if (delta.isNotEmpty()) {
                    commitText(delta, 1)
                    rawComposingText = ""
                }
                return true
            }

            val docLen = target.text.length
            val hasComposing = target.imeComposingStart >= 0 && target.imeComposingEnd >= target.imeComposingStart
            val hasSelection = target.imeSelStart >= 0 && target.imeSelEnd > target.imeSelStart
            val (rStart, rEnd) = when {
                hasComposing -> target.imeComposingStart.coerceIn(0, docLen) to target.imeComposingEnd.coerceIn(0, docLen)
                hasSelection -> target.imeSelStart.coerceIn(0, docLen) to target.imeSelEnd.coerceIn(0, docLen)
                else -> {
                    val cur = target.currentCursorOffset()
                    cur to cur
                }
            }
            val oldComposing = if (hasComposing && rEnd >= rStart) {
                target.text.subSequence(rStart, rEnd).toString()
            } else {
                ""
            }

            // Timed jk -> Esc even when Gboard composes "j" -> "jk"
            val now = System.currentTimeMillis()
            if (target.vimEngine.jkTimeoutMs > 0L &&
                oldComposing.endsWith("j") && s == "${oldComposing}k" &&
                composingLastJMs >= 0L && (now - composingLastJMs) <= target.vimEngine.jkTimeoutMs
            ) {
                val prefixWithoutJ = oldComposing.dropLast(1)
                target.clearImeComposingState()
                composingLastJMs = -1L
                target.dispatchInsertReplaceOffsets(rStart, rEnd, prefixWithoutJ, rStart + prefixWithoutJ.length)
                target.dispatchVimKey(VimKey.Special(SpecialKey.ESCAPE))
                return true
            }

            if (s == "${oldComposing}j" || (oldComposing.isEmpty() && s == "j")) {
                composingLastJMs = now
            } else {
                composingLastJMs = -1L
            }

            target.imeSelStart = -1
            target.imeSelEnd = -1
            if (s.isEmpty()) {
                target.imeComposingStart = -1
                target.imeComposingEnd = -1
            } else {
                target.imeComposingStart = rStart
                target.imeComposingEnd = rStart + s.length
            }
            val targetCur = computeNewCursorOffset(rStart, s.length, newCursorPosition)
            target.dispatchInsertReplaceOffsets(rStart, rEnd, s, targetCur)
            return true
        }

        override fun finishComposingText(): Boolean {
            rawComposingText = ""
            composingLastJMs = -1L
            if (target.imeComposingStart >= 0 || target.imeComposingEnd >= 0) {
                target.imeComposingStart = -1
                target.imeComposingEnd = -1
                target.notifyImmSelection()
                target.invalidate()
            }
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val mode = target.vimEngine.state.mode
            if (mode == VimMode.INSERT) {
                val docLen = target.text.length
                val s = selStartOff().coerceIn(0, docLen)
                val e = selEndOff().coerceIn(s, docLen)
                val delStart = (s - beforeLength.coerceAtLeast(0)).coerceAtLeast(0)
                val delEnd = (e + afterLength.coerceAtLeast(0)).coerceAtMost(docLen)
                if (delEnd > delStart) {
                    target.clearImeComposingState()
                    composingLastJMs = -1L
                    target.dispatchInsertReplaceOffsets(delStart, delEnd, "", delStart)
                }
                return true
            }
            repeat(beforeLength.coerceAtLeast(0)) {
                target.dispatchVimKey(VimKey.Special(SpecialKey.BACKSPACE))
            }
            repeat(afterLength.coerceAtLeast(0)) {
                target.dispatchVimKey(VimKey.Special(SpecialKey.DELETE))
            }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (target.vimEngine.state.mode != VimMode.INSERT) {
                return deleteSurroundingText(beforeLength, afterLength)
            }
            val docLen = target.text.length
            val s = selStartOff().coerceIn(0, docLen)
            val e = selEndOff().coerceIn(s, docLen)
            var delStart = s
            var remainingBefore = beforeLength.coerceAtLeast(0)
            while (remainingBefore > 0 && delStart > 0) {
                delStart--
                if (delStart > 0 && Character.isLowSurrogate(target.text[delStart]) && Character.isHighSurrogate(target.text[delStart - 1])) {
                    delStart--
                }
                remainingBefore--
            }
            var delEnd = e
            var remainingAfter = afterLength.coerceAtLeast(0)
            while (remainingAfter > 0 && delEnd < docLen) {
                if (delEnd + 1 < docLen && Character.isHighSurrogate(target.text[delEnd]) && Character.isLowSurrogate(target.text[delEnd + 1])) {
                    delEnd += 2
                } else {
                    delEnd++
                }
                remainingAfter--
            }
            return deleteSurroundingText(s - delStart, delEnd - e)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                return target.handleAndroidKeyEvent(event)
            }
            return true
        }
    }

    // ==================== HARDWARE KEYBOARD ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleAndroidKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    fun handleAndroidKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_BACK
        ) {
            return false
        }
        if (KeyEvent.isModifierKey(keyCode)) return false

        val ctrl = event.isCtrlPressed || ctrlStickyArmed
        val special = when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> SpecialKey.ESCAPE
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> SpecialKey.ENTER
            KeyEvent.KEYCODE_DEL -> SpecialKey.BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> SpecialKey.DELETE
            KeyEvent.KEYCODE_TAB -> SpecialKey.TAB
            KeyEvent.KEYCODE_DPAD_LEFT -> SpecialKey.LEFT
            KeyEvent.KEYCODE_DPAD_DOWN -> SpecialKey.DOWN
            KeyEvent.KEYCODE_DPAD_UP -> SpecialKey.UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> SpecialKey.RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> SpecialKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> SpecialKey.END
            KeyEvent.KEYCODE_PAGE_UP -> SpecialKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> SpecialKey.PAGE_DOWN
            else -> null
        }

        if (special != null) {
            if (ctrlStickyArmed) {
                ctrlStickyArmed = false
                onCtrlStickyConsumed?.invoke()
            }
            dispatchVimKey(VimKey.Special(special, ctrl = ctrl, shift = event.isShiftPressed))
            return true
        }

        val unicode = if (ctrl) {
            event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_MASK.inv())
        } else {
            event.getUnicodeChar(event.metaState)
        }
        if (unicode > 0) {
            if (ctrlStickyArmed) {
                ctrlStickyArmed = false
                onCtrlStickyConsumed?.invoke()
            }
            dispatchVimKey(VimKey.CharKey(unicode.toChar(), ctrl = ctrl, alt = event.isAltPressed))
            return true
        }
        return false
    }

    // ==================== CUSTOM OVERLAY RENDERING ====================

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Keep the sibling relative-line-number gutter locked frame-for-frame during
        // fast flings, OverScroller animations (C-d/C-u/G/gg/zz), and word-wrap reflows.
        val curOffsetY = offsetY
        val curCursorLine = vimEngine.state.cursor.line
        val curRowCount = layout.rowCount
        if (curOffsetY != lastGutterOffsetY || curCursorLine != lastGutterCursorLine || curRowCount != lastGutterRowCount) {
            lastGutterOffsetY = curOffsetY
            lastGutterCursorLine = curCursorLine
            lastGutterRowCount = curRowCount
            linkedGutter?.postInvalidateOnAnimation()
        }

        // EditorRenderer.draw() temporarily translates by (+offsetX, +offsetY) to cancel
        // Android View's (-mScrollX, -mScrollY) translation, then restores the canvas.
        // Mirror that exact transform here so viewport coords from getCharOffsetX/Y align 1:1.
        val saveCount = canvas.save()
        canvas.translate(offsetX.toFloat(), offsetY.toFloat())
        try {
            drawVimOverlays(canvas)
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    private fun drawVimOverlays(canvas: Canvas) {
        val st = vimEngine.state
        val lineCount = text.lineCount.coerceAtLeast(1)
        val firstLine = firstVisibleLine.coerceIn(0, lineCount - 1)
        val lastLine = lastVisibleLine.coerceIn(firstLine, lineCount - 1)
        val rh = rowHeight.toFloat()
        val halfSpacing = lineSpacingPixels / 2f
        val charW = textPaint.measureText("M").coerceAtLeast(8f)

        // 1. Search match highlights
        if (st.searchHighlighted && st.searchMatches.isNotEmpty()) {
            for (m in st.searchMatches) {
                if (m.line < firstLine || m.line > lastLine) continue
                val lineLen = text.getColumnCount(m.line)
                val sCol = m.startCol.coerceIn(0, lineLen)
                val eCol = m.endCol.coerceIn(sCol, lineLen)
                val isCurrent = m.line == st.cursor.line && m.startCol == st.cursor.col
                val paint = if (isCurrent) activeSearchPaint else searchMatchPaint
                drawLogicalSpan(canvas, m.line, sCol, eCol, rh, halfSpacing, charW, paint)
            }
        }

        // 2. Visual selection overlay (Char / Line / Block)
        st.visualSelection?.let { sel ->
            when (sel.mode) {
                VimMode.VISUAL_LINE -> {
                    val rowCount = layout.rowCount
                    if (rowCount > 0) {
                        val fRow = firstVisibleRow.coerceIn(0, rowCount - 1)
                        val lRow = lastVisibleRow.coerceIn(fRow, rowCount - 1)
                        val scrollY = offsetY.toFloat()
                        for (r in fRow..lRow) {
                            val row = layout.getRowAt(r)
                            if (row.lineIndex in sel.topLine..sel.bottomLine) {
                                val top = getRowTop(r) - scrollY
                                val bottom = getRowBottom(r) - scrollY
                                canvas.drawRect(0f, top, width.toFloat(), bottom, visualSelPaint)
                            }
                        }
                    }
                }
                VimMode.VISUAL_BLOCK -> {
                    val drawStartLine = sel.topLine.coerceAtLeast(firstLine)
                    val drawEndLine = sel.bottomLine.coerceAtMost(lastLine)
                    for (l in drawStartLine..drawEndLine) {
                        val lineLen = text.getColumnCount(l)
                        val cStart = sel.leftCol.coerceAtMost(lineLen)
                        val cEnd = (sel.rightCol + 1).coerceAtMost(lineLen)
                        val x1 = getCharOffsetX(l, cStart) + if (sel.leftCol > lineLen) (sel.leftCol - lineLen) * charW else 0f
                        val yBottom = getCharOffsetY(l, cStart)
                        val yTop = yBottom - rh
                        val widthChars = (sel.rightCol - sel.leftCol + 1).coerceAtLeast(1)
                        val x2 = if (cEnd > cStart && getCharOffsetY(l, cEnd) == yBottom) {
                            getCharOffsetX(l, cEnd)
                        } else {
                            x1 + widthChars * charW
                        }
                        canvas.drawRect(x1, yTop + halfSpacing, max(x1 + charW, x2), yBottom - halfSpacing, visualSelPaint)
                    }
                }
                VimMode.VISUAL_CHAR -> {
                    val drawStartLine = sel.topLine.coerceAtLeast(firstLine)
                    val drawEndLine = sel.bottomLine.coerceAtMost(lastLine)
                    for (l in drawStartLine..drawEndLine) {
                        val lineLen = text.getColumnCount(l)
                        val cStart = if (l == sel.start.line) sel.start.col.coerceAtMost(lineLen) else 0
                        val cEnd = if (l == sel.end.line) (sel.end.col + 1).coerceAtMost(lineLen) else lineLen
                        drawLogicalSpan(canvas, l, cStart, cEnd, rh, halfSpacing, charW, visualSelPaint)
                    }
                }
                else -> {}
            }
        }

        // 3. Block cursor (Normal / Visual) or underline cursor (Replace), or IME composing underline (Insert)
        if (st.mode == VimMode.INSERT && imeComposingStart >= 0 && imeComposingEnd > imeComposingStart && imeComposingEnd <= text.length) {
            val cStartPos = offsetToVimPos(imeComposingStart)
            val cEndPos = offsetToVimPos(imeComposingEnd)
            if (cStartPos.line == cEndPos.line && cStartPos.line in firstLine..lastLine) {
                val x1 = getCharOffsetX(cStartPos.line, cStartPos.col)
                val y1Bottom = getCharOffsetY(cStartPos.line, cStartPos.col)
                val y2Bottom = getCharOffsetY(cEndPos.line, cEndPos.col)
                if (y1Bottom == y2Bottom) {
                    val x2 = max(x1 + charW, getCharOffsetX(cEndPos.line, cEndPos.col))
                    val lineY = y1Bottom - halfSpacing - resources.displayMetrics.density
                    canvas.drawLine(x1, lineY, x2, lineY, composingUnderlinePaint)
                }
            }
        } else if (st.mode != VimMode.INSERT) {
            val cLine = st.cursor.line.coerceIn(0, lineCount - 1)
            val lineLen = text.getColumnCount(cLine)
            val cCol = st.cursor.col.coerceIn(0, lineLen)
            val x1 = getCharOffsetX(cLine, cCol)
            val yBottom = getCharOffsetY(cLine, cCol)
            val yTop = yBottom - rh
            val x2 = if (cCol < lineLen && getCharOffsetY(cLine, cCol + 1) == yBottom) {
                val nextX = getCharOffsetX(cLine, cCol + 1)
                if (nextX > x1) nextX else x1 + charW
            } else {
                x1 + charW
            }
            if (st.mode == VimMode.REPLACE) {
                val barH = resources.displayMetrics.density * 3f
                canvas.drawRect(x1, yBottom - halfSpacing - barH, x2, yBottom - halfSpacing, blockCursorPaint)
            } else {
                canvas.drawRect(x1, yTop + halfSpacing, x2, yBottom - halfSpacing, blockCursorPaint)
            }
        }
    }

    private fun drawLogicalSpan(
        canvas: Canvas,
        line: Int,
        startCol: Int,
        endCol: Int,
        rowH: Float,
        halfSpacing: Float,
        charW: Float,
        paint: Paint
    ) {
        val x1 = getCharOffsetX(line, startCol)
        val y1Bottom = getCharOffsetY(line, startCol)
        if (endCol <= startCol) {
            canvas.drawRect(x1, y1Bottom - rowH + halfSpacing, x1 + charW, y1Bottom - halfSpacing, paint)
            return
        }
        val y2Bottom = getCharOffsetY(line, endCol)
        if (y1Bottom == y2Bottom) {
            val x2 = max(x1 + charW, getCharOffsetX(line, endCol))
            canvas.drawRect(x1, y1Bottom - rowH + halfSpacing, x2, y1Bottom - halfSpacing, paint)
            return
        }
        // Span crosses wrapped visual rows within the same logical line
        val rowCount = layout.rowCount
        if (rowCount <= 0) return
        val fRow = firstVisibleRow.coerceIn(0, rowCount - 1)
        val lRow = lastVisibleRow.coerceIn(fRow, rowCount - 1)
        val scrollY = offsetY.toFloat()
        for (r in fRow..lRow) {
            val row = layout.getRowAt(r)
            if (row.lineIndex != line) continue
            val segStart = max(startCol, row.startColumn)
            val segEnd = minOf(endCol, row.endColumn)
            if (segEnd <= segStart) continue
            val top = getRowTop(r) - scrollY + halfSpacing
            val bottom = getRowBottom(r) - scrollY - halfSpacing
            val sx = getCharOffsetX(line, segStart)
            val ex = if (segEnd < row.endColumn) {
                max(sx + charW, getCharOffsetX(line, segEnd))
            } else {
                max(sx + charW, getCharOffsetX(line, (segEnd - 1).coerceAtLeast(segStart)) + charW)
            }
            canvas.drawRect(sx, top, ex, bottom, paint)
        }
    }
}
