package com.vimo.vimcore

internal object VimSearch {
    fun compilePattern(pattern: String): Regex {
        if (pattern.isEmpty()) return Regex("$^")
        val hasUpper = pattern.any { it.isUpperCase() }
        val options = if (hasUpper) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return try {
            Regex(pattern, options)
        } catch (_: Exception) {
            Regex(Regex.escape(pattern), options)
        }
    }

    fun findAllMatches(buffer: VimBuffer, pattern: String, maxMatches: Int = 2000): List<SearchMatch> {
        if (pattern.isEmpty()) return emptyList()
        val regex = compilePattern(pattern)
        val results = mutableListOf<SearchMatch>()
        for (l in 0 until buffer.lineCount) {
            val line = buffer.getLine(l)
            for (m in regex.findAll(line)) {
                if (m.range.isEmpty()) continue
                results.add(SearchMatch(l, m.range.first, m.range.last + 1))
                if (results.size >= maxMatches) return results
            }
        }
        return results
    }

    fun findNext(
        buffer: VimBuffer,
        cursor: VimPos,
        pattern: String,
        forward: Boolean,
        includeCursor: Boolean = false
    ): VimPos? {
        val matches = findAllMatches(buffer, pattern, maxMatches = 10000)
        if (matches.isEmpty()) return null

        return if (forward) {
            val next = matches.firstOrNull { m ->
                val p = VimPos(m.line, m.startCol)
                if (includeCursor) p >= cursor else p > cursor
            } ?: matches.first()
            VimPos(next.line, next.startCol)
        } else {
            val prev = matches.lastOrNull { m ->
                val p = VimPos(m.line, m.startCol)
                if (includeCursor) p <= cursor else p < cursor
            } ?: matches.last()
            VimPos(prev.line, prev.startCol)
        }
    }

    fun wordUnderCursor(buffer: VimBuffer, cursor: VimPos): String? {
        val line = buffer.getLine(cursor.line)
        if (line.isEmpty()) return null
        var col = cursor.col.coerceIn(0, line.lastIndex)
        if (VimMotions.charClass(line[col]) != CharClass.WORD) {
            // Vim scans forward on the line to the next word character
            while (col < line.length && VimMotions.charClass(line[col]) != CharClass.WORD) {
                col++
            }
            if (col >= line.length) return null
        }
        var start = col
        while (start > 0 && VimMotions.charClass(line[start - 1]) == CharClass.WORD) start--
        var end = col + 1
        while (end < line.length && VimMotions.charClass(line[end]) == CharClass.WORD) end++
        return line.substring(start, end)
    }
}
