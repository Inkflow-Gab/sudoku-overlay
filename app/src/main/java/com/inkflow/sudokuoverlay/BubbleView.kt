package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/**
 * Material 3 Expressive-inspired floating handle:
 * a soft mint halo, tonal gradient squircle and a playful 3x3 Sudoku glyph.
 */
class BubbleView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2A34D399.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        color = 0xFF34D399.toInt()
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x9934D399.toInt()
    }
    private val glyphBright = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF00E676.toInt()
    }

    private var shader: Shader? = null
    private var shaderW = 0
    private var shaderH = 0

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shader = null
    }

    override fun onDraw(canvas: Canvas) {
        val pad = dp(2f)
        val rect = RectF(pad, pad, width - pad, height - pad)
        val radius = min(width, height) * 0.30f

        canvas.drawRoundRect(
            RectF(rect.left - dp(4f), rect.top - dp(4f), rect.right + dp(4f), rect.bottom + dp(4f)),
            radius + dp(4f),
            radius + dp(4f),
            glow
        )

        if (shader == null || shaderW != width || shaderH != height) {
            shaderW = width
            shaderH = height
            shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                0xFF1D5B45.toInt(), 0xFF0B1220.toInt(), Shader.TileMode.CLAMP
            )
        }
        fill.shader = shader
        canvas.drawRoundRect(rect, radius, radius, fill)
        canvas.drawRoundRect(rect, radius, radius, stroke)

        val size = min(width, height)
        val gap = size * 0.17f
        val dot = size * 0.072f
        val cx = width / 2f
        val cy = height / 2f
        for (row in 0..2) {
            for (col in 0..2) {
                val x = cx + (col - 1) * gap
                val y = cy + (row - 1) * gap
                val box = RectF(x - dot / 2f, y - dot / 2f, x + dot / 2f, y + dot / 2f)
                val bright = row == 1 && col == 1
                canvas.drawRoundRect(box, dot * 0.35f, dot * 0.35f, if (bright) glyphBright else glyph)
            }
        }
    }
}
