package com.vimo.vimcore

internal data class MotionResult(
    val target: VimPos,
    val inclusive: Boolean = false,
    val linewise: Boolean = false,
    val updateDesiredCol: Boolean = true
)

internal enum class CharClass {
    WHITESPACE,
    WORD,
    PUNCT
}

internal object VimMotions {
    fun charClass(c: Char): CharClass = when {
        c.isWhitespace() -> CharClass.WHITESPACE
        c.isLetterOrDigit() || c == '_' -> CharClass.WORD
        else -> CharClass.PUNCT
    }

    fun clampNormalPos(buffer: VimBuffer, pos: VimPos): VimPos {
        val line = pos.line.coerceIn(0, (buffer.lineCount - 1).coerceAtLeast(0))
        val len = buffer.getLineLength(line)
        val col = if (len == 0) 0 else pos.col.coerceIn(0, len - 1)
        return VimPos(line, col)
    }

    fun clampInsertPos(buffer: VimBuffer, pos: VimPos): VimPos {
        val line = pos.line.coerceIn(0, (buffer.lineCount - 1).coerceAtLeast(0))
        val len = buffer.getLineLength(line)
        return VimPos(line, pos.col.coerceIn(0, len))
    }

    fun firstNonBlankCol(lineText: String): Int {
        val idx = lineText.indexOfFirst { !it.isWhitespace() }
        return if (idx == -1) 0 else idx
    }

    fun lastNonBlankCol(lineText: String): Int {
        val idx = lineText.indexOfLast { !it.isWhitespace() }
        return if (idx == -1) 0 else idx
    }

    fun moveLeft(buffer: VimBuffer, cursor: VimPos, count: Int): MotionResult {
        val col = (cursor.col - count).coerceAtLeast(0)
        return MotionResult(VimPos(cursor.line, col), inclusive = false)
    }

    fun moveRight(buffer: VimBuffer, cursor: VimPos, count: Int, allowPastEnd: Boolean = false): MotionResult {
        val len = buffer.getLineLength(cursor.line)
        val maxCol = if (allowPastEnd) len else (len - 1).coerceAtLeast(0)
        val col = (cursor.col + count).coerceAtMost(maxCol)
        return MotionResult(VimPos(cursor.line, col), inclusive = false)
    }

    fun moveDown(buffer: VimBuffer, cursor: VimPos, count: Int, desiredCol: Int): MotionResult {
        val line = (cursor.line + count).coerceAtMost((buffer.lineCount - 1).coerceAtLeast(0))
        val len = buffer.getLineLength(line)
        val col = if (len == 0) 0 else desiredCol.coerceIn(0, len - 1)
        return MotionResult(VimPos(line, col), linewise = true, updateDesiredCol = false)
    }

    fun moveUp(buffer: VimBuffer, cursor: VimPos, count: Int, desiredCol: Int): MotionResult {
        val line = (cursor.line - count).coerceAtLeast(0)
        val len = buffer.getLineLength(line)
        val col = if (len == 0) 0 else desiredCol.coerceIn(0, len - 1)
        return MotionResult(VimPos(line, col), linewise = true, updateDesiredCol = false)
    }

    fun wordForward(buffer: VimBuffer, start: VimPos, count: Int, bigWord: Boolean, forChangeOperator: Boolean = false): MotionResult {
        if (forChangeOperator) {
            return wordEnd(buffer, start, count, bigWord)
        }
        var line = start.line
        var col = start.col
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)

        repeat(count) {
            val text = buffer.getLine(line)
            if (text.isEmpty() || col >= text.length) {
                if (line < lastLine) {
                    line++
                    col = firstNonBlankCol(buffer.getLine(line))
                } else {
                    col = text.length
                }
            } else {
                val startClass = if (bigWord) {
                    if (text[col].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                } else {
                    charClass(text[col])
                }
                if (startClass != CharClass.WHITESPACE) {
                    while (col < text.length) {
                        val c = if (bigWord) {
                            if (text[col].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                        } else {
                            charClass(text[col])
                        }
                        if (c != startClass) break
                        col++
                    }
                }
                while (col < text.length && text[col].isWhitespace()) {
                    col++
                }
                while (col >= buffer.getLineLength(line) && line < lastLine) {
                    line++
                    val nextText = buffer.getLine(line)
                    if (nextText.isEmpty()) {
                        col = 0
                        break
                    }
                    col = 0
                    while (col < nextText.length && nextText[col].isWhitespace()) col++
                    if (col < nextText.length) break
                }
            }
        }
        return MotionResult(VimPos(line, col), inclusive = false)
    }

    fun wordEnd(buffer: VimBuffer, start: VimPos, count: Int, bigWord: Boolean): MotionResult {
        var line = start.line
        var col = start.col
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)

        repeat(count) {
            // Advance at least 1 position
            col++
            while (line <= lastLine) {
                val text = buffer.getLine(line)
                if (col >= text.length) {
                    if (line < lastLine) {
                        line++
                        col = 0
                        continue
                    } else {
                        col = (text.length - 1).coerceAtLeast(0)
                        break
                    }
                }
                while (col < text.length && text[col].isWhitespace()) col++
                if (col < text.length) {
                    val cls = if (bigWord) CharClass.WORD else charClass(text[col])
                    while (col + 1 < text.length) {
                        val nextCls = if (bigWord) {
                            if (text[col + 1].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                        } else {
                            charClass(text[col + 1])
                        }
                        if (nextCls != cls) break
                        col++
                    }
                    break
                }
            }
        }
        return MotionResult(clampNormalPos(buffer, VimPos(line, col)), inclusive = true)
    }

    fun wordBackward(buffer: VimBuffer, start: VimPos, count: Int, bigWord: Boolean): MotionResult {
        var line = start.line
        var col = start.col

        repeat(count) {
            if (col == 0) {
                if (line > 0) {
                    line--
                    col = (buffer.getLineLength(line) - 1).coerceAtLeast(0)
                } else {
                    return MotionResult(VimPos(0, 0), inclusive = false)
                }
            } else {
                col--
            }

            while (line >= 0) {
                val text = buffer.getLine(line)
                if (text.isEmpty()) {
                    if (line == 0) {
                        col = 0
                        break
                    }
                    line--
                    col = (buffer.getLineLength(line) - 1).coerceAtLeast(0)
                    continue
                }
                col = col.coerceAtMost(text.lastIndex)
                while (col > 0 && text[col].isWhitespace()) col--
                if (text[col].isWhitespace()) {
                    if (line == 0) {
                        col = 0
                        break
                    }
                    line--
                    col = (buffer.getLineLength(line) - 1).coerceAtLeast(0)
                    continue
                }
                val cls = if (bigWord) CharClass.WORD else charClass(text[col])
                while (col > 0) {
                    val prevCls = if (bigWord) {
                        if (text[col - 1].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                    } else {
                        charClass(text[col - 1])
                    }
                    if (prevCls != cls) break
                    col--
                }
                break
            }
        }
        return MotionResult(VimPos(line, col), inclusive = false)
    }

    fun wordEndBackward(buffer: VimBuffer, start: VimPos, count: Int, bigWord: Boolean): MotionResult {
        var line = start.line
        var col = start.col

        repeat(count) {
            val text0 = buffer.getLine(line)
            if (text0.isNotEmpty() && col < text0.length) {
                val curCls = if (bigWord) {
                    if (text0[col].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                } else {
                    charClass(text0[col])
                }
                if (curCls != CharClass.WHITESPACE) {
                    while (col >= 0) {
                        val c = if (bigWord) {
                            if (text0[col].isWhitespace()) CharClass.WHITESPACE else CharClass.WORD
                        } else {
                            charClass(text0[col])
                        }
                        if (c != curCls) break
                        col--
                    }
                } else {
                    col--
                }
            } else {
                col--
            }

            while (line >= 0) {
                val text = buffer.getLine(line)
                if (col < 0) {
                    if (line == 0) {
                        col = 0
                        break
                    }
                    line--
                    col = buffer.getLineLength(line) - 1
                    continue
                }
                while (col >= 0 && text[col].isWhitespace()) col--
                if (col >= 0) break
            }
        }
        return MotionResult(clampNormalPos(buffer, VimPos(line, col)), inclusive = true)
    }

    fun findCharOnLine(
        buffer: VimBuffer,
        cursor: VimPos,
        ch: Char,
        count: Int,
        forward: Boolean,
        till: Boolean
    ): MotionResult? {
        val text = buffer.getLine(cursor.line)
        if (text.isEmpty()) return null
        var col = cursor.col
        var found = -1
        repeat(count) {
            if (forward) {
                val startIdx = (if (found == -1) col else found) + 1
                if (startIdx >= text.length) return null
                val next = text.indexOf(ch, startIdx)
                if (next == -1) return null
                found = next
            } else {
                val startIdx = (if (found == -1) col else found) - 1
                if (startIdx < 0) return null
                val prev = text.lastIndexOf(ch, startIdx)
                if (prev == -1) return null
                found = prev
            }
        }
        val targetCol = when {
            till && forward -> (found - 1).coerceAtLeast(cursor.col)
            till && !forward -> (found + 1).coerceAtMost(cursor.col)
            else -> found
        }
        return MotionResult(VimPos(cursor.line, targetCol), inclusive = forward)
    }

    fun paragraphForward(buffer: VimBuffer, cursor: VimPos, count: Int): MotionResult {
        var line = cursor.line
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)
        repeat(count) {
            while (line < lastLine && buffer.getLine(line).isBlank()) line++
            while (line < lastLine && buffer.getLine(line).isNotBlank()) line++
        }
        return MotionResult(VimPos(line, 0), linewise = true)
    }

    fun paragraphBackward(buffer: VimBuffer, cursor: VimPos, count: Int): MotionResult {
        var line = cursor.line
        repeat(count) {
            if (line > 0) line--
            while (line > 0 && buffer.getLine(line).isBlank()) line--
            while (line > 0 && buffer.getLine(line - 1).isNotBlank()) line--
            if (line > 0 && buffer.getLine(line - 1).isBlank()) line--
        }
        return MotionResult(VimPos(line, 0), linewise = true)
    }

    fun matchingBracket(buffer: VimBuffer, cursor: VimPos): MotionResult? {
        val pairs = mapOf('(' to ')', '[' to ']', '{' to '}', '<' to '>')
        val reverse = pairs.entries.associate { (k, v) -> v to k }
        val lineText = buffer.getLine(cursor.line)
        if (lineText.isEmpty()) return null

        var startCol = cursor.col.coerceIn(0, lineText.lastIndex)
        var bracket = lineText[startCol]
        if (bracket !in pairs && bracket !in reverse) {
            val idx = lineText.indexOfFirst { it in pairs || it in reverse }
                .takeIf { it >= startCol }
                ?: run {
                    var found = -1
                    for (i in startCol until lineText.length) {
                        if (lineText[i] in pairs || lineText[i] in reverse) {
                            found = i
                            break
                        }
                    }
                    found
                }
            if (idx == -1) return null
            startCol = idx
            bracket = lineText[startCol]
        }

        val forward = bracket in pairs
        val openCh = if (forward) bracket else reverse[bracket]!!
        val closeCh = if (forward) pairs[bracket]!! else bracket

        var depth = 0
        var l = cursor.line
        var c = startCol
        if (forward) {
            while (l < buffer.lineCount) {
                val text = buffer.getLine(l)
                while (c < text.length) {
                    when (text[c]) {
                        openCh -> depth++
                        closeCh -> {
                            depth--
                            if (depth == 0) return MotionResult(VimPos(l, c), inclusive = true)
                        }
                    }
                    c++
                }
                l++
                c = 0
            }
        } else {
            while (l >= 0) {
                val text = buffer.getLine(l)
                while (c >= 0) {
                    when (text[c]) {
                        closeCh -> depth++
                        openCh -> {
                            depth--
                            if (depth == 0) return MotionResult(VimPos(l, c), inclusive = true)
                        }
                    }
                    c--
                }
                l--
                if (l >= 0) c = buffer.getLineLength(l) - 1
            }
        }
        return null
    }

    fun sentenceForward(buffer: VimBuffer, cursor: VimPos, count: Int): MotionResult {
        val text = buffer.getText()
        if (text.isEmpty()) return MotionResult(VimPos(0, 0))
        var offset = posToOffset(buffer, cursor)
        repeat(count) {
            var i = offset
            // If currently on blank line, skip to next non-blank
            while (i < text.length && (text[i] == '\n' || text[i] == ' ' || text[i] == '\t')) i++
            if (i > offset && (offset == 0 || text[offset] == '\n')) {
                offset = i.coerceAtMost((text.length - 1).coerceAtLeast(0))
                return@repeat
            }
            // Scan forward for sentence terminator [.!?] followed by closing quotes/brackets + whitespace/newline, or blank line
            var found = -1
            while (i < text.length) {
                if (text[i] == '\n' && i + 1 < text.length && text[i + 1] == '\n') {
                    var j = i + 1
                    while (j < text.length && text[j].isWhitespace()) j++
                    found = j.coerceAtMost((text.length - 1).coerceAtLeast(0))
                    break
                }
                if (text[i] == '.' || text[i] == '!' || text[i] == '?') {
                    var j = i + 1
                    while (j < text.length && text[j] in setOf('"', '\'', ')', ']')) j++
                    if (j >= text.length || text[j].isWhitespace()) {
                        while (j < text.length && text[j].isWhitespace()) j++
                        found = j.coerceAtMost((text.length - 1).coerceAtLeast(0))
                        break
                    }
                }
                i++
            }
            offset = if (found != -1) found else (text.length - 1).coerceAtLeast(0)
        }
        return MotionResult(offsetToPos(buffer, offset), inclusive = false)
    }

    fun sentenceBackward(buffer: VimBuffer, cursor: VimPos, count: Int): MotionResult {
        val text = buffer.getText()
        if (text.isEmpty()) return MotionResult(VimPos(0, 0))
        var offset = posToOffset(buffer, cursor)
        repeat(count) {
            if (offset <= 0) {
                offset = 0
                return@repeat
            }
            var i = offset - 1
            while (i > 0 && text[i].isWhitespace()) i--
            // Step past immediate sentence terminator if we were right at start of next sentence
            while (i > 0 && text[i] in setOf('"', '\'', ')', ']')) i--
            if (i > 0 && (text[i] == '.' || text[i] == '!' || text[i] == '?')) i--

            var found = 0
            while (i > 0) {
                if (text[i] == '\n' && i > 0 && text[i - 1] == '\n') {
                    var j = i + 1
                    while (j < offset && text[j].isWhitespace()) j++
                    if (j < offset) {
                        found = j
                        break
                    }
                }
                if (text[i] == '.' || text[i] == '!' || text[i] == '?') {
                    var j = i + 1
                    while (j < text.length && text[j] in setOf('"', '\'', ')', ']')) j++
                    if (j < text.length && text[j].isWhitespace()) {
                        while (j < offset && text[j].isWhitespace()) j++
                        if (j < offset) {
                            found = j
                            break
                        }
                    }
                }
                i--
            }
            offset = found
        }
        return MotionResult(offsetToPos(buffer, offset), inclusive = false)
    }

    fun sectionJump(buffer: VimBuffer, cursor: VimPos, count: Int, forward: Boolean): MotionResult {
        val lastLine = (buffer.lineCount - 1).coerceAtLeast(0)
        var line = cursor.line
        repeat(count) {
            var found = -1
            if (forward) {
                for (l in (line + 1)..lastLine) {
                    val t = buffer.getLine(l)
                    if (t.startsWith("{") || t.startsWith("#")) {
                        found = l
                        break
                    }
                }
                line = if (found != -1) found else lastLine
            } else {
                for (l in (line - 1) downTo 0) {
                    val t = buffer.getLine(l)
                    if (t.startsWith("{") || t.startsWith("#")) {
                        found = l
                        break
                    }
                }
                line = if (found != -1) found else 0
            }
        }
        return MotionResult(VimPos(line, 0), linewise = true)
    }

    fun unmatchedBraceJump(buffer: VimBuffer, cursor: VimPos, count: Int, forward: Boolean): MotionResult? {
        val text = buffer.getText()
        if (text.isEmpty()) return null
        var offset = posToOffset(buffer, cursor)
        var lastFound = -1
        repeat(count) {
            var depth = 0
            var found = -1
            if (forward) {
                var i = offset + 1
                while (i < text.length) {
                    when (text[i]) {
                        '{' -> depth++
                        '}' -> {
                            if (depth == 0) {
                                found = i
                                break
                            }
                            depth--
                        }
                    }
                    i++
                }
            } else {
                var i = offset - 1
                while (i >= 0) {
                    when (text[i]) {
                        '}' -> depth++
                        '{' -> {
                            if (depth == 0) {
                                found = i
                                break
                            }
                            depth--
                        }
                    }
                    i--
                }
            }
            if (found == -1) return@repeat
            offset = found
            lastFound = found
        }
        return if (lastFound != -1) MotionResult(offsetToPos(buffer, lastFound), inclusive = false) else null
    }

    fun posToOffset(buffer: VimBuffer, pos: VimPos): Int {
        var offset = 0
        val targetLine = pos.line.coerceIn(0, (buffer.lineCount - 1).coerceAtLeast(0))
        for (l in 0 until targetLine) {
            offset += buffer.getLineLength(l) + 1
        }
        return offset + pos.col.coerceIn(0, buffer.getLineLength(targetLine))
    }

    fun offsetToPos(buffer: VimBuffer, targetOffset: Int): VimPos {
        var remaining = targetOffset.coerceAtLeast(0)
        for (l in 0 until buffer.lineCount) {
            val len = buffer.getLineLength(l)
            if (remaining <= len) return VimPos(l, remaining)
            remaining -= (len + 1)
        }
        val last = (buffer.lineCount - 1).coerceAtLeast(0)
        return VimPos(last, buffer.getLineLength(last))
    }
}
