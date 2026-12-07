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
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reads a 9x9 Sudoku board from a full-screen capture.
 *
 * Grid lines are located by [BoardDetector] using local contrast (robust to
 * Sudoku.com row/column/box highlights, dark mode, faint inner lines and missing
 * outer borders). OCR then runs on a board-local, per-cell normalised image with
 * per-line masking, separates pencil notes by glyph geometry, retries only
 * uncertain cells, and uses Sudoku uniqueness to resolve conflicting readings.
 */
class GridReader(context: Context) : Closeable {

    data class Result(
        val puzzle: IntArray?,
        val givens: Int,
        val error: String? = null,
        val snapped: Boolean = false,
        val gridRect: Rect? = null,
        /** Ten vertical and horizontal grid-line positions in full-image pixels. */
        val gridCols: FloatArray? = null,
        val gridRows: FloatArray? = null
    )

    private data class PadCandidate(
        val digit: Int,
        val x: Float,
        val y: Float,
        val height: Int
    )

    private data class Vote(val digit: Int, val weight: Double, val lookalike: Boolean)

    private class CellEvidence {
        val votes = mutableListOf<Vote>()
        var ocrSawText = false
        var ocrNotes = false
        var cellRetried = false
        var bestHeightRatio = 0.0

        fun add(digit: Int, weight: Double, lookalike: Boolean) {
            votes.add(Vote(digit, weight, lookalike))
        }

        fun digitWeights(): Map<Int, Double> {
            val map = HashMap<Int, Double>()
            for (v in votes) {
                map[v.digit] = max(map[v.digit] ?: 0.0, v.weight)
            }
            return map
        }

        fun bestDigit(): Int {
            val weights = digitWeights()
            if (weights.isEmpty()) return 0
            val sorted = weights.entries.sortedByDescending { it.value }
            if (sorted.size >= 2 && sorted[0].value < sorted[1].value * 1.12) return 0
            return sorted[0].key
        }

        fun hasLookalike(): Boolean = votes.any { it.lookalike }
    }

    private class BoardScan(
        val evidence: Array<CellEvidence>
    )

    /** Board-tight crop with per-cell normalised grayscale and adaptive binary images. */
    private class PreparedBoard(
        val originX: Int,
        val originY: Int,
        val normalized: Bitmap,
        val binary: Bitmap
    ) {
        fun recycle() {
            normalized.recycle()
            binary.recycle()
        }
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
        if (safe.width() < 80 || safe.height() < 80) {
            return Result(null, 0, "Capture too small · try Scan again")
        }

        val w = safe.width()
        val h = safe.height()
        val crop = Bitmap.createBitmap(full, safe.left, safe.top, w, h)
        val pixels = IntArray(w * h)
        crop.getPixels(pixels, 0, w, 0, 0, w, h)
        crop.recycle()

        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000
        }

        val detected = BoardDetector.detect(gray, w, h)
            ?: return Result(null, 0, "Board not found · show the whole 9×9 grid")
        if (detected.width < 120.0 || detected.height < 120.0) {
            return Result(null, 0, "Board is too small · zoom in or keep it on screen")
        }

        val gridFull = Rect(
            (detected.left + safe.left).roundToInt(),
            (detected.top + safe.top).roundToInt(),
            (detected.right + safe.left).roundToInt(),
            (detected.bottom + safe.top).roundToInt()
        )
        val colsFull = FloatArray(10) { (detected.cols[it] + safe.left).toFloat() }
        val rowsFull = FloatArray(10) { (detected.rows[it] + safe.top).toFloat() }
        Log.d(
            TAG,
            "grid=$gridFull darkBoard=${detected.darkBoard} hits=${detected.matchedLines} " +
                "conf=${detected.confidence.roundToInt()}"
        )

        val ink = BoardDetector.analyzeCells(pixels, gray, w, h, detected)
        val prepared = prepareBoard(pixels, w, h, detected, ink)
        val puzzle = IntArray(81)
        val notes = BooleanArray(81)
        val evidence = Array(81) { CellEvidence() }
        val retryQueue = LinkedHashSet<Int>()

        try {
            val primary = recognizeBoard(prepared.normalized, prepared.originX, prepared.originY, detected)
            for (i in 0 until 81) mergeScan(evidence[i], primary.evidence[i])
            evaluateCells(puzzle, notes, evidence, ink, retryQueue)

            fun duplicates() = findDuplicates(puzzle)
            var dups = duplicates()
            if (retryQueue.isNotEmpty() || dups.isNotEmpty()) {
                val secondary = recognizeBoard(prepared.binary, prepared.originX, prepared.originY, detected)
                for (i in 0 until 81) mergeScan(evidence[i], secondary.evidence[i])
                evaluateCells(puzzle, notes, evidence, ink, retryQueue)
                dups = duplicates()
            }

            // Isolated per-cell OCR for cells where whole-board OCR left a gap,
            // disagreed with glyph geometry, or produced conflicting candidates.
            val initialRetries = retryQueue.toList().take(18)
            rereadCells(prepared, detected, initialRetries, evidence)
            evaluateCells(puzzle, notes, evidence, ink, retryQueue)
            dups = duplicates()

            val unknownCells = (0 until 81).filter { i ->
                ink[i].hasInk && !notes[i] && puzzle[i] == 0 && isLikelyUnreadClue(ink[i], evidence[i])
            }
            val givens = puzzle.count { it in 1..9 }
            Log.d(
                TAG,
                "before solve: givens=$givens unknown=${unknownCells.size} dups=${dups.size} " +
                    "puzzle=${puzzleString(puzzle)}"
            )

            if (strict) {
                val analysis = if (dups.isEmpty()) {
                    SudokuSolver.analyze(puzzle, timeoutMs = 2_500L)
                } else {
                    null
                }
                if (analysis == null || analysis.solutions != 1) {
                    repairWithSolver(prepared, detected, puzzle, notes, evidence, ink, analysis)
                }
                dups = findDuplicates(puzzle)
                val stillUnknown = (0 until 81).filter { i ->
                    ink[i].hasInk && !notes[i] && puzzle[i] == 0 && isLikelyUnreadClue(ink[i], evidence[i])
                }
                if (stillUnknown.isNotEmpty()) {
                    val label = formatCells(stillUnknown)
                    return Result(
                        null, givens, "Couldn't read ${stillUnknown.size} cell(s) ($label)",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                if (dups.isNotEmpty()) {
                    return Result(
                        null, givens, "Conflicting digits (${formatCells(dups.toList())}) · scan again",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                val finalGivens = puzzle.count { it in 1..9 }
                if (finalGivens < 17) {
                    return Result(
                        null, finalGivens, "Only $finalGivens digits found · keep the board clear",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                val check = SudokuSolver.analyze(puzzle, timeoutMs = 3_000L)
                if (check.solutions == 0) {
                    return Result(
                        null, finalGivens, "No solution · a digit may be wrong or misread",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                if (check.solutions > 1) {
                    return Result(
                        null, finalGivens, "Board looks ambiguous · clear pop-ups and scan again",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                return Result(puzzle, finalGivens, null, true, gridFull, colsFull, rowsFull)
            }

            return Result(puzzle, givens, null, true, gridFull, colsFull, rowsFull)
        } finally {
            prepared.recycle()
        }
    }

    /**
     * Normalises every pixel against its own cell's background so highlighted
     * rows/columns, dark boards and blue/red entries all become dark-on-white.
     */
    private fun prepareBoard(
        pixels: IntArray,
        width: Int,
        height: Int,
        grid: BoardDetector.Grid,
        ink: Array<BoardDetector.CellInk>
    ): PreparedBoard {
        val originX = max(0, floor(grid.left - 3.0).toInt())
        val originY = max(0, floor(grid.top - 3.0).toInt())
        val endX = min(width - 1, ceil(grid.right + 3.0).toInt())
        val endY = min(height - 1, ceil(grid.bottom + 3.0).toInt())
        val cropW = (endX - originX + 1).coerceAtLeast(2)
        val cropH = (endY - originY + 1).coerceAtLeast(2)

        val colOf = IntArray(cropW) { x -> grid.colIndex((originX + x).toDouble()) }
        val rowOf = IntArray(cropH) { y -> grid.rowIndex((originY + y).toDouble()) }
        val polarity = if (grid.darkBoard) 1 else -1
        val bgLum = IntArray(81) { ink[it].background }
        val bgR = IntArray(81) { ink[it].backgroundR }
        val bgG = IntArray(81) { ink[it].backgroundG }
        val bgB = IntArray(81) { ink[it].backgroundB }
        val thresh = DoubleArray(81) { ink[it].inkThreshold }

        val normPixels = IntArray(cropW * cropH)
        val binPixels = IntArray(cropW * cropH)
        for (y in 0 until cropH) {
            val r = rowOf[y]
            val srcBase = (originY + y) * width + originX
            val dstBase = y * cropW
            for (x in 0 until cropW) {
                val c = colOf[x]
                if (r < 0 || c < 0) {
                    normPixels[dstBase + x] = Color.WHITE
                    binPixels[dstBase + x] = Color.WHITE
                    continue
                }
                val cell = r * 9 + c
                val argb = pixels[srcBase + x]
                val pr = (argb shr 16) and 0xFF
                val pg = (argb shr 8) and 0xFF
                val pb = argb and 0xFF
                val lum = (pr * 299 + pg * 587 + pb * 114) / 1000
                val lumDelta = (lum - bgLum[cell]) * polarity
                val colorDelta = max(abs(pr - bgR[cell]), max(abs(pg - bgG[cell]), abs(pb - bgB[cell])))
                val delta = max(
                    lumDelta.toDouble(),
                    if (colorDelta >= 26) colorDelta * 0.80 else 0.0
                )
                val grayOut = if (delta <= 8.0) {
                    255
                } else {
                    (255.0 - (delta - 8.0) * 3.1).roundToInt().coerceIn(0, 255)
                }
                normPixels[dstBase + x] = (0xFF shl 24) or (grayOut shl 16) or (grayOut shl 8) or grayOut
                binPixels[dstBase + x] = if (delta >= thresh[cell]) Color.BLACK else Color.WHITE
            }
        }
        val normalized = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        normalized.setPixels(normPixels, 0, cropW, 0, 0, cropW, cropH)
        val binary = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        binary.setPixels(binPixels, 0, cropW, 0, 0, cropW, cropH)
        return PreparedBoard(originX, originY, normalized, binary)
    }

    /** One ML Kit pass over the board crop with the detected grid lines masked out. */
    private fun recognizeBoard(
        source: Bitmap,
        originX: Int,
        originY: Int,
        grid: BoardDetector.Grid
    ): BoardScan {
        val minCell = min(grid.cellW, grid.cellH)
        val scale = (132.0 / max(24.0, minCell)).coerceIn(1.5, 2.6)
        val scaledW = (source.width * scale).roundToInt().coerceAtLeast(2)
        val scaledH = (source.height * scale).roundToInt().coerceAtLeast(2)
        val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
        val pad = 24
        val board = Bitmap.createBitmap(scaledW + pad * 2, scaledH + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(board)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
        scaled.recycle()

        val eraser = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val halfV = max(2f, (minCell * 0.052 * scale).toFloat())
        val halfH = halfV
        for (k in 0..9) {
            val x = pad + ((grid.cols[k] - originX) * scale).toFloat()
            val y = pad + ((grid.rows[k] - originY) * scale).toFloat()
            canvas.drawRect(x - halfV, 0f, x + halfV, board.height.toFloat(), eraser)
            canvas.drawRect(0f, y - halfH, board.width.toFloat(), y + halfH, eraser)
        }

        val evidence = Array(81) { CellEvidence() }
        val cellReadings = Array(81) { mutableListOf<Pair<Int, Double>>() }
        try {
            val text = Tasks.await(
                recognizer.process(InputImage.fromBitmap(board, 0)),
                6,
                TimeUnit.SECONDS
            )
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val b = element.boundingBox ?: continue
                        val cx = originX + (b.exactCenterX() - pad) / scale
                        val cy = originY + (b.exactCenterY() - pad) / scale
                        val col = grid.colIndex(cx)
                        val row = grid.rowIndex(cy)
                        if (col < 0 || row < 0) continue
                        val cw = grid.cols[col + 1] - grid.cols[col]
                        val ch = grid.rows[row + 1] - grid.rows[row]
                        val wRatio = b.width() / (cw * scale)
                        val hRatio = b.height() / (ch * scale)
                        if (wRatio > 0.92 || hRatio > 0.92) continue

                        val dx = (cx - (grid.cols[col] + grid.cols[col + 1]) / 2.0) / cw
                        val dy = (cy - (grid.rows[row] + grid.rows[row + 1]) / 2.0) / ch
                        if (abs(dx) > 0.40 || abs(dy) > 0.40) continue

                        val index = row * 9 + col
                        val ev = evidence[index]
                        ev.ocrSawText = true
                        ev.bestHeightRatio = max(ev.bestHeightRatio, hRatio)
                        val parsed = parseOcrToken(element.text)
                        if (parsed == null || hRatio < 0.27 || wRatio < 0.045) {
                            if (hRatio < 0.30 || parsed == null) ev.ocrNotes = true
                            continue
                        }
                        val centerBonus = 1.0 - min(1.0, (abs(dx) + abs(dy)) * 2.2)
                        val sizeBonus = when {
                            hRatio in 0.34..0.68 -> 0.35
                            hRatio >= 0.30 -> 0.15
                            else -> -0.15
                        }
                        val weight = 2.0 + centerBonus * 0.6 + sizeBonus -
                            (if (parsed.lookalike) 0.45 else 0.0) -
                            (if (parsed.repeated) 0.25 else 0.0)
                        ev.add(parsed.digit, weight, parsed.lookalike)
                        cellReadings[index].add(parsed.digit to weight)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "board OCR failed", t)
        } finally {
            board.recycle()
        }

        for (i in 0 until 81) {
            val distinct = cellReadings[i].map { it.first }.distinct()
            if (distinct.size > 1) evidence[i].ocrNotes = true
        }
        return BoardScan(evidence)
    }

    private fun mergeScan(target: CellEvidence, incoming: CellEvidence) {
        target.ocrSawText = target.ocrSawText || incoming.ocrSawText
        target.ocrNotes = target.ocrNotes || incoming.ocrNotes
        target.bestHeightRatio = max(target.bestHeightRatio, incoming.bestHeightRatio)
        target.votes.addAll(incoming.votes)
    }

    private fun evaluateCells(
        puzzle: IntArray,
        notes: BooleanArray,
        evidence: Array<CellEvidence>,
        ink: Array<BoardDetector.CellInk>,
        retryQueue: MutableSet<Int>
    ) {
        retryQueue.clear()
        for (i in 0 until 81) {
            val cell = ink[i]
            val ev = evidence[i]
            val weights = ev.digitWeights()
            var best = ev.bestDigit()
            notes[i] = false

            if (!cell.hasInk) {
                // Only trust OCR without detected ink when a clear, tall, centred glyph was seen.
                if (best !in 1..9 || ev.bestHeightRatio < 0.32) {
                    best = 0
                    if (ev.ocrSawText && ev.bestHeightRatio >= 0.28) retryQueue.add(i)
                } else {
                    retryQueue.add(i)
                }
                puzzle[i] = best
                continue
            }

            if (best in 1..9) {
                if (cell.noteOnly && ev.bestHeightRatio < 0.33) {
                    // Small centred note (e.g. a lone '5') read as a digit: verify on its own crop.
                    notes[i] = true
                    puzzle[i] = 0
                    retryQueue.add(i)
                } else {
                    puzzle[i] = best
                    if (weights.size > 1 || cell.noteOnly || ev.hasLookalike()) retryQueue.add(i)
                }
            } else if (weights.isNotEmpty()) {
                // Two passes disagreed: let per-cell OCR break the tie.
                puzzle[i] = 0
                retryQueue.add(i)
            } else if (cell.noteOnly || (ev.ocrNotes && !cell.clueLike)) {
                notes[i] = true
                puzzle[i] = 0
            } else if (cell.clueLike || ev.ocrSawText) {
                puzzle[i] = 0
                retryQueue.add(i)
            } else if (cell.mainHeightRatio < 0.27) {
                notes[i] = true
                puzzle[i] = 0
            } else {
                puzzle[i] = 0
                retryQueue.add(i)
            }
        }
    }

    private fun isLikelyUnreadClue(cell: BoardDetector.CellInk, ev: CellEvidence): Boolean {
        if (!cell.hasInk) return false
        // Scattered speckles/confetti with no OCR digit are not treated as an unread clue.
        if (!ev.ocrSawText && cell.components >= 2 && cell.mainAreaShare < 0.60) return false
        return cell.clueLike || ev.ocrSawText || cell.mainHeightRatio >= 0.30
    }

    private fun rereadCells(
        prepared: PreparedBoard,
        grid: BoardDetector.Grid,
        cells: Collection<Int>,
        evidence: Array<CellEvidence>
    ) {
        for (index in cells) {
            if (index !in 0..80) continue
            val ev = evidence[index]
            if (ev.cellRetried) continue
            ev.cellRetried = true
            val row = index / 9
            val col = index % 9
            val left = grid.cols[col] - prepared.originX
            val right = grid.cols[col + 1] - prepared.originX
            val top = grid.rows[row] - prepared.originY
            val bottom = grid.rows[row + 1] - prepared.originY
            val a = recognizeCell(prepared.normalized, left, top, right, bottom)
            val b = recognizeCell(prepared.binary, left, top, right, bottom)
            if (a.sawText) ev.ocrSawText = true
            if (b.sawText) ev.ocrSawText = true
            if (a.digit in 1..9) {
                ev.add(a.digit, if (a.lookalike) 2.6 else 3.1, a.lookalike)
                ev.bestHeightRatio = max(ev.bestHeightRatio, a.heightRatio)
            }
            if (b.digit in 1..9) {
                ev.add(b.digit, if (b.lookalike) 2.4 else 2.9, b.lookalike)
                ev.bestHeightRatio = max(ev.bestHeightRatio, b.heightRatio)
            }
        }
    }

    private data class CellReading(
        val digit: Int,
        val lookalike: Boolean,
        val sawText: Boolean,
        val heightRatio: Double = 0.0
    )

    private fun recognizeCell(
        source: Bitmap,
        cellLeft: Double,
        cellTop: Double,
        cellRight: Double,
        cellBottom: Double
    ): CellReading {
        val cw = cellRight - cellLeft
        val ch = cellBottom - cellTop
        val left = max(0, floor(cellLeft + cw * 0.07).toInt())
        val top = max(0, floor(cellTop + ch * 0.07).toInt())
        val right = min(source.width, ceil(cellRight - cw * 0.07).toInt())
        val bottom = min(source.height, ceil(cellBottom - ch * 0.07).toInt())
        if (right - left < 6 || bottom - top < 6) return CellReading(-1, false, false)

        val cell = Bitmap.createBitmap(source, left, top, right - left, bottom - top)
        val scaled = Bitmap.createScaledBitmap(cell, 176, 176, true)
        cell.recycle()
        val padded = Bitmap.createBitmap(216, 216, Bitmap.Config.ARGB_8888)
        Canvas(padded).apply {
            drawColor(Color.WHITE)
            drawBitmap(scaled, 20f, 20f, null)
        }
        scaled.recycle()
        return try {
            val text = Tasks.await(
                recognizer.process(InputImage.fromBitmap(padded, 0)),
                4,
                TimeUnit.SECONDS
            )
            var saw = false
            val votes = HashMap<Int, Double>()
            var lookalike = false
            var elements = 0
            var maxHeightRatio = 0.0
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val raw = element.text ?: continue
                        if (raw.any { it.isLetterOrDigit() }) saw = true
                        val b = element.boundingBox
                        // The cropped cell interior (86% of the cell) is scaled to 176px,
                        // so one full cell spans ~204.6px on the 216px padded canvas.
                        // Clues are >= ~57px tall here; mini pencil notes stay below ~49px.
                        val hRatio = if (b != null) b.height() / 204.6 else 0.0
                        if (hRatio < 0.255 || hRatio > 0.90) continue
                        val parsed = parseOcrToken(raw) ?: continue
                        if (parsed.repeated) continue
                        elements++
                        val w = if (parsed.lookalike) 1.0 else 2.0
                        votes[parsed.digit] = (votes[parsed.digit] ?: 0.0) + w
                        lookalike = lookalike || parsed.lookalike
                        maxHeightRatio = max(maxHeightRatio, hRatio)
                    }
                }
            }
            val best = if (elements <= 1) votes.maxByOrNull { it.value }?.key else null
            CellReading(best ?: -1, lookalike, saw, maxHeightRatio)
        } catch (_: Throwable) {
            CellReading(-1, false, false)
        } finally {
            padded.recycle()
        }
    }

    /**
     * Uses Sudoku uniqueness plus OCR votes to repair duplicate or unsolvable
     * readings. Higher-vote alternatives are preferred; blind 1..9 substitutions
     * are allowed only on genuinely uncertain cells and only when exactly one
     * replacement produces a duplicate-free, uniquely solvable board.
     */
    private fun repairWithSolver(
        prepared: PreparedBoard,
        grid: BoardDetector.Grid,
        puzzle: IntArray,
        notes: BooleanArray,
        evidence: Array<CellEvidence>,
        ink: Array<BoardDetector.CellInk>,
        initialAnalysis: SudokuSolver.Analysis?
    ) {
        val dups = findDuplicates(puzzle)
        val suspects = LinkedHashSet<Int>()
        suspects.addAll(dups)
        for (i in 0 until 81) {
            val ev = evidence[i]
            if (puzzle[i] in 1..9 &&
                (ev.digitWeights().size > 1 || ev.hasLookalike() || ink[i].noteOnly)
            ) {
                suspects.add(i)
            }
        }
        // Also retry filled cells with only one weak vote when the board has no solution.
        if (initialAnalysis?.solutions == 0) {
            val weak = (0 until 81)
                .filter { puzzle[it] in 1..9 && it !in suspects && !evidence[it].cellRetried }
                .sortedBy { i -> evidence[i].digitWeights()[puzzle[i]] ?: 0.0 }
                .take(6)
            suspects.addAll(weak)
        }
        val fresh = suspects.filter { !evidence[it].cellRetried }.take(8)
        if (fresh.isNotEmpty()) {
            rereadCells(prepared, grid, fresh, evidence)
            for (i in fresh) {
                val best = evidence[i].bestDigit()
                if (best in 1..9) {
                    puzzle[i] = best
                    notes[i] = false
                }
            }
        }
        val afterRetryDups = findDuplicates(puzzle)
        if (afterRetryDups.isEmpty()) {
            val solved = SudokuSolver.analyze(puzzle, timeoutMs = 1_500L)
            if (solved.solutions == 1) return
        }

        val pool = LinkedHashSet<Int>()
        pool.addAll(afterRetryDups)
        pool.addAll(suspects.filter { puzzle[it] in 1..9 })
        if (pool.isEmpty()) return

        data class Option(val value: Int, val penalty: Double)
        val options = HashMap<Int, List<Option>>()
        for (i in pool) {
            val current = puzzle[i]
            if (current !in 1..9) continue
            val currentWeight = evidence[i].digitWeights()[current] ?: 1.5
            val list = mutableListOf<Option>()
            for ((digit, weight) in evidence[i].digitWeights()) {
                if (digit != current) list.add(Option(digit, max(0.15, currentWeight - weight + 0.2)))
            }
            val uncertain = evidence[i].hasLookalike() || ink[i].noteOnly ||
                evidence[i].digitWeights().size > 1 || currentWeight < 2.8
            if (uncertain && (ink[i].noteOnly || ink[i].components >= 2 || currentWeight < 2.5)) {
                list.add(Option(0, 1.2))
            }
            if (list.isNotEmpty()) options[i] = list.distinctBy { it.value }.sortedBy { it.penalty }
        }

        var bestSingle: Pair<Int, Option>? = null
        var bestPenalty = Double.POSITIVE_INFINITY
        var singleCount = 0
        val entries = options.entries.toList()

        fun uniquelySolvable(trial: IntArray): Boolean {
            if (findDuplicates(trial).isNotEmpty()) return false
            if (trial.count { it in 1..9 } < 17) return false
            return SudokuSolver.analyze(trial, timeoutMs = 350L).solutions == 1
        }

        for ((index, opts) in entries) {
            for (opt in opts) {
                val trial = puzzle.copyOf()
                trial[index] = opt.value
                if (uniquelySolvable(trial)) {
                    singleCount++
                    if (opt.penalty < bestPenalty) {
                        bestPenalty = opt.penalty
                        bestSingle = index to opt
                    }
                }
            }
        }
        if (bestSingle != null) {
            puzzle[bestSingle.first] = bestSingle.second.value
            if (bestSingle.second.value == 0) notes[bestSingle.first] = true
            return
        }

        // Last resort for a single misread clue that no OCR pass got right:
        // test 1..9 only on low-confidence cells, and accept only one unambiguous repair.
        if (initialAnalysis?.solutions == 0 || afterRetryDups.isNotEmpty()) {
            val blindCells = (pool.filter { i ->
                val w = evidence[i].digitWeights()[puzzle[i]] ?: 0.0
                evidence[i].hasLookalike() || evidence[i].digitWeights().size > 1 ||
                    ink[i].noteOnly || w < 3.0
            }).take(6)
            var repairIndex = -1
            var repairValue = -1
            var repairPuzzle: IntArray? = null
            var ambiguous = false
            for (i in blindCells) {
                val original = puzzle[i]
                for (v in 0..9) {
                    if (v == original) continue
                    if (v == 0 && !ink[i].noteOnly && ink[i].clueLike) continue
                    val trial = puzzle.copyOf()
                    trial[i] = v
                    if (!uniquelySolvable(trial)) continue
                    if (repairPuzzle != null && !repairPuzzle.contentEquals(trial)) {
                        ambiguous = true
                        break
                    }
                    repairIndex = i
                    repairValue = v
                    repairPuzzle = trial
                }
                if (ambiguous) break
            }
            if (!ambiguous && repairIndex >= 0 && repairPuzzle != null) {
                System.arraycopy(repairPuzzle, 0, puzzle, 0, 81)
                if (repairValue == 0) notes[repairIndex] = true
                Log.d(TAG, "repaired R${repairIndex / 9 + 1}C${repairIndex % 9 + 1} -> $repairValue")
                return
            }
        }

        // Two-cell candidate combinations, bounded so a bad board stays fast.
        var combos = 0
        val maxCombos = 900
        for (a in entries.indices) {
            val (ci, ai) = entries[a]
            for (b in a + 1 until entries.size) {
                val (cj, aj) = entries[b]
                for (oa in ai) {
                    for (ob in aj) {
                        val trial = puzzle.copyOf()
                        trial[ci] = oa.value
                        trial[cj] = ob.value
                        if (findDuplicates(trial).isEmpty() && uniquelySolvable(trial)) {
                            System.arraycopy(trial, 0, puzzle, 0, 81)
                            return
                        }
                        if (++combos >= maxCombos) return
                    }
                }
            }
        }
    }

    private fun formatCells(indices: List<Int>): String {
        val shown = indices.take(3).joinToString(", ") { "R${it / 9 + 1}C${it % 9 + 1}" }
        return if (indices.size > 3) "$shown…" else shown
    }

    private data class ParsedToken(val digit: Int, val lookalike: Boolean, val repeated: Boolean)

    /**
     * Maps single digits and common ML Kit lookalikes (I/l -> 1, S -> 5, B -> 8).
     * Repeated identical characters (e.g. "11" for a split '1') are kept at lower weight.
     */
    private fun parseOcrToken(raw: String): ParsedToken? {
        val cleaned = raw.filter { it.isLetterOrDigit() || it == '|' || it == '!' }
        if (cleaned.isEmpty() || cleaned.length > 2) return null
        if (cleaned.length == 2) {
            if (cleaned[0].uppercaseChar() != cleaned[1].uppercaseChar()) return null
            val single = parseOcrToken(cleaned[0].toString()) ?: return null
            return ParsedToken(single.digit, single.lookalike, repeated = true)
        }
        val c = cleaned[0]
        if (c in '1'..'9') return ParsedToken(c - '0', lookalike = false, repeated = false)
        val mapped = when (c.uppercaseChar()) {
            'I', 'L', '|', '!' -> 1
            'Z' -> 2
            'S' -> 5
            'G' -> 6
            'T' -> 7
            'B' -> 8
            'Q' -> 9
            else -> return null
        }
        return ParsedToken(mapped, lookalike = true, repeated = false)
    }

    private fun parseSingleDigit(raw: String): Int? {
        val token = parseOcrToken(raw) ?: return null
        return if (token.repeated) null else token.digit
    }

    /**
     * Finds 1..9 number-pad buttons below (or beside) the board using OCR.
     * Coordinates are returned in screenshot pixels.
     */
    fun detectNumberPad(full: Bitmap, grid: Rect): Map<Int, PointF>? {
        try {
            val below = detectPadInRegion(full, 0, (grid.bottom + 2).coerceAtMost(full.height - 10), full.width, full.height)
            if (below != null) return below
            // Landscape / tablet layouts can place the pad to the right of the board.
            if (grid.right < full.width - 120) {
                return detectPadInRegion(
                    full,
                    (grid.right + 2).coerceAtMost(full.width - 10),
                    0,
                    full.width,
                    full.height
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "number pad OCR failed", t)
        }
        return null
    }

    private fun detectPadInRegion(
        full: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Map<Int, PointF>? {
        val w = right - left
        val h = bottom - top
        if (w < 120 || h < 60) return null
        val strip = Bitmap.createBitmap(full, left, top, w, h)
        val prepared = prepareStripForOcr(strip)
        strip.recycle()
        val text = try {
            Tasks.await(
                recognizer.process(InputImage.fromBitmap(prepared, 0)),
                6,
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
                            x = (b.centerX() + left).toFloat(),
                            y = (b.centerY() + top).toFloat(),
                            height = b.height()
                        )
                    )
                }
            }
        }
        return selectPadRow(candidates)
    }

    /**
     * Picks the row of large pad digits, rejecting the smaller "remaining" counts.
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

    /** Reads the game's "Mistakes: 0/3" counter above the board. */
    fun readMistakes(full: Bitmap, gridTop: Int): Int? {
        try {
            val bottom = gridTop.coerceIn(full.height / 8, full.height)
            if (bottom < 40) return null
            val width = (full.width * 0.68f).toInt().coerceAtLeast(80)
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
                val number = Regex("(\\d+)").find(after)?.value?.toIntOrNull()
                if (number != null) return number.takeIf { it in 0..3 }
            }
            val slash = Regex("(\\d+)\\s*/\\s*3").find(raw)
            return slash?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..3 }
        } catch (t: Throwable) {
            Log.w(TAG, "mistake counter OCR failed", t)
        }
        return null
    }

    /** Converts UI strips (pad / header) into high-contrast dark-on-white text for ML Kit. */
    private fun prepareStripForOcr(source: Bitmap): Bitmap {
        val scale = if (source.height < 140) 2 else 1
        val scaled = if (scale > 1) {
            Bitmap.createScaledBitmap(source, source.width * scale, source.height * scale, true)
        } else {
            source
        }
        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== source) scaled.recycle()
        val gray = IntArray(w * h)
        val histogram = IntArray(256)
        var sum = 0L
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            gray[i] = lum
            histogram[lum]++
            sum += lum
        }
        val invert = sum / gray.size < 128
        // Otsu's threshold adapts to light-blue digits on dark buttons and dark digits on white.
        val total = w * h
        var weightedSum = 0L
        for (v in 0..255) weightedSum += v.toLong() * histogram[v]
        var sumB = 0L
        var wB = 0
        var maxVar = -1.0
        var otsu = 150
        for (v in 0..255) {
            wB += histogram[v]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += v.toLong() * histogram[v]
            val mB = sumB.toDouble() / wB
            val mF = (weightedSum - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > maxVar) {
                maxVar = between
                otsu = v
            }
        }
        val out = IntArray(w * h)
        for (i in gray.indices) {
            var v = gray[i]
            if (invert) v = 255 - v
            out[i] = if (v <= otsu) Color.BLACK else Color.WHITE
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
    }

    private fun findDuplicates(puzzle: IntArray): Set<Int> {
        val bad = mutableSetOf<Int>()
        fun check(indices: IntArray) {
            val seen = HashMap<Int, Int>()
            for (index in indices) {
                val digit = puzzle[index]
                if (digit !in 1..9) continue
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

    override fun close() {
        recognizer.close()
    }

    private companion object {
        const val TAG = "SudokuGridReader"
    }
}
