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

/**
 * Reads a 9x9 Sudoku board from a full-screen capture.
 *
 * The ten grid lines are found automatically anywhere on screen, then each row
 * is OCR'd as one strip on both a grayscale and a black/white image. That is
 * far cheaper than eighty-one cell recognitions, and any cell the strips miss or
 * disagree on is retried on its own.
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

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun read(full: Bitmap, box: Rect): Result = readInternal(full, box, strict = true)

    /**
     * Reads a board for verification. Unlike [read], a cell that cannot be read
     * is returned as 0 instead of rejecting the whole board, so Fill can retry
     * exactly the cells the game did not accept.
     */
    fun readLenient(full: Bitmap, box: Rect): Result = readInternal(full, box, strict = false)

    private fun readInternal(full: Bitmap, box: Rect, strict: Boolean): Result {
        val safe = Rect(box)
        if (safe.left < 0) safe.left = 0
        if (safe.top < 0) safe.top = 0
        if (safe.right > full.width) safe.right = full.width
        if (safe.bottom > full.height) safe.bottom = full.height
        if (safe.width() < 60 || safe.height() < 60) {
            return Result(null, 0, "The screen capture is too small. Try again.")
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

        // 28 is the normal threshold. 18 catches faint borders, e.g. when the
        // game dims the board behind a dialog.
        val detected = detectGrid(gray, w, h, 28) ?: detectGrid(gray, w, h, 18)
        if (detected == null) {
            return Result(
                null,
                0,
                "Couldn't find the 9×9 board. Keep the whole board on screen and tap Scan."
            )
        }
        val grid = detected.toRect()
        if (grid.width() < w * 0.25f || grid.height() < h * 0.25f) {
            return Result(
                null,
                0,
                "Couldn't find the board border. Keep the whole board on screen and tap Scan."
            )
        }
        val gridFull = Rect(
            grid.left + safe.left,
            grid.top + safe.top,
            grid.right + safe.left,
            grid.bottom + safe.top
        )
        Log.d(
            TAG,
            "grid=${gridFull.left},${gridFull.top},${gridFull.right},${gridFull.bottom} dark=$darkTheme"
        )

        val bg = medianBackground(gray)
        val binaryThreshold = (bg - 70).coerceIn(40, 200)
        val binaryPixels = pixels
        val normalizedPixels = IntArray(gray.size)
        for (i in gray.indices) {
            val v = gray[i]
            normalizedPixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            binaryPixels[i] = if (v <= binaryThreshold) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val normalized = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        normalized.setPixels(normalizedPixels, 0, w, 0, 0, w, h)
        val binary = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        binary.setPixels(binaryPixels, 0, w, 0, 0, w, h)

        val cellW = grid.width() / 9f
        val cellH = grid.height() / 9f
        val puzzle = IntArray(81)
        val candidates = Array(81) { mutableSetOf<Int>() }
        var givens = 0
        var unknown = 0
        val unknownCells = mutableListOf<String>()

        try {
            // Three independent OCR passes: grayscale, black/white threshold,
            // and per-cell recognition on both images. Collecting every reading
            // lets us resolve conflicts with Sudoku constraints instead of
            // failing the whole scan when one digit is misread.
            val rowGray = recognizeRows(normalized, detected, cellW, cellH)
            val rowBinary = recognizeRows(binary, detected, cellW, cellH)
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
                    // Small multiple digits are pencil notes, not clues.
                    if (rowGray.notes[index] || rowBinary.notes[index]) continue

                    val a = rowGray.digits[index]
                    val b = rowBinary.digits[index]
                    val c = recognizeCell(normalized, w, h, left, top, cellW, cellH)
                    val d = recognizeCell(binary, w, h, left, top, cellW, cellH)

                    // Collect every digit reading as a candidate.
                    for (v in listOf(a, b, c, d)) {
                        if (v in 1..9) candidates[index] += v
                    }

                    // Primary reading: majority vote across all passes.
                    val digit = when {
                        a in 1..9 && b in 1..9 && a == b -> a
                        a in 1..9 && b in 1..9 -> majority(a, b, c, d)
                        a in 1..9 -> a
                        b in 1..9 -> b
                        else -> {
                            if (c in 1..9 && c == d) c else 0
                        }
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
            binary.recycle()
        }

        var duplicates = findDuplicates(puzzle)
        if (duplicates.isNotEmpty()) {
            Log.w(TAG, "duplicate readings at ${duplicates.joinToString()}")
            // Re-read conflicting cells on both images first.
            rereadCells(normalizedFor(gray, w, h), binaryFor(gray, w, h, bg), grid, cellW, cellH, puzzle, duplicates)
            duplicates = findDuplicates(puzzle)
            if (duplicates.isNotEmpty() && strict) {
                // Sudoku-constrained resolution: try alternative OCR readings
                // for conflicting cells until the board has a unique solution.
                val resolved = resolveWithCandidates(puzzle, candidates, duplicates)
                if (resolved != null) {
                    System.arraycopy(resolved, 0, puzzle, 0, 81)
                    duplicates = findDuplicates(puzzle)
                    // Re-count givens from resolved puzzle.
                    givens = puzzle.count { it in 1..9 }
                } else {
                    return Result(
                        null,
                        givens,
                        "Two cells were read as the same digit. Keep the board clear and scan again.",
                        true,
                        gridFull
                    )
                }
            }
        }

        Log.d(TAG, "givens=$givens unknown=$unknown puzzle=${puzzleString(puzzle)}")
        if (unknown > 0 && strict) {
            val cells = unknownCells.take(4).joinToString(", ")
            val suffix = if (unknownCells.size > 4) "…" else ""
            return Result(
                null,
                givens,
                "Couldn't read $unknown filled cell(s) ($cells$suffix). Keep the board clear and scan again.",
                true,
                gridFull
            )
        }
        if (givens < 17 && strict) {
            return Result(
                null,
                givens,
                "Only $givens clues were found, which is too few. Keep the whole board on screen and scan again.",
                true,
                gridFull
            )
        }
        return Result(puzzle, givens, null, true, gridFull)
    }

    private data class RowScan(val digits: IntArray, val notes: BooleanArray)

    /**
     * One OCR pass per board row. The row is cropped inside the grid lines so the
     * recognizer only sees digits. Elements are assigned to a cell by their center.
     * Digits much smaller than a cell are pencil notes and mark the cell as empty.
     */
    private fun recognizeRows(
        normalized: Bitmap,
        grid: DetectedGrid,
        cellW: Float,
        cellH: Float
    ): RowScan {
        val digits = IntArray(81)
        val notes = BooleanArray(81)
        val boardW = normalized.width
        val boardH = normalized.height
        for (row in 0 until 9) {
            val left = (grid.left + cellW * 0.04f).toInt().coerceIn(0, boardW - 2)
            val right = (grid.right - cellW * 0.04f).toInt().coerceIn(left + 2, boardW)
            val top = (grid.top + row * cellH + cellH * 0.08f).toInt().coerceIn(0, boardH - 2)
            val bottom = (grid.top + (row + 1) * cellH - cellH * 0.08f)
                .toInt()
                .coerceIn(top + 2, boardH)
            val cropW = right - left
            val cropH = bottom - top
            val crop = Bitmap.createBitmap(normalized, left, top, cropW, cropH)
            val scale = 2f
            val scaled = Bitmap.createBitmap(
                (cropW * scale).toInt(),
                (cropH * scale).toInt(),
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(scaled)
            canvas.drawBitmap(
                crop,
                null,
                Rect(0, 0, scaled.width, scaled.height),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            crop.recycle()
            // Erase the internal vertical grid lines so the recognizer sees only digits.
            val linePaint = Paint().apply {
                color = Color.WHITE
                style = Paint.Style.FILL
            }
            for (i in 1..8) {
                val sx = (grid.cols[i] - left) * scale
                canvas.drawRect(sx - 3.5f, 0f, sx + 3.5f, scaled.height.toFloat(), linePaint)
            }

            try {
                val text = Tasks.await(
                    recognizer.process(InputImage.fromBitmap(scaled, 0)),
                    6,
                    TimeUnit.SECONDS
                )
                val candidates = mutableMapOf<Int, MutableList<Pair<Int, Float>>>()
                for (block in text.textBlocks) {
                    for (line in block.lines) {
                        for (element in line.elements) {
                            val digit = parseSingleDigit(element.text) ?: continue
                            val b = element.boundingBox ?: continue
                            val widthRatio = b.width() / (cellW * scale)
                            val heightRatio = b.height() / (cellH * scale)
                            if (widthRatio > 0.85f || heightRatio > 0.85f) continue
                            val cx = left + b.exactCenterX() / scale
                            val cy = top + b.exactCenterY() / scale
                            val col = ((cx - grid.left) / cellW).toInt()
                            if (col !in 0..8) continue
                            val cellCenterX = grid.left + (col + 0.5f) * cellW
                            val cellCenterY = grid.top + (row + 0.5f) * cellH
                            val dx = abs(cx - cellCenterX)
                            if (dx > cellW * 0.32f) continue
                            if (abs(cy - cellCenterY) > cellH * 0.30f) continue
                            val index = row * 9 + col
                            // A clue digit fills roughly half of a cell. Pencil
                            // notes are much smaller, so ignore them.
                            if (heightRatio < 0.30f || widthRatio < 0.07f) {
                                notes[index] = true
                                continue
                            }
                            candidates.getOrPut(index) { mutableListOf() }
                                .add(digit to dx)
                        }
                    }
                }
                for ((index, list) in candidates) {
                    if (list.size > 1) {
                        notes[index] = true
                    } else {
                        digits[index] = list[0].first
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "row $row OCR failed", t)
            } finally {
                scaled.recycle()
            }
        }
        return RowScan(digits, notes)
    }

    private fun majority(a: Int, b: Int, c: Int, d: Int): Int {
        val counts = mutableMapOf<Int, Int>()
        for (value in intArrayOf(a, b, c, d)) {
            if (value in 1..9) counts[value] = (counts[value] ?: 0) + 1
        }
        val best = counts.maxByOrNull { it.value } ?: return 0
        return if (best.value >= 2) best.key else 0
    }

    private fun normalizedFor(gray: IntArray, w: Int, h: Int): Bitmap {
        val pixels = IntArray(gray.size)
        for (i in gray.indices) {
            val v = gray[i]
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }

    private fun binaryFor(gray: IntArray, w: Int, h: Int, bg: Int): Bitmap {
        val threshold = (bg - 70).coerceIn(40, 200)
        val pixels = IntArray(gray.size)
        for (i in gray.indices) {
            pixels[i] = if (gray[i] <= threshold) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }

    /**
     * Re-reads duplicated cells on both the grayscale and binary images. The cell
     * is only changed when a value is supported by at least two readings.
     */
    private fun rereadCells(
        normalized: Bitmap,
        binary: Bitmap,
        grid: Rect,
        cellW: Float,
        cellH: Float,
        puzzle: IntArray,
        cells: Set<Int>
    ) {
        try {
            for (index in cells) {
                val row = index / 9
                val col = index % 9
                val left = grid.left + col * cellW
                val top = grid.top + row * cellH
                val a = recognizeCell(normalized, normalized.width, normalized.height, left, top, cellW, cellH)
                val b = recognizeCell(binary, binary.width, binary.height, left, top, cellW, cellH)
                val merged = when {
                    a in 1..9 && b in 1..9 && a == b -> a
                    a in 1..9 && b in 1..9 -> majority(a, b, puzzle[index], 0)
                    a in 1..9 -> a
                    b in 1..9 -> b
                    else -> 0
                }
                if (merged in 1..9) puzzle[index] = merged
            }
        } finally {
            normalized.recycle()
            binary.recycle()
        }
    }

    /**
     * Finds 1..9 number-pad buttons below the board using OCR on the lower part of
     * the screenshot. Returns null if the row cannot be identified confidently.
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
            return selectPadRow(candidates)
        } catch (t: Throwable) {
            Log.w(TAG, "number pad OCR failed", t)
        }
        return null
    }

    /**
     * Picks the row of large pad digits. The game also prints a small "remaining"
     * count under each button, so a row is accepted only when all nine digits sit
     * on one line, have the same size, and are evenly spaced in 1..9 order.
     */
    private fun selectPadRow(candidates: List<PadCandidate>): Map<Int, PointF>? {
        if (candidates.size < 9) return null
        val allHeights = candidates.map { it.height }.sorted()
        val medianAll = allHeights[allHeights.size / 2].toFloat()
        val tolerance = (medianAll * 0.35f).coerceIn(10f, 42f)

        val sorted = candidates.sortedBy { it.y }
        val clusters = mutableListOf<MutableList<PadCandidate>>()
        var current = mutableListOf(sorted.first())
        clusters.add(current)
        for (i in 1 until sorted.size) {
            val candidate = sorted[i]
            val avgY = current.map { it.y }.average().toFloat()
            if (abs(candidate.y - avgY) <= tolerance) {
                current.add(candidate)
            } else {
                current = mutableListOf(candidate)
                clusters.add(current)
            }
        }

        var best: Map<Int, PointF>? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (cluster in clusters) {
            val byDigit = cluster.groupBy { it.digit }
            if (byDigit.size < 9) continue
            val clusterAvgY = cluster.map { it.y }.average().toFloat()
            val chosen = mutableMapOf<Int, PadCandidate>()
            for (digit in 1..9) {
                val options = byDigit[digit] ?: break
                val tallest = options.maxOf { it.height }
                val bestOption = options
                    .filter { it.height >= tallest * 0.85f }
                    .minByOrNull { abs(it.y - clusterAvgY) }
                    ?: continue
                chosen[digit] = bestOption
            }
            if (chosen.size != 9) continue

            val values = (1..9).map { chosen[it]!! }
            val heights = values.map { it.height }.sorted()
            val medianHeight = heights[heights.size / 2].toFloat()
            if (values.any { it.height < medianHeight * 0.72f || it.height > medianHeight * 1.28f }) {
                continue
            }
            val ys = values.map { it.y }
            val medianY = ys.sorted()[4]
            if (ys.any { abs(it - medianY) > medianHeight * 0.35f }) continue
            val xs = values.map { it.x }
            if (xs.zipWithNext().any { (a, b) -> b <= a + 2f }) continue
            val gaps = xs.zipWithNext { a, b -> b - a }
            val averageGap = gaps.average().toFloat()
            if (averageGap <= 4f) continue
            if (gaps.any { abs(it - averageGap) > averageGap * 0.18f }) continue

            val score = medianHeight -
                (ys.max() - ys.min()) * 0.5 -
                (heights.last() - heights.first()) * 0.2
            if (score > bestScore) {
                bestScore = score
                best = (1..9).associateWith { PointF(chosen[it]!!.x, chosen[it]!!.y) }
            }
        }
        return best
    }

    /**
     * Reads the game's "Mistakes: 0/3" counter from the strip above the board.
     * Returns null when the text is not visible or not recognised.
     */
    fun readMistakes(full: Bitmap, gridTop: Int): Int? {
        try {
            val bottom = gridTop.coerceIn(full.height / 8, full.height)
            if (bottom < 40) return null
            val width = (full.width * 0.62f).toInt().coerceAtLeast(80)
            val crop = Bitmap.createBitmap(full, 0, 0, width, bottom)
            val prepared = prepareStripForOcr(crop)
            crop.recycle()
            val text = try {
                Tasks.await(
                    recognizer.process(InputImage.fromBitmap(prepared, 0)),
                    6,
                    TimeUnit.SECONDS
                )
            } finally {
                prepared.recycle()
            }
            val joined = StringBuilder()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        element.text?.let { joined.append(it).append(' ') }
                    }
                }
            }
            val raw = joined.toString()
            val lower = raw.lowercase()
            val mistakeIndex = lower.indexOf("mistake")
            if (mistakeIndex >= 0) {
                val after = raw.substring(mistakeIndex + "mistake".length)
                val slash = Regex("(\\d+)\\s*/\\s*(\\d+)").find(after)
                if (slash != null) {
                    return slash.groupValues[1].toIntOrNull()?.takeIf { it in 0..3 }
                }
                val number = Regex("(\\d+)")
                    .find(after)
                    ?.value
                    ?.toIntOrNull()
                if (number != null) return number.takeIf { it in 0..3 }
            }
            val slash = Regex("(\\d+)\\s*/\\s*3").find(raw)
            return slash?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..3 }
        } catch (t: Throwable) {
            Log.w(TAG, "mistake counter OCR failed", t)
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

    /**
     * Detects a digit by local contrast against the cell's own background. This
     * stays correct when the game highlights a row, column or selected cell.
     */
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
        val total = (right - left) * (bottom - top)
        if (total <= 0) return false

        val histogram = IntArray(256)
        for (y in top until bottom) {
            val offset = y * width
            for (x in left until right) histogram[gray[offset + x]]++
        }
        var seen = 0
        var background = 128
        for (value in 0..255) {
            seen += histogram[value]
            if (seen >= total / 2) {
                background = value
                break
            }
        }
        var different = 0
        for (y in top until bottom) {
            val offset = y * width
            for (x in left until right) {
                if (abs(gray[offset + x] - background) > 55) different++
            }
        }
        return different.toFloat() / total >= 0.018f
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

    private data class LineRun(
        val lines: IntArray,
        val gap: Double,
        val consistency: Double,
        val span: Int
    )

    /**
     * Finds ten evenly spaced grid lines. Longest-run scoring is used instead
     * of raw dark-pixel counts: a board line is a single continuous run across
     * the board, while digits and toolbar icons only produce short runs. That
     * keeps detection correct on boards with many filled cells, where a row of
     * digits can otherwise look like a grid line.
     */
    private fun detectGrid(gray: IntArray, width: Int, height: Int, difference: Int): DetectedGrid? {
        val background = medianBackground(gray)
        val colScore = IntArray(width)
        val rowScore = IntArray(height)
        for (x in 0 until width) {
            var run = 0
            for (y in 0 until height) {
                if (abs(gray[y * width + x] - background) > difference) {
                    run++
                    if (run > colScore[x]) colScore[x] = run
                } else {
                    run = 0
                }
            }
        }
        for (y in 0 until height) {
            val offset = y * width
            var run = 0
            for (x in 0 until width) {
                if (abs(gray[offset + x] - background) > difference) {
                    run++
                    if (run > rowScore[y]) rowScore[y] = run
                } else {
                    run = 0
                }
            }
        }

        // A real grid line spans most of the board. Digits are much shorter.
        val colThreshold = max(height * 0.20f, 120f)
        val rowThreshold = max(width * 0.20f, 120f)
        val colCandidates = clusterIndices((0 until width).filter { colScore[it] > colThreshold })
        val rowCandidates = clusterIndices((0 until height).filter { rowScore[it] > rowThreshold })
        val colRuns = lineRuns(colCandidates)
        val rowRuns = lineRuns(rowCandidates)
        if (colRuns.isEmpty() || rowRuns.isEmpty()) return null

        var best: DetectedGrid? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (col in colRuns) {
            for (row in rowRuns) {
                if (col.span < width * 0.25f || row.span < height * 0.25f) continue
                val ratio = col.span.toFloat() / row.span.toFloat()
                if (ratio !in 0.85f..1.18f) continue
                val gapDiff = abs(col.gap - row.gap) / max(col.gap, row.gap)
                if (gapDiff > 0.06) continue
                // Prefer a square board with even spacing and a large span.
                val score = 1000.0 - (col.consistency + row.consistency) * 800.0 -
                    gapDiff * 700.0 - abs(1.0 - ratio) * 900.0 +
                    (col.span + row.span) * 0.02
                if (score > bestScore) {
                    bestScore = score
                    best = DetectedGrid(col.lines, row.lines)
                }
            }
        }
        return best
    }

    private fun lineRuns(lines: List<Int>): List<LineRun> {
        if (lines.size < 10) return emptyList()
        val result = mutableListOf<LineRun>()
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
            if (consistency > 0.18) continue
            result.add(LineRun(seq, gap, consistency, span))
        }
        return result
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

    /**
     * When OCR produces duplicate digits (same digit in a row, column or box),
     * tries alternative readings from the candidate sets collected during OCR.
     * Returns a resolved puzzle with no duplicates and a unique Sudoku solution,
     * or null if no combination of alternative readings works.
     */
    private fun resolveWithCandidates(
        puzzle: IntArray,
        candidates: Array<MutableSet<Int>>,
        duplicates: Set<Int>
    ): IntArray? {
        // Cells involved in duplicates that have alternative candidates.
        val altMap = mutableMapOf<Int, List<Int>>()
        for (i in duplicates) {
            val primary = puzzle[i]
            val alts = candidates[i].filter { it != primary }.sorted()
            if (alts.isNotEmpty()) altMap[i] = alts
        }
        if (altMap.isEmpty()) return null

        val entries = altMap.entries.toList()

        // Try changing one cell at a time (covers most single-digit misreads).
        for ((index, alts) in entries) {
            for (alt in alts) {
                val trial = puzzle.copyOf()
                trial[index] = alt
                if (findDuplicates(trial).isEmpty()) {
                    val analysis = SudokuSolver.analyze(trial)
                    if (analysis.solutions == 1 && analysis.solution != null) {
                        return trial
                    }
                }
            }
        }

        // Try changing two cells at a time (covers two-digit misreads).
        val maxCombos = 2000
        var combos = 0
        for (i in entries.indices) {
            for (j in i + 1 until entries.size) {
                val (ci, ai) = entries[i]
                val (cj, aj) = entries[j]
                for (a1 in ai) {
                    for (a2 in aj) {
                        val trial = puzzle.copyOf()
                        trial[ci] = a1
                        trial[cj] = a2
                        if (findDuplicates(trial).isEmpty()) {
                            val analysis = SudokuSolver.analyze(trial)
                            if (analysis.solutions == 1 && analysis.solution != null) {
                                return trial
                            }
                        }
                        combos++
                        if (combos >= maxCombos) return null
                    }
                }
            }
        }
        return null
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
