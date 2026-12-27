package com.vimo.editor.editor

import com.vimo.vimcore.VimBuffer
import com.vimo.vimcore.VimPos
import io.github.rosemoe.sora.text.Content

class SoraVimBuffer(private val content: Content) : VimBuffer {
    override val lineCount: Int
        get() = content.lineCount.coerceAtLeast(1)

    override fun getLine(line: Int): String {
        val safeLine = line.coerceIn(0, (content.lineCount - 1).coerceAtLeast(0))
        return content.getLineString(safeLine)
    }

    override fun getLineLength(line: Int): Int {
        val safeLine = line.coerceIn(0, (content.lineCount - 1).coerceAtLeast(0))
        return content.getColumnCount(safeLine)
    }

    override fun getText(): String = content.toString()

    override fun getTextRange(start: VimPos, end: VimPos): String {
        val s = clamp(start)
        val e = clamp(end)
        if (s >= e) return ""
        val startIdx = content.getCharIndex(s.line, s.col)
        val endIdx = content.getCharIndex(e.line, e.col)
        if (endIdx <= startIdx) return ""
        return content.subSequence(startIdx, endIdx).toString()
    }

    override fun replace(start: VimPos, end: VimPos, replacement: String) {
        val s = clamp(start)
        val e = clamp(end)
        val from = if (s <= e) s else e
        val to = if (s <= e) e else s
        content.replace(from.line, from.col, to.line, to.col, replacement)
    }

    private fun clamp(pos: VimPos): VimPos {
        val line = pos.line.coerceIn(0, (content.lineCount - 1).coerceAtLeast(0))
        val col = pos.col.coerceIn(0, content.getColumnCount(line))
        return VimPos(line, col)
    }
}
