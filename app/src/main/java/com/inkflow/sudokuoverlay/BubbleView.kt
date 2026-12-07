package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.min

/**
 * Minimal floating bubble: a dark disc, a thin mint ring and a 3×3 dot grid.
 * The centre dot is brighter so the icon reads as a Sudoku board.
 */
class BubbleView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xF20B1220.toInt()
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0xFF34D399.toInt()
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF34D399.toInt()
    }
    private val dotDim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x8034D399.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - dp(1.5f)
        canvas.drawCircle(cx, cy, radius, fill)
        canvas.drawCircle(cx, cy, radius, ring)

        val gap = dp(5.2f)
        val dotRadius = dp(1.55f)
        for (row in 0..2) {
            for (col in 0..2) {
                val paint = if (row == 1 && col == 1) dot else dotDim
                canvas.drawCircle(
                    cx + (col - 1) * gap,
                    cy + (row - 1) * gap,
                    dotRadius,
                    paint
                )
            }
        }
    }
}
