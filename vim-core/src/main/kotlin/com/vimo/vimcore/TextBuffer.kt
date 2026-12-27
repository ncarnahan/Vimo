package com.vimo.vimcore

interface VimBuffer {
    val lineCount: Int
    fun getLine(line: Int): String
    fun getLineLength(line: Int): Int = getLine(line).length
    fun getText(): String
    fun getTextRange(start: VimPos, end: VimPos): String
    fun replace(start: VimPos, end: VimPos, replacement: String)
    fun insert(pos: VimPos, text: String) = replace(pos, pos, text)
    fun delete(start: VimPos, end: VimPos) = replace(start, end, "")
}

class InMemoryVimBuffer(initialText: String = "") : VimBuffer {
    private val lines: MutableList<String> = mutableListOf()

    init {
        setText(initialText)
    }

    fun setText(text: String) {
        lines.clear()
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        lines.addAll(normalized.split("\n"))
        if (lines.isEmpty()) lines.add("")
    }

    override val lineCount: Int
        get() = lines.size

    override fun getLine(line: Int): String {
        if (lines.isEmpty()) return ""
        return lines[line.coerceIn(0, lines.lastIndex)]
    }

    override fun getText(): String = lines.joinToString("\n")

    override fun getTextRange(start: VimPos, end: VimPos): String {
        val s = clampPos(start)
        val e = clampPos(end)
        if (s >= e) return ""
        if (s.line == e.line) {
            return lines[s.line].substring(s.col, e.col)
        }
        val sb = StringBuilder()
        sb.append(lines[s.line].substring(s.col))
        for (l in (s.line + 1) until e.line) {
            sb.append('\n').append(lines[l])
        }
        sb.append('\n').append(lines[e.line].substring(0, e.col))
        return sb.toString()
    }

    override fun replace(start: VimPos, end: VimPos, replacement: String) {
        val s = clampPos(start)
        val e = clampPos(end)
        val from = if (s <= e) s else e
        val to = if (s <= e) e else s

        val prefix = lines[from.line].substring(0, from.col)
        val suffix = lines[to.line].substring(to.col)
        val normalized = replacement.replace("\r\n", "\n").replace("\r", "\n")
        val combined = prefix + normalized + suffix
        val newLines = combined.split("\n")

        for (i in to.line downTo from.line) {
            lines.removeAt(i)
        }
        lines.addAll(from.line, newLines)
        if (lines.isEmpty()) lines.add("")
    }

    private fun clampPos(pos: VimPos): VimPos {
        val line = pos.line.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val col = pos.col.coerceIn(0, lines[line].length)
        return VimPos(line, col)
    }
}
