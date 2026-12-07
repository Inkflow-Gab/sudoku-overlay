package com.inkflow.sudokuoverlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Lazily renders 1..9 in the device's system sans / serif / monospace faces once
 * per process to supply [DigitShape] templates. Includes base-less '1' variants
 * when a face draws a wide bottom foot (UI fonts such as Roboto / Easybrain's
 * often omit it). No assets or network models required.
 */
object DigitTemplates {

    private const val CANVAS_W = 120
    private const val CANVAS_H = 140

    @Volatile
    private var cached: List<DigitShape.Template>? = null

    fun get(): List<DigitShape.Template> {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return it }
            build().also { cached = it }
        }
    }

    private fun build(): List<DigitShape.Template> {
        val typefaces = listOf(
            Typeface.create("sans-serif", Typeface.NORMAL),
            Typeface.create("sans-serif", Typeface.BOLD),
            Typeface.create("sans-serif-light", Typeface.NORMAL),
            Typeface.create("serif", Typeface.NORMAL),
            Typeface.create("monospace", Typeface.NORMAL)
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.BLACK
            textSize = 64f
        }
        val out = ArrayList<DigitShape.Template>(typefaces.size * 9 + 4)
        for (tf in typefaces) {
            paint.typeface = tf
            for (digit in 1..9) {
                val (gray, w, h) = renderDigit(digit, paint) ?: continue
                DigitShape.fromTemplateGray(gray, w, h)?.let { out.add(DigitShape.Template(digit, it)) }
                if (digit == 1) {
                    DigitShape.footlessOneFromGray(gray, w, h)?.let { out.add(DigitShape.Template(1, it)) }
                }
            }
        }
        return out
    }

    private fun renderDigit(digit: Int, paint: Paint): Triple<IntArray, Int, Int>? = runCatching {
        val bmp = Bitmap.createBitmap(CANVAS_W, CANVAS_H, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val label = digit.toString()
            val fm = paint.fontMetrics
            val x = (CANVAS_W - paint.measureText(label)) / 2f
            val y = (CANVAS_H - (fm.ascent + fm.descent)) / 2f
            canvas.drawText(label, x, y, paint)
            val px = IntArray(CANVAS_W * CANVAS_H)
            bmp.getPixels(px, 0, CANVAS_W, 0, 0, CANVAS_W, CANVAS_H)
            val gray = IntArray(px.size) { px[it] and 0xFF }
            Triple(gray, CANVAS_W, CANVAS_H)
        } finally {
            bmp.recycle()
        }
    }.getOrNull()
}
