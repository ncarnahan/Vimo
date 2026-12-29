package com.vimo.vimcore

data class VimPos(val line: Int, val col: Int) : Comparable<VimPos> {
    override fun compareTo(other: VimPos): Int {
        val lineCmp = line.compareTo(other.line)
        return if (lineCmp != 0) lineCmp else col.compareTo(other.col)
    }
}

enum class SpecialKey {
    ESCAPE,
    ENTER,
    BACKSPACE,
    DELETE,
    TAB,
    LEFT,
    DOWN,
    UP,
    RIGHT,
    HOME,
    END,
    PAGE_UP,
    PAGE_DOWN
}

sealed interface VimKey {
    data class CharKey(
        val ch: Char,
        val ctrl: Boolean = false,
        val alt: Boolean = false
    ) : VimKey

    data class Special(
        val key: SpecialKey,
        val ctrl: Boolean = false,
        val shift: Boolean = false
    ) : VimKey
}

data class VimRegisterEntry(
    val text: String,
    val linewise: Boolean = false,
    val blockLines: List<String>? = null
)

data class VimVisualSelection(
    val mode: VimMode,
    val anchor: VimPos,
    val cursor: VimPos
) {
    val start: VimPos get() = if (anchor <= cursor) anchor else cursor
    val end: VimPos get() = if (anchor <= cursor) cursor else anchor
    val topLine: Int get() = minOf(anchor.line, cursor.line)
    val bottomLine: Int get() = maxOf(anchor.line, cursor.line)
    val leftCol: Int get() = minOf(anchor.col, cursor.col)
    val rightCol: Int get() = maxOf(anchor.col, cursor.col)
}

data class SearchMatch(
    val line: Int,
    val startCol: Int,
    val endCol: Int
)

sealed interface ExCommandAction {
    data object Save : ExCommandAction
    data class SaveAs(val path: String) : ExCommandAction
    data class Quit(val force: Boolean = false) : ExCommandAction
    data object SaveAndQuit : ExCommandAction
    data class EditFile(val path: String) : ExCommandAction
    data object NextBuffer : ExCommandAction
    data object PrevBuffer : ExCommandAction
    data class CloseBuffer(val force: Boolean = false) : ExCommandAction
    data object ListBuffers : ExCommandAction
    data object QuickOpen : ExCommandAction
    data class SetOption(val name: String, val boolValue: Boolean) : ExCommandAction
    data class ScrollCommand(val kind: ScrollKind) : ExCommandAction
}

enum class ScrollKind {
    CENTER,
    TOP,
    BOTTOM,
    HALF_PAGE_DOWN,
    HALF_PAGE_UP,
    PAGE_DOWN,
    PAGE_UP
}

data class VimUiState(
    val mode: VimMode = VimMode.NORMAL,
    val cursor: VimPos = VimPos(0, 0),
    val pendingKeys: String = "",
    val commandPrefix: String = "",
    val commandText: String = "",
    val statusMessage: String = "",
    val isError: Boolean = false,
    val visualSelection: VimVisualSelection? = null,
    val searchPattern: String? = null,
    val searchHighlighted: Boolean = false,
    val searchMatches: List<SearchMatch> = emptyList(),
    val relativeNumbers: Boolean = true,
    val wordWrap: Boolean = true,
    val recordingMacro: Char? = null
)

interface VimHost {
    fun getClipboardText(): String? = null
    fun setClipboardText(text: String) {}
    fun getViewportLineCount(): Int = 30
    fun getViewportFirstLine(): Int = 0
    fun getViewportLastLine(): Int = Int.MAX_VALUE
    fun moveDisplayLine(cursor: VimPos, deltaRows: Int, desiredCol: Int): VimPos? = null
    fun displayLineStart(cursor: VimPos): VimPos? = null
    fun displayLineEnd(cursor: VimPos): VimPos? = null
    fun onExAction(action: ExCommandAction) {}
}
