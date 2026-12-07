package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads a 9x9 Sudoku board from a full-screen capture.
 *
 * The overlay box is expected to be roughly around the board. Dark grid lines are
 * detected and snapped to first, then each cell's interior is OCR'd with ML Kit.
 */
class GridReader(context: Context) : Closeable {

    data class Result(
        val puzzle: IntArray?,
        val givens: Int,
        val error: String? = null,
        val snapped: Boolean = false
    )

    private data class PadCandidate(
        val digit: Int,
        val x: Float,
        val y: Float,
        val height: Int
    )

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun read(full: Bitmap, box: Rect): Result {
        val safe = Rect(box)
        if (safe.left < 0) safe.left = 0
        if (safe.top < 0) safe.top = 0
        if (safe.right > full.width) safe.right = full.width
        if (safe.bottom > full.height) safe.bottom = full.height
        if (safe.width() < 60 || safe.height() < 60) {
            return Result(null, 0, "The scan box is too small. Tap Adjust.")
        }

        val w = safe.width()
        val h = safe.height()
        val crop = Bitmap.createBitmap(full, safe.left, safe.top, w, h)
        val pixels = IntArray(w * h)
        crop.getPixels(pixels, 0, w, 0, 0, w, h)
        crop.recycle()

        val gray = IntArray(w * h)
        var luminanceSum = 0L
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            gray[i] = lum
            luminanceSum += lum
        }
        val lightBackground = luminanceSum / gray.size >= 128
        if (!lightBackground) {
            for (i in gray.indices) gray[i] = 255 - gray[i]
        }

        val snapped = detectGridBounds(gray, w, h)
        val grid = snapped ?: run {
            val inset = max(2, (min(w, h) * 0.012f).toInt())
            Rect(inset, inset, w - inset, h - inset)
        }
        if (grid.width() < w * 0.35f || grid.height() < h * 0.35f) {
            return Result(null, 0, "Couldn't find the grid border. Adjust the box around the board and retry.")
        }

        val norm = IntArray(gray.size)
        for (i in gray.indices) {
            val v = gray[i]
            norm[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val normalized = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        normalized.setPixels(norm, 0, w, 0, 0, w, h)

        val cellW = grid.width() / 9f
        val cellH = grid.height() / 9f
        val puzzle = IntArray(81)
        var givens = 0
        var unknown = 0

        try {
            for (row in 0 until 9) {
                for (col in 0 until 9) {
                    val left = grid.left + col * cellW
                    val top = grid.top + row * cellH

                    val sampleLeft = left + cellW * 0.16f
                    val sampleTop = top + cellH * 0.16f
                    val sampleW = cellW * 0.68f
                    val sampleH = cellH * 0.68f
                    if (!hasInk(gray, w, h, sampleLeft, sampleTop, sampleW, sampleH)) {
                        continue
                    }

                    val digit = recognizeCell(normalized, w, h, left, top, cellW, cellH)
                    if (digit in 1..9) {
                        puzzle[row * 9 + col] = digit
                        givens++
                    } else {
                        unknown++
                    }
                }
            }
        } finally {
            normalized.recycle()
        }

        if (unknown > 0) {
            return Result(null, givens, "Couldn't read $unknown filled cell(s). Adjust the box and scan again.", snapped != null)
        }
        if (givens < 17) {
            return Result(null, givens, "Only $givens clues were found, which is too few. Adjust the box and scan again.", snapped != null)
        }
        return Result(puzzle, givens, null, snapped != null)
    }

    /**
     * Finds 1..9 number-pad buttons below the board using OCR on the lower part of
     * the screenshot. Returns null if they cannot be identified automatically.
     * Coordinates are in screenshot pixels.
     */
    fun detectNumberPad(full: Bitmap, grid: Rect): Map<Int, PointF>? {
        try {
            val top = (grid.bottom + 4).coerceAtMost(full.height - 10)
            val bottom = full.height
            if (bottom - top < 40) return null
            val strip = Bitmap.createBitmap(full, 0, top, full.width, bottom - top)
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(strip, 0)))
            strip.recycle()

            val candidates = mutableListOf<PadCandidate>()

            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val raw = element.text.trim()
                        val digits = raw.filter { it in '1'..'9' }
                        if (digits.length != 1) continue
                        val b = element.boundingBox ?: continue
                        if (b.width() < 4 || b.height() < 10) continue
                        candidates.add(
                            PadCandidate(
                                digit = digits[0] - '0',
                                x = b.centerX().toFloat(),
                                y = (b.centerY() + top).toFloat(),
                                height = b.height()
                            )
                        )
                    }
                }
            }
            if (candidates.size < 9) return null

            val sorted = candidates.sortedBy { it.y }
            val clusters = mutableListOf<MutableList<PadCandidate>>()
            var current = mutableListOf(sorted.first())
            clusters.add(current)
            for (i in 1 until sorted.size) {
                val c = sorted[i]
                val avgY = current.map { it.y }.average().toFloat()
                val avgH = current.map { it.height }.average().toFloat()
                val tolerance = (avgH * 0.9f).coerceAtLeast(24f)
                if (abs(c.y - avgY) <= tolerance) {
                    current.add(c)
                } else {
                    current = mutableListOf(c)
                    clusters.add(current)
                }
            }

            for (cluster in clusters) {
                val byDigit = cluster.groupBy { it.digit }
                if (byDigit.size < 9) continue
                val medianY = cluster.map { it.y }.sorted()[cluster.size / 2]
                val medianH = cluster.map { it.height }.sorted()[cluster.size / 2]
                val points = mutableMapOf<Int, PointF>()
                for (d in 1..9) {
                    val options = byDigit[d] ?: break
                    val best = options.minByOrNull {
                        abs(it.y - medianY) + abs(it.height - medianH) * 2f
                    } ?: continue
                    points[d] = PointF(best.x, best.y)
                }
                if (points.size == 9) return points
            }
        } catch (_: Throwable) {
            // fall through to manual calibration
        }
        return null
    }

    private fun hasInk(
        gray: IntArray,
        width: Int,
        height: Int,
        leftF: Float,
        topF: Float,
        wF: Float,
        hF: Float
    ): Boolean {
        val left = leftF.toInt().coerceIn(0, width - 1)
        val top = topF.toInt().coerceIn(0, height - 1)
        val right = (leftF + wF).toInt().coerceIn(left + 1, width)
        val bottom = (topF + hF).toInt().coerceIn(top + 1, height)
        var dark = 0
        var total = 0
        for (y in top until bottom) {
            val rowOffset = y * width
            for (x in left until right) {
                if (gray[rowOffset + x] < 120) dark++
                total++
            }
        }
        return total > 0 && dark.toFloat() / total >= 0.012f
    }

    private fun recognizeCell(
        normalized: Bitmap,
        width: Int,
        height: Int,
        cellLeft: Float,
        cellTop: Float,
        cellW: Float,
        cellH: Float
    ): Int {
        val left = (cellLeft + cellW * 0.12f).toInt().coerceIn(0, width - 2)
        val top = (cellTop + cellH * 0.12f).toInt().coerceIn(0, height - 2)
        val right = (cellLeft + cellW * 0.88f).toInt().coerceIn(left + 2, width)
        val bottom = (cellTop + cellH * 0.88f).toInt().coerceIn(top + 2, height)

        val cell = Bitmap.createBitmap(normalized, left, top, right - left, bottom - top)
        val scaled = Bitmap.createScaledBitmap(cell, 160, 160, true)
        cell.recycle()
        val padded = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        Canvas(padded).apply {
            drawColor(Color.WHITE)
            drawBitmap(scaled, 16f, 16f, null)
        }
        scaled.recycle()

        var digit = recognizePadded(padded)
        if (digit !in 1..9) {
            val thresholded = threshold(padded)
            padded.recycle()
            digit = recognizePadded(thresholded)
            thresholded.recycle()
        } else {
            padded.recycle()
        }
        return digit
    }

    private fun threshold(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
            out[i] = if (lum < 150) Color.BLACK else Color.WHITE
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
    }

    private fun recognizePadded(bitmap: Bitmap): Int {
        return try {
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
            val digits = mutableListOf<Int>()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val raw = element.text.trim()
                        val ds = raw.filter { it in '1'..'9' }
                        if (ds.length == 1) digits.add(ds[0] - '0')
                    }
                }
            }
            if (digits.isEmpty()) return -1
            digits.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Finds the outer two grid lines by counting dark pixels in every column/row.
     * Returns null when the profile does not look like a Sudoku border.
     */
    private fun detectGridBounds(gray: IntArray, width: Int, height: Int): Rect? {
        val colScore = IntArray(width)
        val rowScore = IntArray(height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                if (gray[offset + x] < 105) {
                    colScore[x]++
                    rowScore[y]++
                }
            }
        }

        val colThreshold = height * 0.28f
        val rowThreshold = width * 0.28f
        val cols = (0 until width).filter { colScore[it] > colThreshold }
        val rows = (0 until height).filter { rowScore[it] > rowThreshold }
        if (cols.size < 2 || rows.size < 2) return null

        val left = cols.first()
        val right = cols.last()
        val top = rows.first()
        val bottom = rows.last()
        if (right - left < width * 0.45f || bottom - top < height * 0.45f) return null
        return Rect(left, top, right, bottom)
    }

    override fun close() {
        recognizer.close()
    }
}
