package com.inkflow.sudokuoverlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen transparent overlay that paints solved digits into their detected
 * cells (using per-line coordinates when available) and captures optional 1..9
 * number-pad calibration taps.
 *
 * All public geometry ([solutionRect], [solutionCols], [solutionRows],
 * [calibrationPoints], [contentWidth] / [contentHeight]) is expressed in screen
 * pixels; the view maps it into its own window bounds so status-bar / cutout
 * offsets cannot shift answers off their cells.
 */
class GridOverlayView(context: Context) : View(context) {

    var contentWidth: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    var contentHeight: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    var puzzle: IntArray? = null
        set(value) {
            field = value
            invalidate()
        }

    var solution: IntArray? = null
        set(value) {
            field = value
            startReveal()
            invalidate()
        }

    /** Fallback grid bounds in screen pixels when per-line coordinates are unavailable. */
    var solutionRect: RectF? = null
        set(value) {
            field = value?.let { RectF(it) }
            invalidate()
        }

    /** Optional ten vertical / horizontal line centres in screen pixels. */
    var solutionCols: FloatArray? = null
        set(value) {
            field = value?.takeIf { it.size == 10 }?.copyOf()
            invalidate()
        }

    var solutionRows: FloatArray? = null
        set(value) {
            field = value?.takeIf { it.size == 10 }?.copyOf()
            invalidate()
        }

    var calibrationMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var calibrationDigit: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    var calibrationPoints: Map<Int, PointF> = emptyMap()
        set(value) {
            field = value
            invalidate()
        }

    var onPadTapped: ((digit: Int, x: Float, y: Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val answerBacking = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x52061F16
    }
    private val digitFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val digitStroke = Paint(digitFill).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(1.8f)
        color = 0xE6052418.toInt()
    }
    private val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEB0B1220.toInt()
    }
    private val bannerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = 0x5534D399
    }
    private val bannerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF34D399.toInt()
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val padFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xD90E9F6E.toInt()
    }
    private val padStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = 0xFFFFFFFF.toInt()
    }
    private val padDigit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = dp(16f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private var revealAlpha = 1f
    private var revealAnimator: ValueAnimator? = null
    private val windowLocation = IntArray(2)

    private data class Mapping(val offsetX: Float, val offsetY: Float, val scaleX: Float, val scaleY: Float)

    private fun screenMapping(): Mapping {
        getLocationOnScreen(windowLocation)
        val logicalW = contentWidth.takeIf { it > 0 } ?: width.coerceAtLeast(1)
        val logicalH = contentHeight.takeIf { it > 0 } ?: height.coerceAtLeast(1)
        return Mapping(
            offsetX = windowLocation[0].toFloat(),
            offsetY = windowLocation[1].toFloat(),
            scaleX = width.toFloat() / logicalW.coerceAtLeast(1),
            scaleY = height.toFloat() / logicalH.coerceAtLeast(1)
        )
    }

    private fun startReveal() {
        revealAnimator?.cancel()
        if (solution == null) {
            revealAlpha = 1f
            return
        }
        revealAlpha = 0f
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            addUpdateListener {
                revealAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val map = screenMapping()

        val save = canvas.save()
        canvas.scale(map.scaleX, map.scaleY)
        canvas.translate(-map.offsetX, -map.offsetY)
        drawAnswers(canvas, map.scaleX)
        if (calibrationMode) {
            val radius = dp(19f) / map.scaleX
            for ((digit, point) in calibrationPoints) {
                canvas.drawCircle(point.x, point.y, radius, padFill)
                canvas.drawCircle(point.x, point.y, radius, padStroke)
                val metrics = padDigit.fontMetrics
                val baseline = -(metrics.ascent + metrics.descent) / 2f
                canvas.drawText(digit.toString(), point.x, point.y + baseline, padDigit)
            }
        }
        canvas.restoreToCount(save)

        if (calibrationMode) {
            val instruction = if (calibrationDigit in 1..9) {
                "Tap the game's ${calibrationDigit} button · ${calibrationPoints.size}/9"
            } else {
                "Number pad saved"
            }
            drawBanner(canvas, instruction)
        }
    }

    private fun drawAnswers(canvas: Canvas, viewScaleX: Float) {
        val given = puzzle ?: return
        val solved = solution ?: return
        if (given.size != 81 || solved.size != 81) return
        val digitsRect = solutionRect ?: return
        val cols = solutionCols
        val rows = solutionRows
        val uniformW = digitsRect.width() / 9f
        val uniformH = digitsRect.height() / 9f
        var minCell = min(uniformW, uniformH)
        if (cols != null && rows != null) {
            for (k in 0..8) {
                minCell = min(minCell, min(cols[k + 1] - cols[k], rows[k + 1] - rows[k]))
            }
        }
        if (minCell <= 4f) return
        val textSize = minCell * 0.66f
        digitFill.textSize = textSize
        digitStroke.textSize = textSize
        digitStroke.strokeWidth = max(dp(1.6f) / viewScaleX.coerceAtLeast(0.1f), textSize * 0.095f)
        val alpha = (revealAlpha * 255).roundToInt().coerceIn(0, 255)
        digitFill.alpha = alpha
        digitStroke.alpha = alpha
        answerBacking.alpha = (alpha * 0.30f).roundToInt()
        val metrics = digitFill.fontMetrics
        val baseline = -(metrics.ascent + metrics.descent) / 2f

        for (i in 0 until 81) {
            if (given[i] != 0 || solved[i] !in 1..9) continue
            val col = i % 9
            val row = i / 9
            val left: Float
            val top: Float
            val cw: Float
            val ch: Float
            if (cols != null && rows != null) {
                left = cols[col]
                top = rows[row]
                cw = cols[col + 1] - left
                ch = rows[row + 1] - top
            } else {
                left = digitsRect.left + col * uniformW
                top = digitsRect.top + row * uniformH
                cw = uniformW
                ch = uniformH
            }
            if (cw <= 2f || ch <= 2f) continue
            val cx = left + cw * 0.5f
            val cy = top + ch * 0.5f
            val halfW = min(cw, minCell) * 0.31f
            val halfH = min(ch, minCell) * 0.36f
            val chip = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            canvas.drawRoundRect(chip, halfW * 0.45f, halfW * 0.45f, answerBacking)
            val text = solved[i].toString()
            canvas.drawText(text, cx, cy + baseline, digitStroke)
            canvas.drawText(text, cx, cy + baseline, digitFill)
        }
    }

    private fun drawBanner(canvas: Canvas, text: String) {
        val safeTop = ((screenMapping().offsetY + dp(40f)) * screenMapping().scaleY)
            .coerceIn(dp(8f), max(dp(8f), height * 0.25f))
        val maxWidth = max(dp(120f), width - dp(24f))
        var size = dp(12f)
        bannerText.textSize = size
        while (size > dp(9f) && bannerText.measureText(text) + dp(24f) > maxWidth) {
            size -= dp(0.5f)
            bannerText.textSize = size
        }
        val pillWidth = min(maxWidth, bannerText.measureText(text) + dp(24f))
        val pillHeight = dp(30f)
        val left = (width - pillWidth) / 2f
        val pill = RectF(left, safeTop, left + pillWidth, safeTop + pillHeight)
        canvas.drawRoundRect(pill, dp(15f), dp(15f), bannerBg)
        canvas.drawRoundRect(pill, dp(15f), dp(15f), bannerStroke)
        val metrics = bannerText.fontMetrics
        val baseline = safeTop + (pillHeight - (metrics.ascent + metrics.descent)) / 2f
        canvas.drawText(text, width / 2f, baseline, bannerText)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!calibrationMode) return false
        if (event.actionMasked == MotionEvent.ACTION_UP && calibrationDigit in 1..9) {
            onPadTapped?.invoke(calibrationDigit, event.rawX, event.rawY)
        }
        return true
    }
}
