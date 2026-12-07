package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen transparent overlay that:
 *  - shows a cyan grid box the user can drag/resize,
 *  - paints solved digits over empty cells,
 *  - captures 1..9 number-pad calibration taps.
 */
class GridOverlayView(context: Context) : View(context) {

    var box: RectF? = null
        set(value) {
            field = value?.let { RectF(it) }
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
            invalidate()
        }

    /** Grid bounds detected by the OCR, in screen pixels. Digits are drawn here. */
    var solutionRect: RectF? = null
        set(value) {
            field = value?.let { RectF(it) }
            invalidate()
        }

    var adjustMode: Boolean = false
        set(value) {
            field = value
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

    var onBoxChanged: ((RectF) -> Unit)? = null
    var onPadTapped: ((digit: Int, x: Float, y: Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        color = 0xFF00E5FF.toInt()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = 0x6600E5FF
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF00E5FF.toInt()
    }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        color = Color.WHITE
    }
    private val digitFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val digitStroke = Paint(digitFill).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0xCC06281C.toInt()
    }
    private val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE60B1220.toInt()
    }
    private val bannerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E5FF.toInt()
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val padFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC0E9F6E.toInt()
    }
    private val padStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.WHITE
    }
    private val padDigit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = dp(16f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var gesture = GESTURE_NONE
    private var downX = 0f
    private var downY = 0f
    private var startBox: RectF? = null

    override fun onDraw(canvas: Canvas) {
        val rect = box ?: return

        if (adjustMode) {
            canvas.drawRect(rect, borderPaint)
            val cw = rect.width() / 9f
            val ch = rect.height() / 9f
            for (i in 1..8) {
                val x = rect.left + i * cw
                val y = rect.top + i * ch
                canvas.drawLine(x, rect.top, x, rect.bottom, gridPaint)
                canvas.drawLine(rect.left, y, rect.right, y, gridPaint)
            }
            for ((x, y) in corners(rect)) {
                canvas.drawCircle(x, y, dp(10f), handleFill)
                canvas.drawCircle(x, y, dp(10f), handleStroke)
            }
            drawBanner(canvas, "Adjust grid: drag box · corner dots resize")
        }

        val given = puzzle
        val solved = solution
        if (given != null && solved != null && given.size == 81 && solved.size == 81) {
            val digitsRect = solutionRect ?: rect
            val cw = digitsRect.width() / 9f
            val ch = digitsRect.height() / 9f
            val textSize = min(cw, ch) * 0.70f
            digitFill.textSize = textSize
            digitStroke.textSize = textSize
            val metrics = digitFill.fontMetrics
            val baseline = -(metrics.ascent + metrics.descent) / 2f
            for (i in 0 until 81) {
                if (given[i] != 0 || solved[i] == 0) continue
                val col = i % 9
                val row = i / 9
                val cx = digitsRect.left + (col + 0.5f) * cw
                val cy = digitsRect.top + (row + 0.5f) * ch + baseline
                val text = solved[i].toString()
                canvas.drawText(text, cx, cy, digitStroke)
                canvas.drawText(text, cx, cy, digitFill)
            }
        }

        if (calibrationMode) {
            for ((digit, point) in calibrationPoints) {
                canvas.drawCircle(point.x, point.y, dp(20f), padFill)
                canvas.drawCircle(point.x, point.y, dp(20f), padStroke)
                val metrics = padDigit.fontMetrics
                val baseline = -(metrics.ascent + metrics.descent) / 2f
                canvas.drawText(digit.toString(), point.x, point.y + baseline, padDigit)
            }
            val done = calibrationPoints.size
            val instruction = if (calibrationDigit in 1..9) {
                "Tap the '$calibrationDigit' button in the game ($done of 9 saved)"
            } else {
                "Number pad saved"
            }
            drawBanner(canvas, instruction)
        }
    }

    private fun drawBanner(canvas: Canvas, text: String) {
        val width = bannerText.measureText(text) + dp(28f)
        val height = dp(34f)
        val left = (this.width - width) / 2f
        val top = dp(64f)
        val rect = RectF(left, top, left + width, top + height)
        canvas.drawRoundRect(rect, dp(17f), dp(17f), bannerBg)
        val metrics = bannerText.fontMetrics
        val baseline = top + (height - (metrics.ascent + metrics.descent)) / 2f
        canvas.drawText(text, this.width / 2f, baseline, bannerText)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!adjustMode && !calibrationMode) return false

        if (calibrationMode) {
            if (event.actionMasked == MotionEvent.ACTION_UP && calibrationDigit in 1..9) {
                onPadTapped?.invoke(calibrationDigit, event.rawX, event.rawY)
            }
            return true
        }

        val rect = box ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.rawX
                val y = event.rawY
                downX = x
                downY = y
                startBox = RectF(rect)
                val hit = dp(28f)
                gesture = when {
                    near(x, y, rect.left, rect.top, hit) -> GESTURE_RESIZE_TL
                    near(x, y, rect.right, rect.top, hit) -> GESTURE_RESIZE_TR
                    near(x, y, rect.left, rect.bottom, hit) -> GESTURE_RESIZE_BL
                    near(x, y, rect.right, rect.bottom, hit) -> GESTURE_RESIZE_BR
                    rect.contains(x, y) -> GESTURE_MOVE
                    else -> GESTURE_NEW
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val start = startBox ?: return true
                val x = event.rawX
                val y = event.rawY
                val next = when (gesture) {
                    GESTURE_MOVE -> {
                        val dx = x - downX
                        val dy = y - downY
                        RectF(start.left + dx, start.top + dy, start.right + dx, start.bottom + dy)
                    }
                    GESTURE_RESIZE_TL -> RectF(x, y, start.right, start.bottom)
                    GESTURE_RESIZE_TR -> RectF(start.left, y, x, start.bottom)
                    GESTURE_RESIZE_BL -> RectF(x, start.top, start.right, y)
                    GESTURE_RESIZE_BR -> RectF(start.left, start.top, x, y)
                    GESTURE_NEW -> RectF(min(downX, x), min(downY, y), max(downX, x), max(downY, y))
                    else -> null
                }
                if (next != null) {
                    normalize(next)
                    if (gesture == GESTURE_MOVE || gesture == GESTURE_NEW) {
                        keepInside(next)
                    }
                    box = next
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val current = box
                val original = startBox
                if (current != null) {
                    normalize(current)
                    if (current.width() < dp(110f) || current.height() < dp(110f)) {
                        if (original != null) box = original
                    } else {
                        keepInside(current)
                        box = current
                        onBoxChanged?.invoke(RectF(current))
                    }
                }
                gesture = GESTURE_NONE
                startBox = null
                return true
            }
        }
        return false
    }

    private fun normalize(rect: RectF) {
        if (rect.left > rect.right) {
            val tmp = rect.left
            rect.left = rect.right
            rect.right = tmp
        }
        if (rect.top > rect.bottom) {
            val tmp = rect.top
            rect.top = rect.bottom
            rect.bottom = tmp
        }
    }

    private fun keepInside(rect: RectF) {
        if (width <= 0 || height <= 0) return
        if (rect.left < 0) rect.offset(-rect.left, 0f)
        if (rect.top < 0) rect.offset(0f, -rect.top)
        if (rect.right > width) rect.offset(width - rect.right, 0f)
        if (rect.bottom > height) rect.offset(0f, height - rect.bottom)
    }

    private fun corners(rect: RectF): List<Pair<Float, Float>> = listOf(
        rect.left to rect.top,
        rect.right to rect.top,
        rect.left to rect.bottom,
        rect.right to rect.bottom
    )

    private fun near(x: Float, y: Float, tx: Float, ty: Float, radius: Float): Boolean {
        return abs(x - tx) <= radius && abs(y - ty) <= radius
    }

    private companion object {
        const val GESTURE_NONE = 0
        const val GESTURE_MOVE = 1
        const val GESTURE_RESIZE_TL = 2
        const val GESTURE_RESIZE_TR = 3
        const val GESTURE_RESIZE_BL = 4
        const val GESTURE_RESIZE_BR = 5
        const val GESTURE_NEW = 6
    }
}
