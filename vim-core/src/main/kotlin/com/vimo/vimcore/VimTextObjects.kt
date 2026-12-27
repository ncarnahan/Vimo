package com.vimo.vimcore

internal data class TextObjectRange(
    val start: VimPos,
    val endExclusive: VimPos,
    val linewise: Boolean = false
)

internal object VimTextObjects {
    fun resolve(buffer: VimBuffer, cursor: VimPos, inner: Boolean, obj: Char): TextObjectRange? {
        return when (obj) {
            'w' -> wordObject(buffer, cursor, inner, bigWord = false)
            'W' -> wordObject(buffer, cursor, inner, bigWord = true)
            '"', '\'', '`' -> quoteObject(buffer, cursor, inner, obj)
            '(', ')', 'b' -> pairObject(buffer, cursor, inner, '(', ')')
            '[', ']' -> pairObject(buffer, cursor, inner, '[', ']')
            '{', '}', 'B' -> pairObject(buffer, cursor, inner, '{', '}')
            '<', '>' -> pairObject(buffer, cursor, inner, '<', '>')
            'p' -> paragraphObject(buffer, cursor, inner)
            else -> null
        }
    }

    private fun wordObject(buffer: VimBuffer, cursor: VimPos, inner: Boolean, bigWord: Boolean): TextObjectRange? {
        val text = buffer.getLine(cursor.line)
        if (text.isEmpty()) return null
        val col = cursor.col.coerceIn(0, text.lastIndex)

        fun cls(c: Char): CharClass = if (bigWord) {
            if (c.isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
        } else {
            VimMotions.charClass(c)
        }

        val targetCls = cls(text[col])
        var start = col
        while (start > 0 && cls(text[start - 1]) == targetCls) start--
        var end = col + 1
        while (end < text.length && cls(text[end]) == targetCls) end++

        if (!inner) {
            if (targetCls != CharClass.WHITESPACE) {
                var trailing = end
                while (trailing < text.length && text[trailing].isWhitespace()) trailing++
                if (trailing > end) {
                    end = trailing
                } else {
                    while (start > 0 && text[start - 1].isWhitespace()) start--
                }
            }
        }
        return TextObjectRange(VimPos(cursor.line, start), VimPos(cursor.line, end))
    }

    private fun quoteObject(buffer: VimBuffer, cursor: VimPos, inner: Boolean, quote: Char): TextObjectRange? {
        val text = buffer.getLine(cursor.line)
        if (text.isEmpty()) return null

        // Find quote positions (ignoring backslash-escaped quotes)
        val positions = mutableListOf<Int>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length) {
                i += 2
                continue
            }
            if (text[i] == quote) {
                positions.add(i)
            }
            i++
        }
        if (positions.size < 2) return null

        val col = cursor.col.coerceIn(0, text.lastIndex)
        var openIdx = -1
        var closeIdx = -1

        // Prefer enclosing pair (0-1, 2-3, ...)
        var p = 0
        while (p + 1 < positions.size) {
            val l = positions[p]
            val r = positions[p + 1]
            if (col in l..r) {
                openIdx = l
                closeIdx = r
                break
            }
            p += 2
        }

        // Fallback: next quote pair to the right on the same line
        if (openIdx == -1) {
            p = 0
            while (p + 1 < positions.size) {
                val l = positions[p]
                val r = positions[p + 1]
                if (l > col) {
                    openIdx = l
                    closeIdx = r
                    break
                }
                p += 2
            }
        }

        if (openIdx == -1 || closeIdx == -1) return null

        return if (inner) {
            TextObjectRange(VimPos(cursor.line, openIdx + 1), VimPos(cursor.line, closeIdx))
        } else {
            TextObjectRange(VimPos(cursor.line, openIdx), VimPos(cursor.line, closeIdx + 1))
        }
    }

    private fun pairObject(
        buffer: VimBuffer,
        cursor: VimPos,
        inner: Boolean,
        openCh: Char,
        closeCh: Char
    ): TextObjectRange? {
        val text = buffer.getText()
        val cursorOffset = posToOffset(buffer, cursor)

        // Walk backward to find unmatched openCh
        var depth = 0
        var openOffset = -1
        var i = cursorOffset.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        if (text.isEmpty()) return null

        if (text[i] == openCh) {
            openOffset = i
        } else {
            if (text[i] == closeCh) {
                // Cursor is right on closing delimiter: step back one before counting
                i--
            }
            while (i >= 0) {
                when (text[i]) {
                    closeCh -> depth++
                    openCh -> {
                        if (depth == 0) {
                            openOffset = i
                            break
                        }
                        depth--
                    }
                }
                i--
            }
        }

        // If not inside a pair, look forward on the current line for an opening delimiter
        if (openOffset == -1) {
            val lineText = buffer.getLine(cursor.line)
            val nextInLine = lineText.indexOf(openCh, cursor.col)
            if (nextInLine != -1) {
                openOffset = posToOffset(buffer, VimPos(cursor.line, nextInLine))
            }
        }
        if (openOffset == -1) return null

        // Walk forward from openOffset to matching closeCh
        depth = 0
        var closeOffset = -1
        for (j in openOffset until text.length) {
            when (text[j]) {
                openCh -> depth++
                closeCh -> {
                    depth--
                    if (depth == 0) {
                        closeOffset = j
                        break
                    }
                }
            }
        }
        if (closeOffset == -1) return null

        val startOff = if (inner) openOffset + 1 else openOffset
        val endOff = if (inner) closeOffset else closeOffset + 1
        return TextObjectRange(
            offsetToPos(buffer, startOff),
            offsetToPos(buffer, endOff)
        )
    }

    private fun paragraphObject(buffer: VimBuffer, cursor: VimPos, inner: Boolean): TextObjectRange? {
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)
        val curBlank = buffer.getLine(cursor.line).isBlank()

        var top = cursor.line
        while (top > 0 && buffer.getLine(top - 1).isBlank() == curBlank) top--
        var bottom = cursor.line
        while (bottom < lastLine && buffer.getLine(bottom + 1).isBlank() == curBlank) bottom++

        if (!inner && !curBlank) {
            var after = bottom
            while (after < lastLine && buffer.getLine(after + 1).isBlank()) after++
            if (after > bottom) {
                bottom = after
            } else {
                while (top > 0 && buffer.getLine(top - 1).isBlank()) top--
            }
        }

        return TextObjectRange(
            start = VimPos(top, 0),
            endExclusive = VimPos(bottom, buffer.getLineLength(bottom)),
            linewise = true
        )
    }

    private fun posToOffset(buffer: VimBuffer, pos: VimPos): Int {
        var offset = 0
        for (l in 0 until pos.line.coerceAtMost(buffer.lineCount - 1)) {
            offset += buffer.getLineLength(l) + 1
        }
        return offset + pos.col.coerceAtMost(buffer.getLineLength(pos.line))
    }

    private fun offsetToPos(buffer: VimBuffer, targetOffset: Int): VimPos {
        var remaining = targetOffset.coerceAtLeast(0)
        for (l in 0 until buffer.lineCount) {
            val len = buffer.getLineLength(l)
            if (remaining <= len) {
                return VimPos(l, remaining)
            }
            remaining -= (len + 1)
        }
        val last = (buffer.lineCount - 1).coerceAtLeast(0)
        return VimPos(last, buffer.getLineLength(last))
    }
}
