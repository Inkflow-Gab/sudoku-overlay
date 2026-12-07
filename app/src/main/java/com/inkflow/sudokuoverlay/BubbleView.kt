package com.inkflow.sudokuoverlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * Floating handle with a tonal squircle, 3x3 Sudoku glyph and a compact state
 * indicator (spinner while busy, answer-count badge when solved, alert on error).
 * All drawing stays inside the view bounds so the halo is never clipped into a bar.
 */
class BubbleView(context: Context) : View(context) {

    enum class State { IDLE, BUSY, SOLVED, ERROR }

    var state: State = State.IDLE
        set(value) {
            if (field == value) return
            field = value
            updateSpinner()
            invalidate()
        }

    var badgeCount: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, 99)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2E34D399
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        color = 0xFF34D399.toInt()
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xA334D399.toInt()
    }
    private val glyphBright = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF00E676.toInt()
    }
    private val spinnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        color = 0xFF5DDCFF.toInt()
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0xFF0B1220.toInt()
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = dp(9.5f)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
    }

    private var shader: Shader? = null
    private var spinAngle = 0f
    private var spinner: ValueAnimator? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shader = if (w > 0 && h > 0) {
            LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                0xFF1D5B45.toInt(), 0xFF0B1220.toInt(), Shader.TileMode.CLAMP
            )
        } else {
            null
        }
    }

    private fun updateSpinner() {
        if (state == State.BUSY && isAttachedToWindow) {
            if (spinner == null) {
                spinner = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 950L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        spinAngle = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            spinner?.cancel()
            spinner = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateSpinner()
    }

    override fun onDetachedFromWindow() {
        spinner?.cancel()
        spinner = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val outer = dp(1.5f)
        val inner = dp(4.5f)
        val glowRect = RectF(outer, outer, w - outer, h - outer)
        val rect = RectF(inner, inner, w - inner, h - inner)
        val radius = min(rect.width(), rect.height()) * 0.32f

        val accent = when (state) {
            State.IDLE -> 0xFF34D399.toInt()
            State.BUSY -> 0xFF5DDCFF.toInt()
            State.SOLVED -> 0xFF00E676.toInt()
            State.ERROR -> 0xFFFF8A8A.toInt()
        }
        glow.color = (accent and 0x00FFFFFF) or 0x2E000000
        stroke.color = accent
        canvas.drawRoundRect(glowRect, radius + dp(3f), radius + dp(3f), glow)
        fill.shader = shader
        canvas.drawRoundRect(rect, radius, radius, fill)
        canvas.drawRoundRect(rect, radius, radius, stroke)

        val size = min(rect.width(), rect.height())
        val gap = size * 0.235f
        val dot = size * 0.105f
        val cx = rect.centerX()
        val cy = rect.centerY()
        for (row in 0..2) {
            for (col in 0..2) {
                val x = cx + (col - 1) * gap
                val y = cy + (row - 1) * gap
                val box = RectF(x - dot / 2f, y - dot / 2f, x + dot / 2f, y + dot / 2f)
                val bright = row == 1 && col == 1
                canvas.drawRoundRect(box, dot * 0.35f, dot * 0.35f, if (bright) glyphBright else glyph)
            }
        }

        when (state) {
            State.BUSY -> {
                val ring = RectF(outer + dp(1f), outer + dp(1f), w - outer - dp(1f), h - outer - dp(1f))
                canvas.drawArc(ring, spinAngle, 105f, false, spinnerPaint)
                canvas.drawArc(ring, spinAngle + 180f, 45f, false, spinnerPaint)
            }
            State.SOLVED -> drawBadge(
                canvas,
                if (badgeCount > 0) badgeCount.toString() else "✓",
                0xFF00E676.toInt(),
                0xFF06281C.toInt()
            )
            State.ERROR -> drawBadge(canvas, "!", 0xFFFF8A8A.toInt(), 0xFF2B0B12.toInt())
            State.IDLE -> Unit
        }
    }

    private fun drawBadge(canvas: Canvas, label: String, bg: Int, fg: Int) {
        val r = dp(9.5f)
        val cx = width - r - dp(1.5f)
        val cy = height - r - dp(1.5f)
        badgeBg.color = bg
        badgeText.color = fg
        canvas.drawCircle(cx, cy, r, badgeStroke)
        canvas.drawCircle(cx, cy, r - dp(0.7f), badgeBg)
        val fm = badgeText.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, baseline, badgeText)
    }
}
