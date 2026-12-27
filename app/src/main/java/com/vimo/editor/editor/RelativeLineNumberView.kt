package com.vimo.editor.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max

class RelativeLineNumberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var editor: VimCodeEditor? = null
    private var relativeNumbers: Boolean = true
    private var isDark: Boolean = true

    private val bgPaint = Paint()
    private val dividerPaint = Paint()
    private val normalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
    }
    private val activeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        isFakeBoldText = true
    }

    var onLineTapped: ((lineIndex: Int) -> Unit)? = null

    init {
        applyPalette(dark = true)
    }

    fun attachEditor(vimEditor: VimCodeEditor) {
        editor = vimEditor
        syncMetrics()
        invalidate()
    }

    fun setRelativeMode(enabled: Boolean) {
        relativeNumbers = enabled
        invalidate()
    }

    fun applyPalette(dark: Boolean) {
        isDark = dark
        if (dark) {
            bgPaint.color = 0xFF181825.toInt()
            dividerPaint.color = 0xFF313244.toInt()
            normalTextPaint.color = 0xFF6C7086.toInt()
            activeTextPaint.color = 0xFFCBA6F7.toInt()
        } else {
            bgPaint.color = 0xFFE6E9EF.toInt()
            dividerPaint.color = 0xFFCCD0DA.toInt()
            normalTextPaint.color = 0xFF8C8FA1.toInt()
            activeTextPaint.color = 0xFF8839EF.toInt()
        }
        invalidate()
    }

    fun setEditorTypeface(typeface: Typeface) {
        normalTextPaint.typeface = typeface
        activeTextPaint.typeface = typeface
        syncMetrics()
        invalidate()
    }

    fun syncMetrics() {
        val ed = editor ?: return
        val textSize = ed.textPaint.textSize * 0.88f
        normalTextPaint.textSize = textSize
        activeTextPaint.textSize = textSize

        val digits = max(3, ed.lineCount.toString().length)
        val sampleWidth = normalTextPaint.measureText("9".repeat(digits))
        val pad = resources.displayMetrics.density * 14f
        val desiredWidth = (sampleWidth + pad).toInt()
        if (layoutParams != null && layoutParams.width != desiredWidth) {
            layoutParams.width = desiredWidth
            requestLayout()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        canvas.drawLine(width - 1f, 0f, width - 1f, height.toFloat(), dividerPaint)

        val ed = editor ?: return
        val layout = ed.layout ?: return
        val rowCount = layout.rowCount
        if (rowCount <= 0) return

        val firstRow = ed.firstVisibleRow.coerceIn(0, rowCount - 1)
        val lastRow = ed.lastVisibleRow.coerceIn(firstRow, rowCount - 1)
        val cursorLine = ed.vimState.cursor.line
        val scrollY = ed.offsetY.toFloat()
        val rightX = width - resources.displayMetrics.density * 7f

        for (r in firstRow..lastRow) {
            val row = layout.getRowAt(r)
            if (!row.isLeadingRow) continue
            val lineIdx = row.lineIndex
            val baseline = ed.getRowBaseline(r) - scrollY
            val isCurrent = lineIdx == cursorLine
            val label = when {
                isCurrent -> (lineIdx + 1).toString()
                relativeNumbers -> abs(lineIdx - cursorLine).toString()
                else -> (lineIdx + 1).toString()
            }
            val paint = if (isCurrent) activeTextPaint else normalTextPaint
            canvas.drawText(label, rightX, baseline, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val ed = editor ?: return true
            val rowH = ed.rowHeight.coerceAtLeast(1)
            val rowIdx = ((event.y + ed.offsetY) / rowH).toInt()
                .coerceIn(0, (ed.layout.rowCount - 1).coerceAtLeast(0))
            val lineIdx = ed.layout.getLineNumberForRow(rowIdx)
            onLineTapped?.invoke(lineIdx)
            return true
        }
        return true
    }
}
