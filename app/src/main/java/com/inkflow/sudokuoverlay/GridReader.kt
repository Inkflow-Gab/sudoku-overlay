package com.inkflow.sudokuoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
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
 * Pipeline (tuned for low latency and low memory churn on Sudoku.com / Easybrain):
 * 1. [BoardDetector] locates all ten grid lines per axis, classifies per-cell ink
 *    (clue vs pencil note vs speckle) and emits aspect-preserving [DigitShape]
 *    descriptors in the same connected-component pass.
 * 2. High-confidence shape matches + same-board glyph twins seed cell votes in
 *    milliseconds. Fill verification ([readLenient]) can finish here with zero
 *    ML Kit calls when every clue cell is confidently read and conflict-free.
 * 3. One size-capped, line-masked whole-board ML Kit pass cross-checks strict
 *    scans and covers cells where shape abstains. A second binary pass and
 *    isolated per-cell crops run only for cells still unresolved or in conflict.
 * 4. Strict scans require >=17 conflict-free clues and a unique solution;
 *    bounded solver-guided repair accepts only unambiguous fixes.
 *
 * If an ML Kit call fails or times out (e.g. after many games in one session),
 * the recognizer is recreated so later scans recover instead of failing again.
 */
class GridReader(@Suppress("UNUSED_PARAMETER") context: Context) : Closeable {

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
        val votes = ArrayList<Vote>(4)
        var ocrSawText = false
        var ocrNotes = false
        var ocrLookalike = false
        var cellRetried = false
        var bestHeightRatio = 0.0
        var shapeDigit = 0
        var shapeStrong = false
        var strongOcrConflict = false

        fun add(digit: Int, weight: Double, lookalike: Boolean) {
            if (digit in 1..9) votes.add(Vote(digit, weight, lookalike))
        }

        fun digitWeights(): Map<Int, Double> {
            val map = HashMap<Int, Double>(4)
            for (v in votes) {
                map[v.digit] = max(map[v.digit] ?: 0.0, v.weight)
            }
            return map
        }

        fun bestDigit(): Int {
            val weights = digitWeights()
            if (weights.isEmpty()) return 0
            var topDigit = 0
            var top = -1.0
            var second = -1.0
            for ((digit, weight) in weights) {
                if (weight > top) {
                    second = top
                    top = weight
                    topDigit = digit
                } else if (weight > second) {
                    second = weight
                }
            }
            if (second > 0.0 && top < second * 1.12) return 0
            return topDigit
        }

        fun hasLookalike(): Boolean = ocrLookalike
    }

    private class BoardScan(
        val evidence: Array<CellEvidence>,
        val completed: Boolean
    )

    /** Board-tight crop with per-cell normalised image; adaptive binary is built only if needed. */
    private class PreparedBoard(
        val originX: Int,
        val originY: Int,
        val normalized: Bitmap,
        private val binaryFactory: () -> Bitmap
    ) {
        private var binaryBitmap: Bitmap? = null

        fun binary(): Bitmap {
            binaryBitmap?.let { if (!it.isRecycled) return it }
            return binaryFactory().also { binaryBitmap = it }
        }

        fun recycle() {
            if (!normalized.isRecycled) normalized.recycle()
            binaryBitmap?.let { if (!it.isRecycled) it.recycle() }
            binaryBitmap = null
        }
    }

    private val recognizerLock = Any()

    @Volatile
    private var recognizer: TextRecognizer = newRecognizer()

    @Volatile
    private var closed = false

    private var lastRecognizerResetMs = 0L
    private var scanOcrFailures = 0

    @Volatile
    private var ocrCircuitOpen = false

    fun read(full: Bitmap, box: Rect): Result = readInternal(full, box, strict = true)

    /**
     * Reads a board for fill verification. Unlike [read], an unreadable cell is
     * returned as 0 instead of rejecting the whole board so Fill can retry it.
     */
    fun readLenient(full: Bitmap, box: Rect): Result = readInternal(full, box, strict = false)

    private fun readInternal(full: Bitmap, box: Rect, strict: Boolean): Result {
        val readStart = SystemClock.elapsedRealtime()
        scanOcrFailures = 0
        ocrCircuitOpen = false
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
        val pixels = IntArray(w * h)
        if (safe.left == 0 && safe.top == 0 && safe.right == full.width && safe.bottom == full.height) {
            full.getPixels(pixels, 0, w, 0, 0, w, h)
        } else {
            val crop = Bitmap.createBitmap(full, safe.left, safe.top, w, h)
            crop.getPixels(pixels, 0, w, 0, 0, w, h)
            crop.recycle()
        }

        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000
        }

        val detectStart = SystemClock.elapsedRealtime()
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

        val glyphs = arrayOfNulls<DigitShape.Glyph>(81)
        val ink = BoardDetector.analyzeCells(pixels, gray, w, h, detected, glyphs)
        val detectMs = SystemClock.elapsedRealtime() - detectStart

        val shapeStart = SystemClock.elapsedRealtime()
        val templates = DigitTemplates.get()
        val evidence = Array(81) { CellEvidence() }
        val matches = arrayOfNulls<DigitShape.Match>(81)
        var strongShapeCells = 0
        for (i in 0 until 81) {
            val cell = ink[i]
            val glyph = glyphs[i]
            if (!cell.hasInk || cell.noteOnly || !cell.clueLike || glyph == null) continue
            if (cell.components >= 2 && cell.mainAreaShare < 0.55) continue
            val match = DigitShape.classify(glyph, templates)
            matches[i] = match
            val ev = evidence[i]
            ev.shapeDigit = match.digit
            when {
                match.strong && cell.mainAreaShare >= 0.55 -> {
                    ev.shapeStrong = true
                    ev.add(match.digit, 3.6, lookalike = false)
                    strongShapeCells++
                }
                match.usable -> ev.add(match.digit, 1.7, lookalike = true)
            }
        }
        // Same-font twins on one board (e.g. two '7's or two '1's) corroborate each other.
        var twinBoosts = 0
        for (i in 0 until 81) {
            val strong = matches[i] ?: continue
            if (!evidence[i].shapeStrong) continue
            for (j in 0 until 81) {
                val ev = evidence[j]
                if (i == j || ev.shapeStrong) continue
                val cell = ink[j]
                if (!cell.hasInk || cell.noteOnly || !cell.clueLike || cell.mainAreaShare < 0.55) continue
                val other = matches[j] ?: continue
                if (other.digit == strong.digit && other.distance <= 0.50 &&
                    DigitShape.areTwins(glyphs[i], glyphs[j])
                ) {
                    ev.shapeStrong = true
                    ev.add(other.digit, 3.3, lookalike = false)
                    twinBoosts++
                }
            }
        }
        val shapeMs = SystemClock.elapsedRealtime() - shapeStart

        val prepared = prepareBoard(pixels, w, h, detected, ink)
        val puzzle = IntArray(81)
        val notes = BooleanArray(81)
        val retryQueue = LinkedHashSet<Int>()
        val ocrStart = SystemClock.elapsedRealtime()
        var ocrPasses = 0
        var cellCrops = 0
        var ocrHealthy = true

        fun unresolvedCells(): List<Int> = (0 until 81).filter { i ->
            ink[i].hasInk && !notes[i] && puzzle[i] == 0 && isLikelyUnreadClue(ink[i], evidence[i])
        }

        try {
            evaluateCells(puzzle, notes, evidence, ink, retryQueue)
            var dups = findDuplicates(puzzle)
            var unknown = unresolvedCells()
            var givens = puzzle.count { it in 1..9 }
            val shapeUnique = dups.isEmpty() && unknown.isEmpty() && givens >= 17 &&
                SudokuSolver.analyze(puzzle, timeoutMs = if (strict) 800L else 400L).solutions == 1

            // Lenient fill verification can skip ML Kit completely when shape is complete.
            val runWholeBoard = strict || !shapeUnique || retryQueue.isNotEmpty() || dups.isNotEmpty()
            if (runWholeBoard) {
                ocrPasses++
                val primary = recognizeBoard(prepared.normalized, prepared.originX, prepared.originY, detected)
                ocrHealthy = primary.completed
                for (i in 0 until 81) mergeScan(evidence[i], primary.evidence[i])
                evaluateCells(puzzle, notes, evidence, ink, retryQueue)
                dups = findDuplicates(puzzle)
                unknown = unresolvedCells()
            }

            if (!ocrCircuitOpen && !shapeUnique && (dups.isNotEmpty() || unknown.size > 4)) {
                ocrPasses++
                val secondary = recognizeBoard(prepared.binary(), prepared.originX, prepared.originY, detected)
                for (i in 0 until 81) mergeScan(evidence[i], secondary.evidence[i])
                evaluateCells(puzzle, notes, evidence, ink, retryQueue)
                dups = findDuplicates(puzzle)
                unknown = unresolvedCells()
            }

            val targets = if (ocrCircuitOpen) {
                emptyList()
            } else {
                LinkedHashSet<Int>().apply {
                    addAll(retryQueue)
                    addAll(dups)
                    if (!shapeUnique) addAll(unknown)
                }.take(10)
            }
            if (targets.isNotEmpty()) {
                cellCrops = rereadCells(prepared, detected, targets, evidence)
                evaluateCells(puzzle, notes, evidence, ink, retryQueue)
                dups = findDuplicates(puzzle)
                unknown = unresolvedCells()
            }
            givens = puzzle.count { it in 1..9 }
            val ocrMs = SystemClock.elapsedRealtime() - ocrStart

            if (strict) {
                val analysis = if (dups.isEmpty()) {
                    SudokuSolver.analyze(puzzle, timeoutMs = 2_000L)
                } else {
                    null
                }
                if (analysis == null || analysis.solutions != 1) {
                    cellCrops += repairWithSolver(prepared, detected, puzzle, notes, evidence, ink, analysis)
                }
                dups = findDuplicates(puzzle)
                val stillUnknown = unresolvedCells()
                val finalGivens = puzzle.count { it in 1..9 }
                val totalMs = SystemClock.elapsedRealtime() - readStart
                Log.d(
                    TAG,
                    "scan strict=$strict total=${totalMs}ms detect=${detectMs}ms shape=${shapeMs}ms " +
                        "ocr=${ocrMs}ms passes=$ocrPasses crops=$cellCrops strong=$strongShapeCells " +
                        "twins=$twinBoosts givens=$finalGivens unknown=${stillUnknown.size} dups=${dups.size} " +
                        "ocrOk=$ocrHealthy hits=${detected.matchedLines}"
                )
                if (stillUnknown.isNotEmpty()) {
                    val label = formatCells(stillUnknown)
                    return Result(
                        null, finalGivens, "Couldn't read ${stillUnknown.size} cell(s) ($label)",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                if (dups.isNotEmpty()) {
                    return Result(
                        null, finalGivens, "Conflicting digits (${formatCells(dups.toList())}) · scan again",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                if (finalGivens < 17) {
                    return Result(
                        null, finalGivens, "Only $finalGivens digits found · keep the board clear",
                        true, gridFull, colsFull, rowsFull
                    )
                }
                val check = SudokuSolver.analyze(puzzle, timeoutMs = 2_500L)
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

            Log.d(
                TAG,
                "scan lenient total=${SystemClock.elapsedRealtime() - readStart}ms detect=${detectMs}ms " +
                    "shape=${shapeMs}ms passes=$ocrPasses crops=$cellCrops strong=$strongShapeCells givens=$givens"
            )
            return Result(puzzle, givens, null, true, gridFull, colsFull, rowsFull)
        } finally {
            prepared.recycle()
        }
    }

    private fun newRecognizer(): TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /**
     * Runs one ML Kit call; recreates a failed/wedged recognizer (rate-limited) for the
     * next call and opens a per-scan circuit after two failures so crop retries never
     * stack timeouts when ML Kit itself is unhealthy.
     */
    private fun awaitOcr(bitmap: Bitmap, timeoutSeconds: Long): Text? {
        if (ocrCircuitOpen) return null
        val client = synchronized(recognizerLock) {
            if (closed) return null else recognizer
        }
        return try {
            val out = Tasks.await(
                client.process(InputImage.fromBitmap(bitmap, 0)), timeoutSeconds, TimeUnit.SECONDS
            )
            scanOcrFailures = 0
            out
        } catch (t: Throwable) {
            scanOcrFailures++
            if (scanOcrFailures >= 2) ocrCircuitOpen = true
            var reset = false
            synchronized(recognizerLock) {
                val now = SystemClock.elapsedRealtime()
                if (!closed && recognizer === client && now - lastRecognizerResetMs > 2_000L) {
                    lastRecognizerResetMs = now
                    recognizer = runCatching { newRecognizer() }.getOrElse { client }
                    if (recognizer !== client) {
                        reset = true
                        runCatching { client.close() }
                    }
                }
            }
            Log.w(TAG, "OCR call failed (reset=$reset circuit=$ocrCircuitOpen): ${t.message}")
            null
        }
    }

    /**
     * Normalises every pixel against its own cell's background so highlighted
     * rows/columns, dark boards and blue/red entries all become dark-on-white.
     * The binary variant is deferred until actually requested.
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

        val deltas = FloatArray(cropW * cropH)
        val normPixels = IntArray(cropW * cropH)
        for (y in 0 until cropH) {
            val r = rowOf[y]
            val srcBase = (originY + y) * width + originX
            val dstBase = y * cropW
            for (x in 0 until cropW) {
                val c = colOf[x]
                if (r < 0 || c < 0) {
                    normPixels[dstBase + x] = Color.WHITE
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
                ).toFloat()
                deltas[dstBase + x] = delta
                val grayOut = if (delta <= 8.0f) {
                    255
                } else {
                    (255.0 - (delta - 8.0) * 3.1).roundToInt().coerceIn(0, 255)
                }
                normPixels[dstBase + x] = (0xFF shl 24) or (grayOut shl 16) or (grayOut shl 8) or grayOut
            }
        }
        val normalized = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        normalized.setPixels(normPixels, 0, cropW, 0, 0, cropW, cropH)

        return PreparedBoard(originX, originY, normalized) {
            val binPixels = IntArray(cropW * cropH)
            for (y in 0 until cropH) {
                val r = rowOf[y]
                val dstBase = y * cropW
                for (x in 0 until cropW) {
                    val c = colOf[x]
                    binPixels[dstBase + x] = if (r >= 0 && c >= 0 && deltas[dstBase + x] >= thresh[r * 9 + c]) {
                        Color.BLACK
                    } else {
                        Color.WHITE
                    }
                }
            }
            Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888).also {
                it.setPixels(binPixels, 0, cropW, 0, 0, cropW, cropH)
            }
        }
    }

    /**
     * One ML Kit pass over the board crop with grid lines masked out. Kept near
     * native capture scale (~96px per cell, max 1500px) because Easybrain digits
     * are already ~35-60px tall; large upscales only add latency and GC pressure.
     */
    private fun recognizeBoard(
        source: Bitmap,
        originX: Int,
        originY: Int,
        grid: BoardDetector.Grid
    ): BoardScan {
        if (ocrCircuitOpen || closed) return BoardScan(Array(81) { CellEvidence() }, completed = false)
        val minCell = min(grid.cellW, grid.cellH)
        var scale = (96.0 / max(24.0, minCell)).coerceIn(0.85, 1.60)
        val maxDim = max(source.width, source.height)
        if (maxDim * scale > 1500.0) scale = 1500.0 / maxDim
        val scaledW = (source.width * scale).roundToInt().coerceAtLeast(2)
        val scaledH = (source.height * scale).roundToInt().coerceAtLeast(2)
        val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
        val pad = 24
        val board = Bitmap.createBitmap(scaledW + pad * 2, scaledH + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(board)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
        if (scaled !== source && !scaled.isRecycled) scaled.recycle()

        val eraser = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val halfV = max(2f, (minCell * 0.052 * scale).toFloat())
        for (k in 0..9) {
            val x = pad + ((grid.cols[k] - originX) * scale).toFloat()
            val y = pad + ((grid.rows[k] - originY) * scale).toFloat()
            canvas.drawRect(x - halfV, 0f, x + halfV, board.height.toFloat(), eraser)
            canvas.drawRect(0f, y - halfV, board.width.toFloat(), y + halfV, eraser)
        }

        val evidence = Array(81) { CellEvidence() }
        val digitMasks = IntArray(81)
        var completed = false
        try {
            val text = awaitOcr(board, timeoutSeconds = 3L)
            completed = text != null
            if (text != null) {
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
                            digitMasks[index] = digitMasks[index] or (1 shl parsed.digit)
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
                            if (parsed.lookalike) ev.ocrLookalike = true
                        }
                    }
                }
            }
        } finally {
            board.recycle()
        }

        for (i in 0 until 81) {
            if (Integer.bitCount(digitMasks[i]) > 1) evidence[i].ocrNotes = true
        }
        return BoardScan(evidence, completed)
    }

    private fun mergeScan(target: CellEvidence, incoming: CellEvidence) {
        target.ocrSawText = target.ocrSawText || incoming.ocrSawText
        target.ocrNotes = target.ocrNotes || incoming.ocrNotes
        target.ocrLookalike = target.ocrLookalike || incoming.ocrLookalike
        target.bestHeightRatio = max(target.bestHeightRatio, incoming.bestHeightRatio)
        for (vote in incoming.votes) {
            target.votes.add(vote)
            if (target.shapeStrong && vote.digit != target.shapeDigit &&
                !vote.lookalike && vote.weight >= 2.45
            ) {
                target.strongOcrConflict = true
            }
        }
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
                if (best !in 1..9 || ev.bestHeightRatio < 0.32) {
                    best = 0
                    if (ev.ocrSawText && ev.bestHeightRatio >= 0.28) retryQueue.add(i)
                } else {
                    retryQueue.add(i)
                }
                puzzle[i] = best
                continue
            }

            if (ev.shapeStrong && ev.shapeDigit in 1..9) {
                if (best == ev.shapeDigit || (!ev.strongOcrConflict && weights[ev.shapeDigit] != null)) {
                    puzzle[i] = ev.shapeDigit
                    if (ev.strongOcrConflict && !ev.cellRetried) retryQueue.add(i)
                } else {
                    puzzle[i] = best
                    if (!ev.cellRetried) retryQueue.add(i)
                }
                continue
            }

            if (best in 1..9) {
                if (cell.noteOnly && ev.bestHeightRatio < 0.33) {
                    notes[i] = true
                    puzzle[i] = 0
                    retryQueue.add(i)
                } else {
                    puzzle[i] = best
                    val shapeBacked = ev.shapeDigit == best && weights.size <= 2 && !ev.hasLookalike()
                    if (!shapeBacked && (weights.size > 1 || cell.noteOnly || ev.hasLookalike())) {
                        retryQueue.add(i)
                    }
                }
            } else if (weights.isNotEmpty()) {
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
        if (!cell.hasInk || ev.shapeStrong) return false
        if (!ev.ocrSawText && cell.components >= 2 && cell.mainAreaShare < 0.60) return false
        return cell.clueLike || ev.ocrSawText || cell.mainHeightRatio >= 0.30
    }

    /** Returns the number of ML Kit crop calls made (1 when normalised settles it, 2 otherwise). */
    private fun rereadCells(
        prepared: PreparedBoard,
        grid: BoardDetector.Grid,
        cells: Collection<Int>,
        evidence: Array<CellEvidence>
    ): Int {
        var calls = 0
        for (index in cells) {
            if (ocrCircuitOpen) break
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
            calls++
            if (a.sawText) ev.ocrSawText = true
            val needBinary = !ocrCircuitOpen && (
                a.digit !in 1..9 || a.lookalike ||
                    (ev.shapeDigit in 1..9 && a.digit != ev.shapeDigit)
                )
            val b = if (needBinary) {
                calls++
                recognizeCell(prepared.binary(), left, top, right, bottom)
            } else {
                CellReading(-1, false, false)
            }
            if (b.sawText) ev.ocrSawText = true
            if (a.lookalike || b.lookalike) ev.ocrLookalike = true

            if (a.digit in 1..9 && a.digit == b.digit && !a.lookalike && !b.lookalike) {
                // Two independent isolated crops agree: strong enough to settle an OCR/shape tie.
                ev.add(a.digit, 3.9, lookalike = false)
                ev.bestHeightRatio = max(ev.bestHeightRatio, max(a.heightRatio, b.heightRatio))
                if (ev.shapeStrong && a.digit != ev.shapeDigit) {
                    ev.shapeStrong = false
                    ev.strongOcrConflict = false
                }
            } else {
                if (a.digit in 1..9) {
                    ev.add(a.digit, if (a.lookalike) 2.6 else 3.1, a.lookalike)
                    ev.bestHeightRatio = max(ev.bestHeightRatio, a.heightRatio)
                    if (a.digit == ev.shapeDigit) ev.strongOcrConflict = false
                }
                if (b.digit in 1..9) {
                    ev.add(b.digit, if (b.lookalike) 2.4 else 2.9, b.lookalike)
                    ev.bestHeightRatio = max(ev.bestHeightRatio, b.heightRatio)
                    if (b.digit == ev.shapeDigit) ev.strongOcrConflict = false
                }
            }
        }
        return calls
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
        if (ocrCircuitOpen || closed) return CellReading(-1, false, false)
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
            val text = awaitOcr(padded, timeoutSeconds = 2L)
                ?: return CellReading(-1, false, false)
            var saw = false
            val votes = HashMap<Int, Double>(4)
            var lookalike = false
            var elements = 0
            var maxHeightRatio = 0.0
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val raw = element.text ?: continue
                        if (raw.any { it.isLetterOrDigit() }) saw = true
                        val b = element.boundingBox
                        // Cell interior (86% of a cell) spans 176px -> full cell ~204.6px.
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
        } finally {
            padded.recycle()
        }
    }

    /**
     * Uses Sudoku uniqueness plus OCR/shape votes to repair duplicate or
     * unsolvable readings. Confident shape cells are not blindly swapped unless
     * they participate in an explicit duplicate.
     */
    private fun repairWithSolver(
        prepared: PreparedBoard,
        grid: BoardDetector.Grid,
        puzzle: IntArray,
        notes: BooleanArray,
        evidence: Array<CellEvidence>,
        ink: Array<BoardDetector.CellInk>,
        initialAnalysis: SudokuSolver.Analysis?
    ): Int {
        var extraCalls = 0
        val dups = findDuplicates(puzzle)
        val suspects = LinkedHashSet<Int>()
        suspects.addAll(dups)
        for (i in 0 until 81) {
            val ev = evidence[i]
            if (puzzle[i] in 1..9 && !ev.shapeStrong &&
                (ev.digitWeights().size > 1 || ev.hasLookalike() || ink[i].noteOnly)
            ) {
                suspects.add(i)
            }
        }
        if (initialAnalysis?.solutions == 0) {
            val weak = (0 until 81)
                .filter { puzzle[it] in 1..9 && it !in suspects && !evidence[it].cellRetried && !evidence[it].shapeStrong }
                .sortedBy { i -> evidence[i].digitWeights()[puzzle[i]] ?: 0.0 }
                .take(5)
            suspects.addAll(weak)
        }
        val fresh = suspects.filter { !evidence[it].cellRetried }.take(6)
        if (fresh.isNotEmpty()) {
            extraCalls += rereadCells(prepared, grid, fresh, evidence)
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
            val solved = SudokuSolver.analyze(puzzle, timeoutMs = 1_200L)
            if (solved.solutions == 1) return extraCalls
        }

        val pool = LinkedHashSet<Int>()
        pool.addAll(afterRetryDups)
        pool.addAll(suspects.filter { puzzle[it] in 1..9 })
        if (pool.isEmpty()) return extraCalls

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
            val uncertain = !evidence[i].shapeStrong && (
                evidence[i].hasLookalike() || ink[i].noteOnly ||
                    evidence[i].digitWeights().size > 1 || currentWeight < 2.8
                )
            if (uncertain && (ink[i].noteOnly || ink[i].components >= 2 || currentWeight < 2.5)) {
                list.add(Option(0, 1.2))
            }
            if (list.isNotEmpty()) options[i] = list.distinctBy { it.value }.sortedBy { it.penalty }
        }

        var bestSingle: Pair<Int, Option>? = null
        var bestPenalty = Double.POSITIVE_INFINITY
        val entries = options.entries.toList()

        fun uniquelySolvable(trial: IntArray): Boolean {
            if (findDuplicates(trial).isNotEmpty()) return false
            if (trial.count { it in 1..9 } < 17) return false
            return SudokuSolver.analyze(trial, timeoutMs = 300L).solutions == 1
        }

        var bestSingleConfident = false
        for ((index, opts) in entries) {
            for (opt in opts) {
                val trial = puzzle.copyOf()
                trial[index] = opt.value
                if (uniquelySolvable(trial)) {
                    if (opt.penalty < bestPenalty) {
                        bestPenalty = opt.penalty
                        bestSingle = index to opt
                        bestSingleConfident = !evidence[index].shapeStrong || index in afterRetryDups
                    }
                }
            }
        }
        if (bestSingle != null && bestSingleConfident) {
            puzzle[bestSingle.first] = bestSingle.second.value
            if (bestSingle.second.value == 0) notes[bestSingle.first] = true
            return extraCalls
        }

        if (initialAnalysis?.solutions == 0 || afterRetryDups.isNotEmpty()) {
            val blindCells = (pool.filter { i ->
                if (evidence[i].shapeStrong && i !in afterRetryDups) return@filter false
                val w = evidence[i].digitWeights()[puzzle[i]] ?: 0.0
                evidence[i].hasLookalike() || evidence[i].digitWeights().size > 1 ||
                    ink[i].noteOnly || w < 3.0 || i in afterRetryDups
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
                return extraCalls
            }
        }

        var combos = 0
        val maxCombos = 500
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
                            return extraCalls
                        }
                        if (++combos >= maxCombos) return extraCalls
                    }
                }
            }
        }
        return extraCalls
    }

    private fun formatCells(indices: List<Int>): String {
        val shown = indices.take(3).joinToString(", ") { "R${it / 9 + 1}C${it % 9 + 1}" }
        return if (indices.size > 3) "$shown…" else shown
    }

    private data class ParsedToken(val digit: Int, val lookalike: Boolean, val repeated: Boolean)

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

    /** Finds 1..9 number-pad buttons below (or beside) the board using OCR, in screenshot pixels. */
    fun detectNumberPad(full: Bitmap, grid: Rect): Map<Int, PointF>? {
        scanOcrFailures = 0
        ocrCircuitOpen = false
        try {
            val below = detectPadInRegion(
                full, 0, (grid.bottom + 2).coerceAtMost(full.height - 10), full.width, full.height
            )
            if (below != null || ocrCircuitOpen) return below
            if (grid.right < full.width - 120) {
                return detectPadInRegion(
                    full, (grid.right + 2).coerceAtMost(full.width - 10), 0, full.width, full.height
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
        if (ocrCircuitOpen || closed) return null
        val w = right - left
        val h = bottom - top
        if (w < 120 || h < 60) return null
        val strip = Bitmap.createBitmap(full, left, top, w, h)
        val prepared = prepareStripForOcr(strip)
        strip.recycle()
        val text = try {
            awaitOcr(prepared, timeoutSeconds = 3L)
        } finally {
            prepared.recycle()
        } ?: return null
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
            if (values.any { it.height < medianHeight * 0.72f || it.height > medianHeight * 1.28f }) continue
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
        scanOcrFailures = 0
        ocrCircuitOpen = false
        if (closed) return null
        try {
            val bottom = gridTop.coerceIn(full.height / 8, full.height)
            if (bottom < 40) return null
            val width = (full.width * 0.68f).toInt().coerceAtLeast(80)
            val crop = Bitmap.createBitmap(full, 0, 0, width, bottom)
            val prepared = prepareStripForOcr(crop)
            crop.recycle()
            val text = try {
                awaitOcr(prepared, timeoutSeconds = 2L)
            } finally {
                prepared.recycle()
            } ?: return null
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
                val slash = MISTAKE_SLASH.find(after)
                if (slash != null) {
                    return slash.groupValues[1].toIntOrNull()?.takeIf { it in 0..3 }
                }
                val number = FIRST_NUMBER.find(after)?.value?.toIntOrNull()
                if (number != null) return number.takeIf { it in 0..3 }
            }
            val slash = MISTAKE_OF_THREE.find(raw)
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
        val bad = LinkedHashSet<Int>()
        fun check(indices: IntArray) {
            val seen = HashMap<Int, Int>(9)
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

    override fun close() {
        synchronized(recognizerLock) {
            if (closed) return
            closed = true
            runCatching { recognizer.close() }
        }
    }

    private companion object {
        const val TAG = "SudokuGridReader"
        val MISTAKE_SLASH = Regex("(\\d+)\\s*/\\s*(\\d+)")
        val FIRST_NUMBER = Regex("(\\d+)")
        val MISTAKE_OF_THREE = Regex("(\\d+)\\s*/\\s*3")
    }
}
