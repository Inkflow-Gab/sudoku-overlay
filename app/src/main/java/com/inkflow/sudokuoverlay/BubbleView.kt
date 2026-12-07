package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.min

/**
 * Floating bubble: a dark disc with a mint ring and a Sudoku-grid dot pattern
 * (bright centre dot). Scales down briefly when dragged.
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
        strokeWidth = dp(1.6f)
        color = 0xFF00E676.toInt()
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF00E676.toInt()
    }
    private val dotDim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x8034D399.toInt()
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x3300E676.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - dp(1.5f)

        // Soft outer glow
        canvas.drawCircle(cx, cy, radius + dp(3f), glow)
        // Main disc
        canvas.drawCircle(cx, cy, radius, fill)
        // Mint ring
        canvas.drawCircle(cx, cy, radius, ring)

        val gap = dp(6f)
        val dotRadius = dp(2f)
        val centerDotRadius = dp(2.6f)
        for (row in 0..2) {
            for (col in 0..2) {
                val paint = if (row == 1 && col == 1) dot else dotDim
                canvas.drawCircle(
                    cx + (col - 1) * gap,
                    cy + (row - 1) * gap,
                    if (row == 1 && col == 1) centerDotRadius else dotRadius,
                    paint
                )
            }
        }
    }
}
