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
                        token.equals("Up", true) -> VimKey.Special(SpecialKey.UP)
                        token.equals("Down", true) -> VimKey.Special(SpecialKey.DOWN)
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
        // Unnamed delete/change must NOT touch the OS system clipboard
        assertEquals(null, host.clipboard)

        // Explicit "+ register DOES copy to the OS system clipboard
        type(engine, "\"+yy")
        assertEquals("line3", host.clipboard)

        type(engine, "ggjdd")
        type(engine, "p")
        assertEquals("line1\nline3", buf.getText())

        type(engine, "u")
        assertEquals("line1", buf.getText())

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

    @Test
    fun namedAppendBlackHoleYankAndInsertCtrlRRegisters() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("alpha beta gamma\nsecond line")
        val engine = VimEngine(buf, host)

        // Yank "alpha" into register a, append "gamma" into register A
        type(engine, "\"ayiw2w\"Ayiw")
        // Delete "beta" into black-hole register (must NOT clobber unnamed or "0 or clipboard)
        type(engine, "0w\"_diw")
        assertEquals("alpha  gamma\nsecond line", buf.getText())

        // Paste register "a at end of line 2
        type(engine, "j$\"ap")
        assertEquals("alpha  gamma\nsecond linealphagamma", buf.getText())

        // Yank register "0 still holds first yank if we did an unnamed yank
        type(engine, "ggyiw0\"_dwjA <C-r>0<Esc>")
        assertEquals("gamma\nsecond linealphagamma alpha", buf.getText())

        // Explicit system clipboard register "+
        host.clipboard = "CLIP"
        type(engine, "ggA <C-r>+<Esc>")
        assertEquals("gamma CLIP\nsecond linealphagamma alpha", buf.getText())
    }

    @Test
    fun macrosRecordPlaybackAppendAndRepeat() {
        val buf = InMemoryVimBuffer("one\ntwo\nthree\nfour")
        val engine = VimEngine(buf)

        // Record macro @a: prefix "- " and move down
        type(engine, "qaI- <Esc>j")
        assertEquals('a', engine.state.recordingMacro)
        type(engine, "q")
        assertEquals(null, engine.state.recordingMacro)
        assertEquals("- one\ntwo\nthree\nfour", buf.getText())

        // Replay @a once, then 2@@ to finish remaining lines
        type(engine, "@a2@@")
        assertEquals("- one\n- two\n- three\n- four", buf.getText())

        // Append to macro @A: also add "!" at end of line
        type(engine, "ggqAA!<Esc>j")
        type(engine, "q")
        // Verify @a runs I- <Esc>j on line 2, then A!<Esc>j on line 3
        type(engine, "@a")
        assertEquals("- one!\n- - two\n- three!\n- four", buf.getText())
    }

    @Test
    fun marksJumpListAndChangeList() {
        val buf = InMemoryVimBuffer("line 0\n  line 1\nline 2\nline 3\nline 4")
        val engine = VimEngine(buf)

        // Set mark 'a' at (1, 4), jump to bottom with G, jump back with `a and 'a
        type(engine, "j4lmaG")
        assertEquals(VimPos(4, 0), engine.state.cursor)

        type(engine, "`a")
        assertEquals(VimPos(1, 4), engine.state.cursor)

        // '' jumps back to before `a (line 4)
        type(engine, "''")
        assertEquals(VimPos(4, 0), engine.state.cursor)

        // 'a jumps to first non-blank of mark line (1, 2)
        type(engine, "'a")
        assertEquals(VimPos(1, 2), engine.state.cursor)

        // Ctrl-o walks back through jump list, Ctrl-i walks forward
        type(engine, "<C-o>")
        assertEquals(VimPos(4, 0), engine.state.cursor)
        type(engine, "<C-i>")
        assertEquals(VimPos(1, 2), engine.state.cursor)

        // Change list: edit on line 0 and line 3, then g; / g,
        type(engine, "ggA!<Esc>3jA?<Esc>gg")
        type(engine, "g;")
        assertEquals(3, engine.state.cursor.line)
        type(engine, "g;")
        assertEquals(0, engine.state.cursor.line)
        type(engine, "g,")
        assertEquals(3, engine.state.cursor.line)
    }

    @Test
    fun viewportSentenceSectionAndTagTextObjects() {
        val host = object : VimHost {
            override fun getViewportFirstLine(): Int = 2
            override fun getViewportLastLine(): Int = 6
            override fun moveDisplayLine(cursor: VimPos, deltaRows: Int, desiredCol: Int): VimPos =
                VimPos(cursor.line, (cursor.col + deltaRows * 5).coerceAtLeast(0))
        }
        val buf = InMemoryVimBuffer(
            "{\n  line1\n  line2\n  line3\n  line4\n}\n{\n  line7\n}"
        )
        val engine = VimEngine(buf, host)

        // H / M / L viewport motions
        type(engine, "H")
        assertEquals(2, engine.state.cursor.line)
        type(engine, "M")
        assertEquals(4, engine.state.cursor.line)
        type(engine, "L")
        assertEquals(6, engine.state.cursor.line)

        // [[ / ]] section jumps and [{ / ]} unmatched brace jumps
        type(engine, "gg]]")
        assertEquals(6, engine.state.cursor.line)
        type(engine, "[[")
        assertEquals(0, engine.state.cursor.line)
        type(engine, "2j[{")
        assertEquals(VimPos(0, 0), engine.state.cursor)
        type(engine, "j]}")
        assertEquals(VimPos(5, 0), engine.state.cursor)

        // gj uses display-line hook
        type(engine, "ggjgj")
        assertEquals(VimPos(1, 5), engine.state.cursor)

        // Sentences and HTML/XML tags
        val doc = InMemoryVimBuffer("First sentence. Second one! Third?\n<div><span>hello</span></div>")
        val eng2 = VimEngine(doc)
        type(eng2, ")")
        assertEquals(VimPos(0, 16), eng2.state.cursor) // "Second"
        type(eng2, "dis")
        assertEquals("First sentence.  Third?\n<div><span>hello</span></div>", doc.getText())

        // Inner tag (it) and around tag (at)
        type(eng2, "j0fhcithi<Esc>")
        assertEquals("First sentence.  Third?\n<div><span>hi</span></div>", doc.getText())
        type(eng2, "dat")
        assertEquals("First sentence.  Third?\n<div></div>", doc.getText())
    }

    @Test
    fun editingPowerUpsIncrementGvRepeatCountedInsertAutoIndentReflow() {
        // Ctrl-a / Ctrl-x + sequential visual g Ctrl-a
        val buf = InMemoryVimBuffer("item 1\nitem 1\nitem 1\ncount = 0x0a")
        val engine = VimEngine(buf)
        type(engine, "3<C-a>")
        assertEquals("item 4\nitem 1\nitem 1\ncount = 0x0a", buf.getText())
        type(engine, "2<C-x>")
        assertEquals("item 2\nitem 1\nitem 1\ncount = 0x0a", buf.getText())

        // Visual g Ctrl-a sequential increment across lines 0..2
        type(engine, "0V2jg<C-a>")
        assertEquals("item 3\nitem 3\nitem 4\ncount = 0x0a", buf.getText())

        // Hex increment on line 3
        type(engine, "G<C-a>")
        assertEquals("item 3\nitem 3\nitem 4\ncount = 0x0b", buf.getText())

        // Counted insert (5i-<Esc>) + gv + visual dot-repeat + gJ + gp
        val buf2 = InMemoryVimBuffer("hello\n  world\nfoo bar\nbaz qux")
        val eng2 = VimEngine(buf2)
        type(eng2, "5i-<Esc>")
        assertEquals("-----hello\n  world\nfoo bar\nbaz qux", buf2.getText())

        // gJ joins without stripping/adding spaces
        type(eng2, "gJ")
        assertEquals("-----hello  world\nfoo bar\nbaz qux", buf2.getText())

        // Visual char delete + dot-repeat on next line
        type(eng2, "j0v2ldj0.")
        assertEquals("-----hello  world\n bar\n qux", buf2.getText())

        // Auto-indent (=) and paragraph reflow (gq)
        val codeBuf = InMemoryVimBuffer("fun main() {\nprintln(1)\nif (true) {\nprintln(2)\n}\n}")
        val eng3 = VimEngine(codeBuf)
        type(eng3, "gg=G")
        assertEquals("fun main() {\n    println(1)\n    if (true) {\n        println(2)\n    }\n}", codeBuf.getText())

        val proseBuf = InMemoryVimBuffer("one two three\nfour five six seven eight nine")
        val eng4 = VimEngine(proseBuf).apply { textWidth = 15 }
        type(eng4, "gqip")
        assertEquals("one two three\nfour five six\nseven eight\nnine", proseBuf.getText())

        // Insert Ctrl-t / Ctrl-d / Ctrl-o (single Normal command '0') + gi
        val insBuf = InMemoryVimBuffer("abc")
        val eng5 = VimEngine(insBuf)
        type(eng5, "A<C-t><C-d><C-o>0!<Esc>")
        assertEquals("!abc", insBuf.getText())
        type(eng5, "\$gi?<Esc>")
        assertEquals("!?abc", insBuf.getText())
    }

    @Test
    fun commandHistoryIncrementalSearchAndExtendedExCommands() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("cherry\napple\nbanana\napple\nTODO fix")
        val engine = VimEngine(buf, host)

        // Incremental search previews jump while typing, restores cursor on Esc
        type(engine, "/ban")
        assertEquals(VimPos(2, 0), engine.state.cursor)
        assertTrue(engine.state.searchHighlighted)
        type(engine, "<Esc>")
        assertEquals(VimPos(0, 0), engine.state.cursor)

        // :g/TODO/d deletes matching line
        type(engine, ":g/TODO/d<CR>")
        assertEquals("cherry\napple\nbanana\napple", buf.getText())

        // :%sort u sorts and deduplicates
        type(engine, ":%sort u<CR>")
        assertEquals("apple\nbanana\ncherry", buf.getText())

        // Arbitrary line range :2,3d
        type(engine, ":2,3d<CR>")
        assertEquals("apple", buf.getText())

        // Command history recalls previous command via <Up>
        type(engine, ":<Up>")
        assertEquals("2,3d", engine.state.commandText)
        type(engine, "<Up>")
        assertEquals("%sort u", engine.state.commandText)
        type(engine, "<Esc>")

        // Buffer Ex commands emit proper host actions
        type(engine, ":bn<CR>:bp<CR>:bd<CR>:ls<CR>:saveas out.md<CR>")
        assertTrue(host.actions.contains(ExCommandAction.NextBuffer))
        assertTrue(host.actions.contains(ExCommandAction.PrevBuffer))
        assertTrue(host.actions.contains(ExCommandAction.CloseBuffer(false)))
        assertTrue(host.actions.contains(ExCommandAction.ListBuffers))
        assertTrue(host.actions.contains(ExCommandAction.SaveAs("out.md")))
    }

    @Test
    fun macroInvocationAndCountedMacroUndoInSingleStep() {
        // 1. Multi-step macro (dw, w, dw, iX<Esc>) undone in a single 'u' and redone in a single '<C-r>'
        val buf = InMemoryVimBuffer("a b c d\ne f g h")
        val engine = VimEngine(buf)
        type(engine, "qqdwwdwj0q")
        assertEquals("b d\ne f g h", buf.getText())

        val beforePlayback = buf.getText()
        type(engine, "@q")
        assertEquals("b d\nf h", buf.getText())

        type(engine, "u")
        assertEquals(beforePlayback, buf.getText())

        type(engine, "<C-r>")
        assertEquals("b d\nf h", buf.getText())

        // 2. 100@q across 101 lines undone completely in ONE 'u' and redone in ONE '<C-r>'
        val lines = (0..100).joinToString("\n") { "w1 w2 w3 line$it" }
        val bigBuf = InMemoryVimBuffer(lines)
        val eng2 = VimEngine(bigBuf)

        // Record @q on line 0: delete first word, skip one, delete third word, prefix "X", move down
        type(eng2, "qqdwwdwI*<Esc>j0q")
        val afterRecord = bigBuf.getText()
        assertTrue(afterRecord.startsWith("*w2 line0\nw1 w2 w3 line1"))

        type(eng2, "100@q")
        val after100 = bigBuf.getText()
        assertTrue(after100.endsWith("*w2 line100"))
        assertFalse(after100.contains("w1"))

        // Single undo restores all 100 invocations at once!
        type(eng2, "u")
        assertEquals(afterRecord, bigBuf.getText())

        // Single redo reapplies all 100 invocations at once!
        type(eng2, "<C-r>")
        assertEquals(after100, bigBuf.getText())
    }

    @Test
    fun insertReplaceRangeForImePostCorrectionAndUndo() {
        val buf = InMemoryVimBuffer("hello ")
        val engine = VimEngine(buf)

        type(engine, "A")
        engine.onInsertCommitText("wrold")
        assertEquals("hello wrold", buf.getText())

        // Simulate Gboard post-correction replacing "wrold" [6, 11) with "world"
        engine.onInsertReplaceRange(VimPos(0, 6), VimPos(0, 11), "world")
        assertEquals("hello world", buf.getText())
        assertEquals(VimPos(0, 11), engine.state.cursor)

        // Exiting Insert mode and undoing undoes the whole insert session cleanly
        type(engine, "<Esc>u")
        assertEquals("hello ", buf.getText())
    }

    @Test
    fun ctrlPOpensQuickOpenInNormalAndInsertButKeepsCommandHistory() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("hello")
        val engine = VimEngine(buf, host)

        type(engine, "<C-p>")
        assertEquals(1, host.actions.count { it == ExCommandAction.QuickOpen })

        type(engine, "i<C-p><Esc>")
        assertEquals(2, host.actions.count { it == ExCommandAction.QuickOpen })

        // In Command mode, Ctrl-p still recalls history instead of firing QuickOpen
        type(engine, ":w<CR>:<C-p>")
        assertEquals("w", engine.state.commandText)
        assertEquals(2, host.actions.count { it == ExCommandAction.QuickOpen })
    }

    @Test
    fun ctrlTabAndCtrlShiftTabSwitchBuffers() {
        val host = FakeHost()
        val buf = InMemoryVimBuffer("hello")
        val engine = VimEngine(buf, host)

        engine.onKey(VimKey.Special(SpecialKey.TAB, ctrl = true, shift = false))
        engine.onKey(VimKey.Special(SpecialKey.TAB, ctrl = true, shift = true))

        // Also works in Insert mode
        type(engine, "i")
        engine.onKey(VimKey.Special(SpecialKey.TAB, ctrl = true, shift = false))
        engine.onKey(VimKey.Special(SpecialKey.TAB, ctrl = true, shift = true))

        assertEquals(
            listOf(
                ExCommandAction.NextBuffer,
                ExCommandAction.PrevBuffer,
                ExCommandAction.NextBuffer,
                ExCommandAction.PrevBuffer
            ),
            host.actions
        )
    }
}
