package com.vimo.vimcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VimEngineTest {

    private class FakeHost : VimHost {
        var clipboard: String? = null
        val actions = mutableListOf<ExCommandAction>()
        override fun getClipboardText(): String? = clipboard
        override fun setClipboardText(text: String) { clipboard = text }
        override fun onExAction(action: ExCommandAction) { actions.add(action) }
    }

    private fun type(engine: VimEngine, keys: String) {
        var i = 0
        while (i < keys.length) {
            if (keys[i] == '<') {
                val end = keys.indexOf('>', i)
                if (end != -1) {
                    val token = keys.substring(i + 1, end)
                    val k: VimKey = when {
                        token.equals("Esc", true) -> VimKey.Special(SpecialKey.ESCAPE)
                        token.equals("CR", true) || token.equals("Enter", true) -> VimKey.Special(SpecialKey.ENTER)
                        token.equals("BS", true) -> VimKey.Special(SpecialKey.BACKSPACE)
                        token.equals("Tab", true) -> VimKey.Special(SpecialKey.TAB)
                        token.startsWith("C-", true) && token.length == 3 -> VimKey.CharKey(token[2], ctrl = true)
                        else -> VimKey.CharKey(keys[i])
                    }
                    engine.onKey(k)
                    i = end + 1
                    continue
                }
            }
            engine.onKey(VimKey.CharKey(keys[i]))
            i++
        }
    }

    @Test
    fun basicMotionsAndCounts() {
        val buf = InMemoryVimBuffer("alpha beta gamma\nsecond line here\nthird")
        val engine = VimEngine(buf)

        type(engine, "2w")
        assertEquals(VimPos(0, 11), engine.state.cursor) // "gamma"

        type(engine, "b")
        assertEquals(VimPos(0, 6), engine.state.cursor) // "beta"

        type(engine, "e")
        assertEquals(VimPos(0, 9), engine.state.cursor) // end of "beta"

        type(engine, "j")
        assertEquals(VimPos(1, 9), engine.state.cursor)

        type(engine, "0")
        assertEquals(VimPos(1, 0), engine.state.cursor)

        type(engine, "$")
        assertEquals(VimPos(1, 15), engine.state.cursor)

        type(engine, "G")
        assertEquals(VimPos(2, 0), engine.state.cursor)

        type(engine, "gg")
        assertEquals(VimPos(0, 0), engine.state.cursor)
    }

    @Test
    fun findCharAndRepeatAndMatchingBracket() {
        val buf = InMemoryVimBuffer("fn foo(a, (b + c), d)")
        val engine = VimEngine(buf)

        type(engine, "f(")
        assertEquals(VimPos(0, 6), engine.state.cursor)

        type(engine, "%")
        assertEquals(VimPos(0, 20), engine.state.cursor)

        type(engine, "%")
        assertEquals(VimPos(0, 6), engine.state.cursor)

        type(engine, "0f,;")
        assertEquals(VimPos(0, 17), engine.state.cursor)

        type(engine, ",")
        assertEquals(VimPos(0, 8), engine.state.cursor)
    }

    @Test
    fun operatorsTextObjectsAndDotRepeat() {
        val buf = InMemoryVimBuffer("val msg = \"hello world\"\nval other = \"foo bar\"")
        val engine = VimEngine(buf)

        // Change inside quotes on line 0
        type(engine, "f\"ci\"hi<Esc>")
        assertEquals("val msg = \"hi\"\nval other = \"foo bar\"", buf.getText())

        // Move down and dot-repeat!
        type(engine, "jf\".")
        assertEquals("val msg = \"hi\"\nval other = \"hi\"", buf.getText())
    }

    @Test
    fun deleteWordAndInnerWordAndParens() {
        val buf = InMemoryVimBuffer("one two three\ncall(first, second)")
        val engine = VimEngine(buf)

        type(engine, "wdiw")
        assertEquals("one  three\ncall(first, second)", buf.getText())

        type(engine, "j0f(di(")
        assertEquals("one  three\ncall()", buf.getText())
    }

    @Test
    fun linewiseDeleteYankPasteAndUndoRedo() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("line1\nline2\nline3")
        val engine = VimEngine(buf, host)

        type(engine, "jdd")
        assertEquals("line1\nline3", buf.getText())
        assertEquals("line2", host.clipboard)

        type(engine, "p")
        assertEquals("line1\nline3\nline2", buf.getText())

        type(engine, "u")
        assertEquals("line1\nline3", buf.getText())

        type(engine, "u")
        assertEquals("line1\nline2\nline3", buf.getText())

        type(engine, "<C-r>")
        assertEquals("line1\nline3", buf.getText())
    }

    @Test
    fun visualCharLineAndBlockModes() {
        val buf = InMemoryVimBuffer("abcdef\nabcdef\nabcdef")
        val engine = VimEngine(buf)

        // Visual block delete columns 1..2 across all 3 lines
        type(engine, "l<C-v>2jld")
        assertEquals("adef\nadef\nadef", buf.getText())

        // Visual block insert "XY" at col 1 across all 3 lines
        type(engine, "0l<C-v>2jIXY<Esc>")
        assertEquals("aXYdef\naXYdef\naXYdef", buf.getText())

        // Visual line indent
        type(engine, "0V2j>")
        assertEquals("    aXYdef\n    aXYdef\n    aXYdef", buf.getText())

        // Visual char delete
        type(engine, "gg^v2ld")
        assertEquals("    def\n    aXYdef\n    aXYdef", buf.getText())
    }

    @Test
    fun searchForwardBackwardAndStar() {
        val buf = InMemoryVimBuffer("foo bar foo\nbaz foo qux")
        val engine = VimEngine(buf)

        type(engine, "/foo<CR>")
        assertEquals(VimPos(0, 8), engine.state.cursor)
        assertEquals(3, engine.state.searchMatches.size)

        type(engine, "n")
        assertEquals(VimPos(1, 4), engine.state.cursor)

        type(engine, "N")
        assertEquals(VimPos(0, 8), engine.state.cursor)

        type(engine, ":noh<CR>")
        assertFalse(engine.state.searchHighlighted)

        // Word search with *
        type(engine, "gg*")
        assertEquals(VimPos(0, 8), engine.state.cursor)
    }

    @Test
    fun exCommandsAndSubstitute() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("apple pie\napple tart\nberry pie")
        val engine = VimEngine(buf, host)

        type(engine, ":%s/apple/cherry/g<CR>")
        assertEquals("cherry pie\ncherry tart\nberry pie", buf.getText())

        type(engine, ":3<CR>")
        assertEquals(2, engine.state.cursor.line)

        type(engine, ":w<CR>")
        type(engine, ":e notes.md<CR>")
        type(engine, ":set nornu<CR>")
        assertFalse(engine.state.relativeNumbers)
        assertTrue(host.actions.contains(ExCommandAction.Save))
        assertTrue(host.actions.contains(ExCommandAction.EditFile("notes.md")))
    }

    @Test
    fun timedJkEscapeInInsertMode() {
        var now = 1000L
        val buf = InMemoryVimBuffer("hello")
        val engine = VimEngine(buf, clockMs = { now })

        // Fast jk (50ms apart) -> Escapes to Normal mode without leaving 'j'
        type(engine, "A")
        engine.onKey(VimKey.CharKey('!'))
        now += 100L
        engine.onKey(VimKey.CharKey('j'))
        now += 50L
        engine.onKey(VimKey.CharKey('k'))

        assertEquals(VimMode.NORMAL, engine.state.mode)
        assertEquals("hello!", buf.getText())

        // Slow j ... k (500ms apart) -> Stays in Insert mode and keeps "jk"
        type(engine, "A")
        now += 100L
        engine.onKey(VimKey.CharKey('j'))
        now += 500L
        engine.onKey(VimKey.CharKey('k'))

        assertEquals(VimMode.INSERT, engine.state.mode)
        assertEquals("hello!jk", buf.getText())
    }
}
