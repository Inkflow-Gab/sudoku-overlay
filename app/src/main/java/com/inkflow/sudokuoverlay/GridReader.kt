package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads a 9x9 Sudoku board from a full-screen capture.
 *
 * The overlay box is expected to be roughly around the board. The ten grid lines
 * are detected first, then the whole board is OCR'd in one pass. Any cell that
 * pass misses is retried on its own, which keeps a scan fast and still robust.
 */
class GridReader(context: Context) : Closeable {

    data class Result(
        val puzzle: IntArray?,
        val givens: Int,
        val error: String? = null,
        val snapped: Boolean = false,
        val gridRect: Rect? = null
    )

    private data class PadCandidate(
        val digit: Int,
        val x: Float,
        val y: Float,
        val height: Int
    )

    private data class DetectedGrid(val cols: IntArray, val rows: IntArray) {
        val left: Int get() = cols.first()
        val top: Int get() = rows.first()
        val right: Int get() = cols.last()
        val bottom: Int get() = rows.last()

        fun toRect(): Rect = Rect(left, top, right, bottom)
    }

    private data class BoardImage(val bitmap: Bitmap, val scale: Float)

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
        val darkTheme = luminanceSum / gray.size < 128
        if (darkTheme) {
            for (i in gray.indices) gray[i] = 255 - gray[i]
        }

        val detected = detectGrid(gray, w, h)
        if (detected == null) {
            return Result(
                null,
                0,
                "Couldn't find the 9×9 grid. Put the box tightly around the board and retry."
            )
        }
        val grid = detected.toRect()
        if (grid.width() < w * 0.35f || grid.height() < h * 0.35f) {
            return Result(
                null,
                0,
                "Couldn't find the grid border. Adjust the box around the board and retry."
            )
        }
        val gridFull = Rect(
            grid.left + safe.left,
            grid.top + safe.top,
            grid.right + safe.left,
            grid.bottom + safe.top
        )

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
        val unknownCells = mutableListOf<String>()

        try {
            // Fast path: one OCR pass over the whole grid with the lines erased.
            val board = createBoardBitmap(normalized, detected)
            val boardDigits = recognizeBoard(board, detected)
            board.bitmap.recycle()
            Log.d(
                TAG,
                "grid=${grid.left},${grid.top},${grid.right},${grid.bottom} " +
                    "dark=$darkTheme boardDigits=${boardDigits.size}"
            )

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

                    val index = row * 9 + col
                    var digit = boardDigits[index] ?: -1
                    if (digit !in 1..9) {
                        digit = recognizeCell(normalized, w, h, left, top, cellW, cellH)
                    }
                    if (digit in 1..9) {
                        puzzle[index] = digit
                        givens++
                    } else {
                        unknown++
                        unknownCells.add("R${row + 1}C${col + 1}")
                    }
                }
            }
        } finally {
            normalized.recycle()
        }

        val duplicates = findDuplicates(puzzle)
        if (duplicates.isNotEmpty()) {
            Log.w(TAG, "duplicate readings at ${duplicates.joinToString()}")
            // A single bad cell is common; re-read the conflicting cells one by one.
            normalizedForRetry(gray, w, h, grid, cellW, cellH, puzzle, duplicates)
            val stillBad = findDuplicates(puzzle)
            if (stillBad.isNotEmpty()) {
                return Result(
                    null,
                    givens,
                    "Two cells were read as the same digit. Adjust the box and scan again.",
                    true,
                    gridFull
                )
            }
        }

        Log.d(TAG, "givens=$givens unknown=$unknown puzzle=${puzzleString(puzzle)}")
        if (unknown > 0) {
            val cells = unknownCells.take(4).joinToString(", ")
            val suffix = if (unknownCells.size > 4) "…" else ""
            return Result(
                null,
                givens,
                "Couldn't read $unknown filled cell(s) ($cells$suffix). Adjust the box and scan again.",
                true,
                gridFull
            )
        }
        if (givens < 17) {
            return Result(
                null,
                givens,
                "Only $givens clues were found, which is too few. Adjust the box and scan again.",
                true,
                gridFull
            )
        }
        return Result(puzzle, givens, null, true, gridFull)
    }

    /**
     * Rebuilds a small normalized crop just for the conflicting cells. This is
     * only used when the whole-board pass produced a duplicate digit.
     */
    private fun normalizedForRetry(
        gray: IntArray,
        w: Int,
        h: Int,
        grid: Rect,
        cellW: Float,
        cellH: Float,
        puzzle: IntArray,
        cells: Set<Int>
    ) {
        val norm = IntArray(gray.size)
        for (i in gray.indices) {
            val v = gray[i]
            norm[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val normalized = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        normalized.setPixels(norm, 0, w, 0, 0, w, h)
        try {
            for (index in cells) {
                val row = index / 9
                val col = index % 9
                val digit = recognizeCell(
                    normalized,
                    w,
                    h,
                    grid.left + col * cellW,
                    grid.top + row * cellH,
                    cellW,
                    cellH
                )
                if (digit in 1..9) puzzle[index] = digit
            }
        } finally {
            normalized.recycle()
        }
    }

    /**
     * Finds 1..9 number-pad buttons below the board using OCR on the lower part of
     * the screenshot. Returns null if they cannot be identified automatically.
     * Coordinates are in screenshot pixels.
     */
    fun detectNumberPad(full: Bitmap, grid: Rect): Map<Int, PointF>? {
        try {
            val top = (grid.bottom + 2).coerceAtMost(full.height - 10)
            val bottom = full.height
            if (bottom - top < 60) return null
            val strip = Bitmap.createBitmap(full, 0, top, full.width, bottom - top)
            val prepared = prepareStripForOcr(strip)
            strip.recycle()
            val text = try {
                Tasks.await(
                    recognizer.process(InputImage.fromBitmap(prepared, 0)),
                    8,
                    TimeUnit.SECONDS
                )
            } finally {
                prepared.recycle()
            }

            val candidates = mutableListOf<PadCandidate>()

            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val digit = parseSingleDigit(element.text) ?: continue
                        val b = element.boundingBox ?: continue
                        if (b.width() < 4 || b.height() < 10) continue
                        candidates.add(
                            PadCandidate(
                                digit = digit,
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
        } catch (t: Throwable) {
            Log.w(TAG, "number pad OCR failed", t)
        }
        return null
    }

    /**
     * Converts the strip below the board into clean dark-on-white text. The game
     * uses light blue digits on dark buttons, which ML Kit reads poorly otherwise.
     */
    private fun prepareStripForOcr(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h)
        var sum = 0L
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            gray[i] = lum
            sum += lum
        }
        val invert = sum / gray.size < 128
        val out = IntArray(w * h)
        for (i in gray.indices) {
            var v = gray[i]
            if (invert) v = 255 - v
            out[i] = if (v < 160) Color.BLACK else Color.WHITE
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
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
        val left = (cellLeft + cellW * 0.10f).toInt().coerceIn(0, width - 2)
        val top = (cellTop + cellH * 0.10f).toInt().coerceIn(0, height - 2)
        val right = (cellLeft + cellW * 0.90f).toInt().coerceIn(left + 2, width)
        val bottom = (cellTop + cellH * 0.90f).toInt().coerceIn(top + 2, height)

        val cell = Bitmap.createBitmap(normalized, left, top, right - left, bottom - top)
        val scaled = Bitmap.createScaledBitmap(cell, 192, 192, true)
        cell.recycle()
        val padded = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888)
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

    /**
     * ML Kit occasionally returns a lookalike letter for a single digit (I for 1,
     * S for 5, …). Sudoku cells only ever contain digits, so map those back.
     */
    private fun parseSingleDigit(raw: String): Int? {
        val cleaned = raw.filter { it.isLetterOrDigit() }
        if (cleaned.length != 1) return null
        val c = cleaned[0]
        if (c in '1'..'9') return c - '0'
        return when (c.uppercaseChar()) {
            'I', 'L' -> 1
            'Z' -> 2
            'S' -> 5
            'G' -> 6
            'T' -> 7
            'B' -> 8
            'Q' -> 9
            else -> null
        }
    }

    private fun recognizePadded(bitmap: Bitmap): Int {
        return try {
            val text = Tasks.await(
                recognizer.process(InputImage.fromBitmap(bitmap, 0)),
                5,
                TimeUnit.SECONDS
            )
            val digits = mutableListOf<Int>()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        parseSingleDigit(element.text)?.let { digits.add(it) }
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
     * Runs one OCR pass over the whole board. Text elements are mapped to cells by
     * their center, which is far faster than 81 separate recognitions.
     */
    private fun recognizeBoard(board: BoardImage, grid: DetectedGrid): Map<Int, Int> {
        val result = mutableMapOf<Int, Int>()
        val bitmap = board.bitmap
        val scale = board.scale
        val rect = grid.toRect()
        val colLines = FloatArray(10) { (grid.cols[it] - rect.left) * scale }
        val rowLines = FloatArray(10) { (grid.rows[it] - rect.top) * scale }
        val avgCellW = (colLines[9] - colLines[0]) / 9f
        val avgCellH = (rowLines[9] - rowLines[0]) / 9f

        try {
            val text = Tasks.await(
                recognizer.process(InputImage.fromBitmap(bitmap, 0)),
                15,
                TimeUnit.SECONDS
            )
            val candidates = mutableMapOf<Int, MutableList<Pair<Int, Float>>>()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val digit = parseSingleDigit(element.text) ?: continue
                        val b = element.boundingBox ?: continue
                        if (b.width() > avgCellW * 0.92f || b.height() > avgCellH * 0.92f) continue
                        val col = cellIndex(b.exactCenterX(), colLines) ?: continue
                        val row = cellIndex(b.exactCenterY(), rowLines) ?: continue
                        val index = row * 9 + col
                        val cx = (colLines[col] + colLines[col + 1]) / 2f
                        val cy = (rowLines[row] + rowLines[row + 1]) / 2f
                        val distance = abs(b.exactCenterX() - cx) + abs(b.exactCenterY() - cy)
                        candidates.getOrPut(index) { mutableListOf() }
                            .add(digit to distance)
                    }
                }
            }
            for ((index, list) in candidates) {
                val best = list.minByOrNull { it.second } ?: continue
                result[index] = best.first
            }
        } catch (t: Throwable) {
            Log.w(TAG, "whole-board OCR failed", t)
        }
        return result
    }

    private fun cellIndex(value: Float, lines: FloatArray): Int? {
        for (i in 0 until 9) {
            if (value >= lines[i] && value < lines[i + 1]) return i
        }
        return null
    }

    /**
     * Crops the detected grid, scales it up and paints the grid lines white so
     * ML Kit sees clean, separated digits on a light background.
     */
    private fun createBoardBitmap(normalized: Bitmap, grid: DetectedGrid): BoardImage {
        val rect = grid.toRect()
        val source = Bitmap.createBitmap(
            normalized,
            rect.left,
            rect.top,
            rect.width(),
            rect.height()
        )
        val scale = 2f
        val scaled = Bitmap.createBitmap(
            (rect.width() * scale).toInt(),
            (rect.height() * scale).toInt(),
            Bitmap.Config.ARGB_8888
        )
        Canvas(scaled).drawBitmap(
            source,
            null,
            Rect(0, 0, scaled.width, scaled.height),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        source.recycle()
        val canvas = Canvas(scaled)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val half = 4f
        for (x in grid.cols) {
            val sx = (x - rect.left) * scale
            canvas.drawRect(sx - half, 0f, sx + half, scaled.height.toFloat(), linePaint)
        }
        for (y in grid.rows) {
            val sy = (y - rect.top) * scale
            canvas.drawRect(0f, sy - half, scaled.width.toFloat(), sy + half, linePaint)
        }
        return BoardImage(scaled, scale)
    }

    /**
     * Finds ten evenly spaced grid lines. The crop usually contains extra text
     * (toolbar, number pad, status bar), so simply taking the first and last
     * candidates would stretch the grid. Instead, try every run of ten lines and
     * keep the one whose spacing is most consistent.
     */
    private fun detectGrid(gray: IntArray, width: Int, height: Int): DetectedGrid? {
        val background = medianBackground(gray)
        val colScore = IntArray(width)
        val rowScore = IntArray(height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                if (abs(gray[offset + x] - background) > 28) {
                    colScore[x]++
                    rowScore[y]++
                }
            }
        }

        val colThreshold = max(height * 0.18f, 30f)
        val rowThreshold = max(width * 0.18f, 30f)
        val colCandidates = clusterIndices((0 until width).filter { colScore[it] > colThreshold })
        val rowCandidates = clusterIndices((0 until height).filter { rowScore[it] > rowThreshold })
        val cols = bestTenLines(colCandidates) ?: return null
        val rows = bestTenLines(rowCandidates) ?: return null

        val grid = DetectedGrid(cols, rows)
        val rect = grid.toRect()
        if (rect.width() < width * 0.35f || rect.height() < height * 0.35f) return null
        val ratio = rect.width().toFloat() / rect.height().toFloat()
        if (ratio !in 0.72f..1.38f) return null
        return grid
    }

    private fun bestTenLines(lines: List<Int>): IntArray? {
        if (lines.size < 10) return null
        var best: IntArray? = null
        var bestScore = Double.MAX_VALUE
        for (start in 0..lines.size - 10) {
            val seq = IntArray(10) { lines[start + it] }
            val span = seq[9] - seq[0]
            if (span <= 0) continue
            val gap = span / 9.0
            var maxDeviation = 0.0
            for (i in 1 until 10) {
                maxDeviation = max(maxDeviation, abs((seq[i] - seq[i - 1]) - gap))
            }
            val consistency = maxDeviation / gap
            if (consistency > 0.16) continue
            // Prefer the widest, most evenly spaced run (the board, not small text).
            val score = consistency * 1000.0 - span * 0.001
            if (score < bestScore) {
                bestScore = score
                best = seq
            }
        }
        return best
    }

    private fun findDuplicates(puzzle: IntArray): Set<Int> {
        val bad = mutableSetOf<Int>()
        fun check(indices: IntArray) {
            val seen = mutableMapOf<Int, Int>()
            for (index in indices) {
                val digit = puzzle[index]
                if (digit == 0) continue
                val previous = seen.put(digit, index)
                if (previous != null) {
                    bad.add(previous)
                    bad.add(index)
                }
            }
        }
        for (r in 0..8) check(IntArray(9) { r * 9 + it })
        for (c in 0..8) check(IntArray(9) { it * 9 + c })
        for (br in 0..2) {
            for (bc in 0..2) {
                check(IntArray(9) {
                    val r = br * 3 + it / 3
                    val c = bc * 3 + it % 3
                    r * 9 + c
                })
            }
        }
        return bad
    }

    private fun puzzleString(puzzle: IntArray): String {
        val builder = StringBuilder()
        for (r in 0..8) {
            for (c in 0..8) {
                val value = puzzle[r * 9 + c]
                builder.append(if (value == 0) '.' else value)
            }
            if (r < 8) builder.append('/')
        }
        return builder.toString()
    }

    private fun medianBackground(gray: IntArray): Int {
        val histogram = IntArray(256)
        var count = 0
        var i = 0
        while (i < gray.size) {
            histogram[gray[i].coerceIn(0, 255)]++
            count++
            i += 5
        }
        if (count == 0) return 128
        var seen = 0
        for (value in 0..255) {
            seen += histogram[value]
            if (seen >= count / 2) return value
        }
        return 128
    }

    private fun clusterIndices(values: List<Int>): List<Int> {
        if (values.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        var start = values[0]
        var previous = values[0]
        for (i in 1 until values.size) {
            val value = values[i]
            if (value - previous > 3) {
                result.add((start + previous) / 2)
                start = value
            }
            previous = value
        }
        result.add((start + previous) / 2)
        return result
    }

    override fun close() {
        recognizer.close()
    }

    private companion object {
        const val TAG = "SudokuGridReader"
    }
}
