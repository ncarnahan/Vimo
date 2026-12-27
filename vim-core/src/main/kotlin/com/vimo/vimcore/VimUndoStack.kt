package com.vimo.vimcore

internal data class AtomicEdit(
    val start: VimPos,
    val deletedText: String,
    val insertedText: String,
    val endAfterInsert: VimPos
)

internal data class UndoGroup(
    val edits: MutableList<AtomicEdit> = mutableListOf(),
    val cursorBefore: VimPos,
    var cursorAfter: VimPos
)

internal class VimUndoManager(private val maxGroups: Int = 200) {
    private val undoStack = ArrayDeque<UndoGroup>()
    private val redoStack = ArrayDeque<UndoGroup>()
    private var openGroup: UndoGroup? = null

    fun beginGroup(cursor: VimPos) {
        if (openGroup != null) return
        openGroup = UndoGroup(cursorBefore = cursor, cursorAfter = cursor)
    }

    fun recordEdit(buffer: VimBuffer, start: VimPos, end: VimPos, replacement: String, cursorAfter: VimPos) {
        val from = if (start <= end) start else end
        val to = if (start <= end) end else start
        val deleted = buffer.getTextRange(from, to)
        buffer.replace(from, to, replacement)
        val endAfter = computeEndAfterInsert(from, replacement)

        val edit = AtomicEdit(
            start = from,
            deletedText = deleted,
            insertedText = replacement,
            endAfterInsert = endAfter
        )

        val active = openGroup
        if (active != null) {
            active.edits.add(edit)
            active.cursorAfter = cursorAfter
        } else {
            val group = UndoGroup(
                edits = mutableListOf(edit),
                cursorBefore = from,
                cursorAfter = cursorAfter
            )
            pushGroup(group)
        }
        redoStack.clear()
    }

    fun endGroup(cursorAfter: VimPos) {
        val active = openGroup ?: return
        openGroup = null
        active.cursorAfter = cursorAfter
        if (active.edits.isNotEmpty()) {
            pushGroup(active)
        }
    }

    fun pushStandalone(cursorBefore: VimPos, cursorAfter: VimPos, block: (applyEdit: (VimPos, VimPos, String) -> Unit) -> Unit, buffer: VimBuffer) {
        val group = UndoGroup(cursorBefore = cursorBefore, cursorAfter = cursorAfter)
        block { s, e, rep ->
            val from = if (s <= e) s else e
            val to = if (s <= e) e else s
            val deleted = buffer.getTextRange(from, to)
            buffer.replace(from, to, rep)
            group.edits.add(AtomicEdit(from, deleted, rep, computeEndAfterInsert(from, rep)))
        }
        if (group.edits.isNotEmpty()) {
            pushGroup(group)
            redoStack.clear()
        }
    }

    fun undo(buffer: VimBuffer): VimPos? {
        if (undoStack.isEmpty()) return null
        val group = undoStack.removeLast()
        for (i in group.edits.lastIndex downTo 0) {
            val edit = group.edits[i]
            buffer.replace(edit.start, edit.endAfterInsert, edit.deletedText)
        }
        redoStack.addLast(group)
        return group.cursorBefore
    }

    fun redo(buffer: VimBuffer): VimPos? {
        if (redoStack.isEmpty()) return null
        val group = redoStack.removeLast()
        for (edit in group.edits) {
            val endBefore = computeEndAfterInsert(edit.start, edit.deletedText)
            buffer.replace(edit.start, endBefore, edit.insertedText)
        }
        undoStack.addLast(group)
        return group.cursorAfter
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        openGroup = null
    }

    private fun pushGroup(group: UndoGroup) {
        undoStack.addLast(group)
        while (undoStack.size > maxGroups) {
            undoStack.removeFirst()
        }
    }

    companion object {
        fun computeEndAfterInsert(start: VimPos, text: String): VimPos {
            val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
            val parts = normalized.split("\n")
            return if (parts.size == 1) {
                VimPos(start.line, start.col + parts[0].length)
            } else {
                VimPos(start.line + parts.size - 1, parts.last().length)
            }
        }
    }
}
