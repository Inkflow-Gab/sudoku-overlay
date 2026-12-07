package com.inkflow.sudokuoverlay

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin Sudoku board detector (no Android dependencies, JVM-testable).
 *
 * Grid lines are found as local ridges: pixels darker or lighter than *both*
 * nearby flanks inside the same highlighted row/column/box, smoothed along the
 * line direction so faint borders survive compression noise. Candidate peaks are
 * fitted as a 10-line comb (an extra highlight edge or a missing outer border
 * does not break a contiguous window) and verified along the board's own span.
 */
object BoardDetector {

    data class Grid(
        /** Ten vertical line centres in crop pixels, ascending. */
        val cols: DoubleArray,
        /** Ten horizontal line centres in crop pixels, ascending. */
        val rows: DoubleArray,
        val darkBoard: Boolean,
        val boardBackground: Int,
        val confidence: Double,
        val matchedLines: Int
    ) {
        val left: Double get() = cols[0]
        val top: Double get() = rows[0]
        val right: Double get() = cols[9]
        val bottom: Double get() = rows[9]
        val width: Double get() = right - left
        val height: Double get() = bottom - top
        val cellW: Double get() = width / 9.0
        val cellH: Double get() = height / 9.0

        fun colIndex(x: Double): Int {
            if (x < cols[0] || x >= cols[9]) return -1
            for (i in 0..8) if (x < cols[i + 1]) return i
            return 8
        }

        fun rowIndex(y: Double): Int {
            if (y < rows[0] || y >= rows[9]) return -1
            for (i in 0..8) if (y < rows[i + 1]) return i
            return 8
        }
    }

    /** Geometric ink summary for one cell, used to separate clues from pencil notes. */
    data class CellInk(
        val hasInk: Boolean,
        val noteOnly: Boolean,
        val clueLike: Boolean,
        val inkRatio: Double,
        val mainHeightRatio: Double,
        val mainWidthRatio: Double,
        val mainAreaShare: Double,
        val centerOffset: Double,
        val components: Int,
        val background: Int,
        val backgroundR: Int,
        val backgroundG: Int,
        val backgroundB: Int,
        val inkThreshold: Double
    )

    private data class Peak(val pos: Double, val weight: Double)

    private class AxisScan(val size: Int, flankSmall: Int, flankLarge: Int, thresholdSum: Int) {
        val run = IntArray(size)
        val count = IntArray(size)
        val strongCount = IntArray(size)
        val dSmall = flankSmall
        val dLarge = flankLarge
        val tSum = thresholdSum
        val strongSum = thresholdSum * 2
    }

    private class Comb(
        var lines: DoubleArray,
        var step: Double,
        var hits: Int,
        var majorHits: Int,
        var score: Double,
        val supports: DoubleArray = DoubleArray(10),
        val strengths: DoubleArray = DoubleArray(10)
    ) {
        val span: Double get() = step * 9.0
    }

    private const val SMOOTH_RADIUS = 2 // 5 taps along the line direction
    private const val SMOOTH_TAPS = SMOOTH_RADIUS * 2 + 1
    private const val MAX_PEAKS = 32
    private const val ANCHOR_PEAKS = 22
    private const val TOP_COMBS = 14
    private const val MAX_COMBS_PER_STEP = 6

    fun detect(gray: IntArray, width: Int, height: Int): Grid? {
        if (width < 80 || height < 80 || gray.size < width * height) return null
        val minDim = min(width, height)
        val dSmall = max(2, (minDim / 540.0).roundToInt())
        val dLarge = max(dSmall + 2, (minDim / 180.0).roundToInt())
        val minSpan = max(130.0, minDim * 0.21)

        val noise = estimateNoise(gray, width, height)
        val primaryT = max(4 * SMOOTH_TAPS, ceil(noise * 8.4).toInt())
        val fallbackT = max(3 * SMOOTH_TAPS, ceil(noise * 6.2).toInt())

        detectAtThreshold(gray, width, height, dSmall, dLarge, minSpan, primaryT)?.let { return it }
        if (fallbackT < primaryT) {
            return detectAtThreshold(gray, width, height, dSmall, dLarge, minSpan, fallbackT)
        }
        return null
    }

    private fun detectAtThreshold(
        gray: IntArray,
        width: Int,
        height: Int,
        dSmall: Int,
        dLarge: Int,
        minSpan: Double,
        thresholdSum: Int
    ): Grid? {
        val minDim = min(width, height)
        val colScan = AxisScan(width, dSmall, dLarge, thresholdSum)
        val rowScan = AxisScan(height, dSmall, dLarge, thresholdSum)
        scanAxes(gray, width, height, colScan, rowScan)

        val colPeaks = extractPeaks(colScan, minDim, minSpan)
        val rowPeaks = extractPeaks(rowScan, minDim, minSpan)
        if (colPeaks.size < 5 || rowPeaks.size < 5) return null

        val colCombs = fitCombs(colPeaks, width, minSpan)
        val rowCombs = fitCombs(rowPeaks, height, minSpan)
        if (colCombs.isEmpty() || rowCombs.isEmpty()) return null

        data class PairCand(val x: Comb, val y: Comb, val rank: Double)
        val pairs = mutableListOf<PairCand>()
        for (xc in colCombs) {
            for (yc in rowCombs) {
                val stepRatio = xc.step / yc.step
                if (stepRatio !in 0.88..1.14) continue
                val rank = xc.score + yc.score - abs(1.0 - stepRatio) * 60.0 +
                    min(xc.step * 9.0 / minDim, 1.0) * 8.0
                pairs.add(PairCand(xc, yc, rank))
            }
        }
        pairs.sortByDescending { it.rank }

        var best: Grid? = null
        var bestScore = Double.NEGATIVE_INFINITY
        var checked = 0
        for (pair in pairs) {
            if (checked >= 18 && best != null) break
            if (best != null && pair.rank + 45.0 < bestScore) break
            checked++
            val candidate = verifyPair(
                gray, width, height, pair.x.copy(), pair.y.copy(), colScan, rowScan
            ) ?: continue
            if (candidate.first > bestScore) {
                bestScore = candidate.first
                best = candidate.second
                val g = candidate.second
                val square = abs(g.cellW - g.cellH) / max(g.cellW, g.cellH) < 0.02
                if (g.matchedLines == 20 && g.confidence > 375.0 && square && checked >= 2) {
                    break
                }
            }
        }
        return best
    }

    private fun Comb.copy(): Comb =
        Comb(lines.copyOf(), step, hits, majorHits, score, supports.copyOf(), strengths.copyOf())

    /** Robust per-pixel luminance noise estimate from median horizontal second differences. */
    private fun estimateNoise(gray: IntArray, width: Int, height: Int): Double {
        if (width < 8 || height < 8) return 1.0
        val stepX = max(3, width / 180)
        val stepY = max(3, height / 180)
        val cap = 4096
        val samples = IntArray(cap)
        var n = 0
        var y = 2
        while (y < height - 2 && n < cap) {
            val base = y * width
            var x = 2 + ((y / stepY) % 3)
            while (x < width - 2 && n < cap) {
                samples[n++] = abs(gray[base + x - 1] - 2 * gray[base + x] + gray[base + x + 1])
                x += stepX
            }
            y += stepY
        }
        if (n < 16) return 1.0
        val median = quickSelect(samples, n, n / 2)
        return median / 1.65
    }

    private fun scanAxes(
        gray: IntArray,
        width: Int,
        height: Int,
        colScan: AxisScan,
        rowScan: AxisScan
    ) {
        val cd1 = colScan.dSmall
        val cd2 = colScan.dLarge
        val rd1 = rowScan.dSmall
        val rd2 = rowScan.dLarge
        val ct = colScan.tSum
        val cs = colScan.strongSum
        val rt = rowScan.tSum
        val rs = rowScan.strongSum
        val gapTol = 2

        // Vertically smoothed column sums (5 rows) for vertical-line ridges.
        val colSum = IntArray(width)
        for (dy in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
            val rowBase = dy.coerceIn(0, height - 1) * width
            for (x in 0 until width) colSum[x] += gray[rowBase + x]
        }
        val colCur = IntArray(width)
        val colGap = IntArray(width)

        // Horizontally smoothed rows in a ring buffer for horizontal-line ridges.
        val slots = rd2 * 2 + 1
        val hRing = Array(slots) { IntArray(width) }
        val computedRow = IntArray(slots) { -1 }
        fun smoothRow(y: Int): IntArray {
            val clamped = y.coerceIn(0, height - 1)
            val slot = clamped % slots
            val out = hRing[slot]
            if (computedRow[slot] == clamped) return out
            val base = clamped * width
            var sum = 0
            for (dx in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
                sum += gray[base + dx.coerceIn(0, width - 1)]
            }
            out[0] = sum
            for (x in 1 until width) {
                val addX = min(width - 1, x + SMOOTH_RADIUS)
                val subX = max(0, x - SMOOTH_RADIUS - 1)
                sum += gray[base + addX] - gray[base + subX]
                out[x] = sum
            }
            computedRow[slot] = clamped
            return out
        }
        for (y in 0..rd2) smoothRow(y)

        for (y in 0 until height) {
            if (y > 0) {
                val addBase = min(height - 1, y + SMOOTH_RADIUS) * width
                val subBase = max(0, y - SMOOTH_RADIUS - 1) * width
                for (x in 0 until width) {
                    colSum[x] += gray[addBase + x] - gray[subBase + x]
                }
            }

            val yMargin = min(y, height - 1 - y)
            val hasHorizontal = yMargin >= 1
            if (y + rd2 < height) smoothRow(y + rd2)
            val hda = min(rd1, yMargin)
            val hdb = min(rd2, yMargin)
            val rowCenter = if (hasHorizontal) smoothRow(y) else null
            val rowUp1 = if (hasHorizontal) smoothRow(y - hda) else null
            val rowDown1 = if (hasHorizontal) smoothRow(y + hda) else null
            val rowUp2 = if (hasHorizontal && hdb > hda) smoothRow(y - hdb) else null
            val rowDown2 = if (hasHorizontal && hdb > hda) smoothRow(y + hdb) else null

            var rowCur = 0
            var rowGap = 0
            for (x in 1 until width - 1) {
                val xMargin = min(x, width - 1 - x)
                val vda = min(cd1, xMargin)
                val vdb = min(cd2, xMargin)
                val centerV = colSum[x]
                val sv = if (xMargin >= cd2) {
                    val sva = ridge(centerV, colSum[x - vda], colSum[x + vda])
                    if (vdb > vda) max(sva, ridge(centerV, colSum[x - vdb], colSum[x + vdb])) else sva
                } else {
                    // Border clipped by the screen edge: only the inward flank exists.
                    val leftSide = x < cd2
                    val inwardV = if (leftSide) colSum[x + cd2] else colSum[x - cd2]
                    val darkV = inwardV - centerV
                    val lightV = centerV - inwardV
                    var clippedV = 0
                    if (darkV >= ct && darkV >= lightV) {
                        var clear = true
                        if (leftSide) for (i in 0 until x) if (colSum[i] > centerV + ct / 2) { clear = false; break }
                        else for (i in x + 1 until width) if (colSum[i] > centerV + ct / 2) { clear = false; break }
                        if (clear) clippedV = darkV * 3 / 4
                    } else if (lightV >= ct) {
                        var clear = true
                        if (leftSide) for (i in 0 until x) if (colSum[i] < centerV - ct / 2) { clear = false; break }
                        else for (i in x + 1 until width) if (colSum[i] < centerV - ct / 2) { clear = false; break }
                        if (clear) clippedV = lightV * 3 / 4
                    }
                    clippedV
                }
                if (sv >= ct) {
                    colCur[x]++
                    colGap[x] = 0
                    colScan.count[x]++
                    if (sv >= cs) colScan.strongCount[x]++
                    if (colCur[x] > colScan.run[x]) colScan.run[x] = colCur[x]
                } else if (colCur[x] > 0 && colGap[x] < gapTol) {
                    colGap[x]++
                    colCur[x]++
                    if (colCur[x] > colScan.run[x]) colScan.run[x] = colCur[x]
                } else {
                    colCur[x] = 0
                    colGap[x] = 0
                }

                if (rowCenter != null) {
                    val centerH = rowCenter[x]
                    val sh = if (yMargin >= rd2) {
                        val sha = ridge(centerH, rowUp1!![x], rowDown1!![x])
                        if (rowUp2 != null) max(sha, ridge(centerH, rowUp2[x], rowDown2!![x])) else sha
                    } else {
                        val topSide = y < rd2
                        val inwardH = if (topSide) smoothRow(y + rd2)[x] else smoothRow(y - rd2)[x]
                        val darkH = inwardH - centerH
                        val lightH = centerH - inwardH
                        var clippedH = 0
                        if (darkH >= rt && darkH >= lightH) {
                            var clear = true
                            if (topSide) for (i in 0 until y) if (smoothRow(i)[x] > centerH + rt / 2) { clear = false; break }
                            else for (i in y + 1 until height) if (smoothRow(i)[x] > centerH + rt / 2) { clear = false; break }
                            if (clear) clippedH = darkH * 3 / 4
                        } else if (lightH >= rt) {
                            var clear = true
                            if (topSide) for (i in 0 until y) if (smoothRow(i)[x] < centerH - rt / 2) { clear = false; break }
                            else for (i in y + 1 until height) if (smoothRow(i)[x] < centerH - rt / 2) { clear = false; break }
                            if (clear) clippedH = lightH * 3 / 4
                        }
                        clippedH
                    }
                    if (sh >= rt) {
                        rowCur++
                        rowGap = 0
                        rowScan.count[y]++
                        if (sh >= rs) rowScan.strongCount[y]++
                        if (rowCur > rowScan.run[y]) rowScan.run[y] = rowCur
                    } else if (rowCur > 0 && rowGap < gapTol) {
                        rowGap++
                        rowCur++
                        if (rowCur > rowScan.run[y]) rowScan.run[y] = rowCur
                    } else {
                        rowCur = 0
                        rowGap = 0
                    }
                }
            }
        }
    }

    private fun ridge(center: Int, a: Int, b: Int): Int {
        val lo = if (a < b) a else b
        val hi = if (a > b) a else b
        return when {
            center <= lo -> lo - center
            center >= hi -> center - hi
            else -> 0
        }
    }

    private fun extractPeaks(scan: AxisScan, minDim: Int, minSpan: Double): List<Peak> {
        // A grid line spans most of the board (several cells), whereas digit strokes
        // and selection cursors are shorter than one cell. Keeping discovery above
        // half the minimum board span prevents harmonic combs on centred digits.
        val minRun = max(40.0, min(minSpan * 0.52, minDim * 0.16))
        val minCount = max(60.0, min(minSpan * 0.62, minDim * 0.20))
        val weights = DoubleArray(scan.size)
        for (i in 0 until scan.size) {
            val run = scan.run[i].toDouble()
            val count = scan.count[i].toDouble()
            if (run < minRun && count < minCount) continue
            val continuous = if (run >= minRun) run else count * 0.65
            val distributed = min(count, run * 1.35) * 0.45
            val strong = min(scan.strongCount[i].toDouble(), max(run, count)) * 0.20
            weights[i] = continuous + distributed + strong
        }

        val radius = max(3, scan.dLarge - 1)
        val peaks = mutableListOf<Peak>()
        var i = 0
        while (i < scan.size) {
            if (weights[i] <= 0.0) {
                i++
                continue
            }
            var end = i
            var weightedPos = 0.0
            var weightSum = 0.0
            var j = i
            while (j < scan.size) {
                if (weights[j] > 0.0) {
                    if (j - end > radius && weightSum > 0.0) break
                    end = j
                    val w = weights[j] * weights[j]
                    weightedPos += j * w
                    weightSum += w
                }
                j++
            }
            if (weightSum > 0.0) {
                var maxWeight = 0.0
                for (k in i..end) maxWeight = max(maxWeight, weights[k])
                peaks.add(Peak(weightedPos / weightSum, maxWeight))
            }
            i = j
        }
        if (peaks.size <= MAX_PEAKS) return peaks
        return peaks.sortedByDescending { it.weight }.take(MAX_PEAKS).sortedBy { it.pos }
    }

    private class CombScratch {
        val pos = DoubleArray(10)
        val weight = DoubleArray(10)
        val matched = BooleanArray(10)
    }

    private fun fitCombs(peaks: List<Peak>, axisSize: Int, minSpan: Double): List<Comb> {
        val anchors = peaks.sortedByDescending { it.weight }.take(ANCHOR_PEAKS)
        val best = mutableListOf<Comb>()
        val seen = HashSet<Long>()
        val scratch = CombScratch()
        for (ai in 0 until anchors.size) {
            for (bi in ai + 1 until anchors.size) {
                val a = anchors[ai]
                val b = anchors[bi]
                val distance = abs(b.pos - a.pos)
                if (distance < minSpan * 0.32) continue
                for (m in intArrayOf(9, 8, 7, 6, 3)) {
                    val step = distance / m
                    val span = step * 9.0
                    if (span < minSpan || step < 15.0) continue
                    for (k0 in 0..(9 - m)) {
                        val start = a.pos - k0 * step
                        val end = start + span
                        if (start < -step * 0.10 || end > axisSize - 1 + step * 0.10) continue
                        if (m < 9 && min(a.weight, b.weight) < span * 0.38) continue
                        val key = ((start / max(1.5, step * 0.04)).roundToInt().toLong() shl 32) or
                            ((step / 0.15).roundToInt().toLong() and 0xFFFFFFFFL)
                        if (!seen.add(key)) continue
                        evaluateComb(peaks, start, step, axisSize, scratch)?.let { comb ->
                            insertComb(best, comb)
                        }
                    }
                }
            }
        }
        return best
    }

    private fun evaluateComb(
        peaks: List<Peak>,
        start: Double,
        step: Double,
        axisSize: Int,
        scratch: CombScratch
    ): Comb? {
        val span = step * 9.0
        val tol = max(2.0, step * 0.075)
        val matchedPos = scratch.pos
        val matchedWeight = scratch.weight
        val matched = scratch.matched
        java.util.Arrays.fill(matched, false)
        var hits = 0
        var majorHits = 0
        var supportSum = 0.0
        var peakIndex = 0
        for (k in 0..9) {
            val expected = start + k * step
            while (peakIndex < peaks.size && peaks[peakIndex].pos < expected - tol) peakIndex++
            var pIndex = peakIndex
            var bestScore = Double.NEGATIVE_INFINITY
            var found = false
            while (pIndex < peaks.size) {
                val p = peaks[pIndex]
                val delta = p.pos - expected
                if (delta > tol) break
                val s = min(p.weight / span, 1.3) * 10.0 - abs(delta) / tol
                if (s > bestScore) {
                    bestScore = s
                    matchedPos[k] = p.pos
                    matchedWeight[k] = p.weight
                    found = true
                }
                pIndex++
            }
            if (found) {
                matched[k] = true
                hits++
                if (k % 3 == 0) majorHits++
                supportSum += min(matchedWeight[k] / span, 1.25)
            }
        }
        val outerHits = (if (matched[0]) 1 else 0) + (if (matched[9]) 1 else 0)
        val requiredMajors = min(3, 2 + outerHits)
        if (hits < 7 && !(hits >= 4 && majorHits >= requiredMajors && majorHits >= 2)) return null

        var sw = 0.0
        var sk = 0.0
        var sy = 0.0
        var skk = 0.0
        var sky = 0.0
        for (k in 0..9) {
            if (!matched[k]) continue
            val w = max(1.0, matchedWeight[k] / span)
            sw += w
            sk += w * k
            sy += w * matchedPos[k]
            skk += w * k * k
            sky += w * k * matchedPos[k]
        }
        val denom = sw * skk - sk * sk
        val fitStep = if (abs(denom) > 1e-6) (sw * sky - sk * sy) / denom else step
        val fitStart = (sy - fitStep * sk) / sw
        if (fitStep < 15.0 || fitStart + fitStep * 9.0 > axisSize + fitStep * 0.1) return null

        var sqError = 0.0
        val lines = DoubleArray(10)
        for (k in 0..9) {
            val fitted = fitStart + k * fitStep
            if (matched[k]) {
                val err = (matchedPos[k] - fitted) / fitStep
                sqError += err * err
                lines[k] = matchedPos[k]
            } else {
                lines[k] = fitted
            }
        }
        val rms = sqrt(sqError / hits)
        if (rms > 0.075) return null

        val score = hits * 8.0 + supportSum * 9.0 - rms * 40.0 +
            (if (matched[0]) 1.5 else 0.0) +
            (if (matched[9]) 1.5 else 0.0) +
            majorHits * 0.6
        return Comb(lines, fitStep, hits, majorHits, score)
    }

    private fun insertComb(list: MutableList<Comb>, comb: Comb) {
        for (existing in list) {
            if (abs(existing.lines[0] - comb.lines[0]) < comb.step * 0.12 &&
                abs(existing.step - comb.step) < comb.step * 0.02
            ) {
                if (comb.score > existing.score) {
                    existing.lines = comb.lines
                    existing.step = comb.step
                    existing.hits = comb.hits
                    existing.majorHits = comb.majorHits
                    existing.score = comb.score
                }
                return
            }
        }
        val sameStep = list.count {
            abs(it.step - comb.step) < comb.step * 0.03 &&
                it.lines[0] < comb.lines[9] && comb.lines[0] < it.lines[9]
        }
        if (sameStep >= MAX_COMBS_PER_STEP) {
            val weakestSame = list.withIndex()
                .filter { (_, it) ->
                    abs(it.step - comb.step) < comb.step * 0.03 &&
                        it.lines[0] < comb.lines[9] && comb.lines[0] < it.lines[9]
                }
                .minByOrNull { (_, it) -> it.score } ?: return
            if (weakestSame.value.score >= comb.score) return
            list.removeAt(weakestSame.index)
        }
        list.add(comb)
        list.sortByDescending { it.score }
        if (list.size > TOP_COMBS) list.removeAt(list.lastIndex)
    }

    private fun verifyPair(
        gray: IntArray,
        width: Int,
        height: Int,
        xc: Comb,
        yc: Comb,
        colScan: AxisScan,
        rowScan: AxisScan
    ): Pair<Double, Grid>? {
        refineLines(gray, width, height, xc, yc.lines[0], yc.lines[9], true, colScan)
        refineLines(gray, width, height, yc, xc.lines[0], xc.lines[9], false, rowScan)

        val stepRatio = xc.step / yc.step
        if (stepRatio !in 0.88..1.14) return null
        // Re-verify X against refined Y span so a partial line outside the board cannot win.
        refineLines(gray, width, height, xc, yc.lines[0], yc.lines[9], true, colScan)
        // Sudoku cells are square: when one axis anchors all outer/inner lines,
        // use its sub-pixel cell pitch to stabilise a faint/noisy perpendicular axis.
        harmonizeSteps(xc, yc, width, height)

        val hitsX = countSegmentHits(xc)
        val hitsY = countSegmentHits(yc)
        val majorX = majorSegmentHits(xc)
        val majorY = majorSegmentHits(yc)
        val reqMajorX = min(3, 2 + outerSegmentHits(xc))
        val reqMajorY = min(3, 2 + outerSegmentHits(yc))
        val fullEnough = hitsX >= 7 && hitsY >= 7
        val anchorOnly = hitsX >= 4 && hitsY >= 4 &&
            majorX >= reqMajorX && majorY >= reqMajorY && majorX >= 2 && majorY >= 2 &&
            hitsX + hitsY >= 10
        if (!fullEnough && !anchorOnly) return null
        if (!regularSpacing(xc.lines) || !regularSpacing(yc.lines)) return null
        val refinedRatio = xc.step / yc.step
        if (refinedRatio !in (if (fullEnough) 0.88 else 0.94)..(if (fullEnough) 1.14 else 1.06)) {
            return null
        }

        val interior = inspectInterior(gray, width, height, xc.lines, yc.lines)
        if (interior.plausibleCells < 62) return null
        val minCentered = if (fullEnough && hitsX + hitsY >= 18) 3 else max(5, interior.digitLikeCells / 3)
        if (interior.centeredInkCells < minCentered) return null

        val supportX = xc.supports.sum()
        val supportY = yc.supports.sum()
        val majorStrengthX = meanStrength(xc.strengths, true)
        val minorStrengthX = meanStrength(xc.strengths, false)
        val majorStrengthY = meanStrength(yc.strengths, true)
        val minorStrengthY = meanStrength(yc.strengths, false)
        var majorBonus = 0.0
        if (minorStrengthX > 0 && majorStrengthX >= minorStrengthX * 1.10) majorBonus += 2.5
        if (minorStrengthY > 0 && majorStrengthY >= minorStrengthY * 1.10) majorBonus += 2.5
        if (majorStrengthX >= 6.0) majorBonus += 1.0
        if (majorStrengthY >= 6.0) majorBonus += 1.0

        val minDim = min(width, height).toDouble()
        val spanBonus = min((xc.step * 9.0) / minDim, 1.05) * 14.0
        val digitBonus = min(interior.digitLikeCells, 30) * 0.35
        val clutterPenalty = (81 - interior.plausibleCells) * 0.9
        val aspectPenalty = abs(1.0 - refinedRatio) * 70.0
        val continuationPenalty =
            openEdgeContinuation(gray, width, height, xc, yc, rowScan, crossVertical = false) +
                openEdgeContinuation(gray, width, height, yc, xc, colScan, crossVertical = true)

        if (interior.digitLikeCells < 4 && majorBonus < 3.0 && xc.step * 9.0 < minDim * 0.45) {
            return null
        }

        val score = (hitsX + hitsY) * 5.5 + (supportX + supportY) * 13.0 +
            spanBonus + digitBonus + majorBonus - clutterPenalty - aspectPenalty - continuationPenalty
        if (score < 72.0) return null

        val grid = Grid(
            cols = xc.lines.copyOf(),
            rows = yc.lines.copyOf(),
            darkBoard = interior.background < 128,
            boardBackground = interior.background,
            confidence = score,
            matchedLines = hitsX + hitsY
        )
        return score to grid
    }

    private fun refineLines(
        gray: IntArray,
        width: Int,
        height: Int,
        comb: Comb,
        crossStart: Double,
        crossEnd: Double,
        vertical: Boolean,
        scan: AxisScan
    ) {
        val axisSize = if (vertical) width else height
        val crossSize = if (vertical) height else width
        val from = max(SMOOTH_RADIUS + 1, ceil(crossStart + comb.step * 0.06).toInt())
        val to = min(crossSize - SMOOTH_RADIUS - 2, floor(crossEnd - comb.step * 0.06).toInt())
        if (to - from < 20) return
        val sampleCount = 200
        val stride = max(1, (to - from) / sampleCount)
        val samples = (to - from) / stride + 1
        val tol = max(2.0, comb.step * 0.075)
        val d1 = scan.dSmall
        val d2 = scan.dLarge
        val tSum = scan.tSum

        val newLines = comb.lines.copyOf()
        val accepted = BooleanArray(10)
        for (k in 0..9) {
            val expected = comb.lines[k]
            val lo = max(1, floor(expected - tol).toInt())
            val hi = min(axisSize - 2, ceil(expected + tol).toInt())
            if (hi < lo) continue
            val windowSize = hi - lo + 1
            val supportAt = IntArray(windowSize)
            val strengthAt = DoubleArray(windowSize)
            val candidates: IntArray = if (windowSize <= 9) {
                IntArray(windowSize) { lo + it }
            } else {
                // Wide search windows only need the strongest discovery columns and their neighbours.
                val top = (lo..hi).sortedByDescending { x -> scan.run[x] * 2 + scan.count[x] }.take(4)
                top.flatMap { x -> listOf(max(lo, x - 1), x, min(hi, x + 1)) }.distinct().sorted().toIntArray()
            }
            var bestSupport = 0
            var bestStrength = 0.0
            for (x in candidates) {
                var hits = 0
                var strengthSum = 0.0
                var y = from
                while (y <= to) {
                    val s = smoothedRidgeSum(gray, width, height, x, y, d1, d2, tSum, vertical)
                    if (s >= tSum) {
                        hits++
                        strengthSum += min(s.toDouble() / SMOOTH_TAPS, 48.0)
                    }
                    y += stride
                }
                supportAt[x - lo] = hits
                strengthAt[x - lo] = strengthSum / samples
                if (hits > bestSupport || (hits == bestSupport && strengthAt[x - lo] > bestStrength)) {
                    bestSupport = hits
                    bestStrength = strengthAt[x - lo]
                }
            }
            val frac = bestSupport.toDouble() / samples
            comb.supports[k] = frac
            comb.strengths[k] = if (bestSupport > 0) bestStrength else 0.0
            val minFrac = if (scan.tSum <= 4 * SMOOTH_TAPS) 0.45 else 0.55
            val ok = frac >= minFrac || (frac >= minFrac - 0.15 && bestStrength >= 7.0)
            if (!ok) continue
            accepted[k] = true

            var wSum = 0.0
            var xSum = 0.0
            for (x in candidates) {
                val f = supportAt[x - lo].toDouble() / samples
                if (f < max(0.30, frac - 0.20)) continue
                val w = f * f * max(2.0, strengthAt[x - lo])
                wSum += w
                xSum += x * w
            }
            val refined = if (wSum > 0.0) xSum / wSum else expected
            if (abs(refined - expected) <= tol + 0.5) {
                newLines[k] = refined.coerceIn(0.0, (axisSize - 1).toDouble())
            } else {
                accepted[k] = false
            }
        }

        // Robust weighted least-squares fit: one noisy/selected edge must not drag
        // the fitted spacing or pull a line several pixels off the true grid.
        val weights = DoubleArray(10) { k ->
            if (accepted[k]) comb.supports[k] * max(1.0, comb.strengths[k] / 6.0) else 0.0
        }
        var acceptedCount = weights.count { it > 0.0 }
        repeat(2) { pass ->
            var sw = 0.0
            var sk = 0.0
            var sy = 0.0
            var skk = 0.0
            var sky = 0.0
            for (k in 0..9) {
                val w = weights[k]
                if (w <= 0.0) continue
                sw += w
                sk += w * k
                sy += w * newLines[k]
                skk += w * k * k
                sky += w * k * newLines[k]
            }
            if (sw <= 0.0) return@repeat
            val denom = sw * skk - sk * sk
            val fitStep = if (abs(denom) > 1e-6) (sw * sky - sk * sy) / denom else comb.step
            val fitStart = (sy - fitStep * sk) / sw
            if (fitStep < 14.0 || abs(fitStep - comb.step) > comb.step * 0.06) return@repeat
            comb.step = fitStep

            if (pass == 0 && acceptedCount >= 5) {
                var worstK = -1
                var worstErr = max(2.2, fitStep * 0.038)
                for (k in 0..9) {
                    if (weights[k] <= 0.0) continue
                    val err = abs(newLines[k] - (fitStart + k * fitStep))
                    if (err > worstErr) {
                        worstErr = err
                        worstK = k
                    }
                }
                if (worstK >= 0) {
                    weights[worstK] = 0.0
                    accepted[worstK] = false
                    acceptedCount--
                    comb.supports[worstK] *= 0.5
                    return@repeat // continue to second fit without the outlier
                }
            }

            val maxPull = max(2.0, fitStep * 0.032)
            for (k in 0..9) {
                val fitted = (fitStart + k * fitStep).coerceIn(0.0, (axisSize - 1).toDouble())
                if (!accepted[k] || abs(newLines[k] - fitted) > maxPull) {
                    if (accepted[k]) comb.supports[k] *= 0.8
                    newLines[k] = fitted
                }
            }
        }
        comb.lines = newLines
    }

    /**
     * When an outer border is missing/invisible, a shifted comb can treat the first
     * inner line as the board edge. Real inner grid lines stop at the true board
     * edge, so if perpendicular lines keep going past an "open" edge by most of a
     * cell, this candidate is truncated by one cell on that side.
     */
    private fun openEdgeContinuation(
        gray: IntArray,
        width: Int,
        height: Int,
        comb: Comb,
        cross: Comb,
        crossScan: AxisScan,
        crossVertical: Boolean
    ): Double {
        val alongSize = if (crossVertical) height else width
        val perpSize = if (crossVertical) width else height
        var penalty = 0.0
        for (side in intArrayOf(0, 9)) {
            val edge = comb.lines[side]
            val dir = if (side == 0) -1.0 else 1.0
            val a = edge + dir * comb.step * 0.18
            val b = edge + dir * comb.step * 0.82
            val from = ceil(min(a, b)).toInt()
            val to = floor(max(a, b)).toInt()
            if (from < SMOOTH_RADIUS + 2 || to > alongSize - SMOOTH_RADIUS - 3 || to - from < 6) continue

            var tested = 0
            var continued = 0
            for (k in 1..8) {
                if (cross.supports[k] < 0.45) continue
                val centerLine = cross.lines[k].roundToInt()
                if (centerLine < 2 || centerLine > perpSize - 3) continue
                tested++
                var hits = 0
                var samples = 0
                val stride = max(1, (to - from) / 10)
                var p = from
                while (p <= to) {
                    samples++
                    var supported = false
                    for (delta in -1..1) {
                        val lc = centerLine + delta
                        if (lc < 1 || lc >= perpSize - 1) continue
                        val s = smoothedRidgeSum(
                            gray, width, height, lc, p,
                            crossScan.dSmall, crossScan.dLarge, crossScan.tSum, crossVertical
                        )
                        if (s >= crossScan.tSum) {
                            supported = true
                            break
                        }
                    }
                    if (supported) hits++
                    p += stride
                }
                if (samples > 0 && hits.toDouble() / samples >= 0.55) continued++
            }
            if (tested >= 4 && continued >= 4) {
                penalty += continued * 12.0
            }
        }
        return penalty
    }

    /** 5-tap smoothed ridge sum evaluated on demand during segment verification. */
    private fun smoothedRidgeSum(
        gray: IntArray,
        width: Int,
        height: Int,
        lineCoord: Int,
        alongCoord: Int,
        d1: Int,
        d2: Int,
        tSum: Int,
        vertical: Boolean
    ): Int {
        val axisSize = if (vertical) width else height
        val margin = min(lineCoord, axisSize - 1 - lineCoord)
        if (margin < 1) return 0
        if (margin < d2) {
            return clippedSmoothedRidge(gray, width, height, lineCoord, alongCoord, d2, tSum, vertical)
        }
        val da = min(d1, margin)
        val db = min(d2, margin)
        var c = 0
        var a1 = 0
        var b1 = 0
        var a2 = 0
        var b2 = 0
        if (vertical) {
            val x = lineCoord
            for (dy in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
                val base = (alongCoord + dy) * width + x
                c += gray[base]
                a1 += gray[base - da]
                b1 += gray[base + da]
                if (db > da) {
                    a2 += gray[base - db]
                    b2 += gray[base + db]
                }
            }
        } else {
            val y = lineCoord
            val baseRow = y * width + alongCoord
            val up1 = baseRow - da * width
            val down1 = baseRow + da * width
            val up2 = baseRow - db * width
            val down2 = baseRow + db * width
            for (dx in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
                c += gray[baseRow + dx]
                a1 += gray[up1 + dx]
                b1 += gray[down1 + dx]
                if (db > da) {
                    a2 += gray[up2 + dx]
                    b2 += gray[down2 + dx]
                }
            }
        }
        val first = ridge(c, a1, b1)
        return if (db > da) max(first, ridge(c, a2, b2)) else first
    }

    /** One-sided smoothed ridge for a thick outer border clipped by the screen edge. */
    private fun clippedSmoothedRidge(
        gray: IntArray,
        width: Int,
        height: Int,
        lineCoord: Int,
        alongCoord: Int,
        d2: Int,
        tSum: Int,
        vertical: Boolean
    ): Int {
        val axisSize = if (vertical) width else height
        val lowSide = lineCoord < d2
        val inwardCoord = if (lowSide) lineCoord + d2 else lineCoord - d2
        var c = 0
        var inward = 0
        for (t in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
            if (vertical) {
                val base = (alongCoord + t) * width
                c += gray[base + lineCoord]
                inward += gray[base + inwardCoord]
            } else {
                val base = lineCoord * width + alongCoord + t
                c += gray[base]
                inward += gray[inwardCoord * width + alongCoord + t]
            }
        }
        val dark = inward - c
        val light = c - inward
        val wantDark = dark >= tSum && dark >= light
        val wantLight = !wantDark && light >= tSum
        if (!wantDark && !wantLight) return 0
        val limit = if (wantDark) c + tSum / 2 else c - tSum / 2
        val outRange = if (lowSide) 0 until lineCoord else (lineCoord + 1) until axisSize
        for (outCoord in outRange) {
            var outSum = 0
            for (t in -SMOOTH_RADIUS..SMOOTH_RADIUS) {
                outSum += if (vertical) {
                    gray[(alongCoord + t) * width + outCoord]
                } else {
                    gray[outCoord * width + alongCoord + t]
                }
            }
            if (wantDark && outSum > limit) return 0
            if (wantLight && outSum < limit) return 0
        }
        return (if (wantDark) dark else light) * 3 / 4
    }

    private fun countSegmentHits(comb: Comb): Int {
        var hits = 0
        for (k in 0..9) {
            if (comb.supports[k] >= 0.45 || (comb.supports[k] >= 0.30 && comb.strengths[k] >= 7.0)) {
                hits++
            }
        }
        return hits
    }

    private fun majorSegmentHits(comb: Comb): Int {
        var hits = 0
        for (k in intArrayOf(0, 3, 6, 9)) {
            if (comb.supports[k] >= 0.45 && comb.strengths[k] >= 5.0) hits++
        }
        return hits
    }

    private fun maxRelativeDeviation(comb: Comb): Double {
        val step = (comb.lines[9] - comb.lines[0]) / 9.0
        if (step <= 0.0) return 1.0
        var worst = 0.0
        for (k in 0..9) {
            if (comb.supports[k] < 0.45) continue
            worst = max(worst, abs(comb.lines[k] - (comb.lines[0] + k * step)) / step)
        }
        return worst
    }

    private fun harmonizeSteps(xc: Comb, yc: Comb, width: Int, height: Int) {
        val xOuter = outerSegmentHits(xc)
        val yOuter = outerSegmentHits(yc)
        val xHits = countSegmentHits(xc)
        val yHits = countSegmentHits(yc)
        val xDev = maxRelativeDeviation(xc)
        val yDev = maxRelativeDeviation(yc)
        val xPitch = (xc.lines[9] - xc.lines[0]) / 9.0
        val yPitch = (yc.lines[9] - yc.lines[0]) / 9.0
        val strongX = xOuter == 2 && xHits >= 8 && xDev <= 0.025
        val strongY = yOuter == 2 && yHits >= 8 && yDev <= 0.025
        when {
            strongX && (!strongY || xDev < yDev * 0.5) -> constrainStep(yc, xPitch, height)
            strongY && (!strongX || yDev < xDev * 0.5) -> constrainStep(xc, yPitch, width)
        }
    }

    private fun constrainStep(comb: Comb, targetStep: Double, axisSize: Int) {
        if (abs(comb.step - targetStep) > targetStep * 0.05) return
        var sw = 0.0
        var sy = 0.0
        for (k in 0..9) {
            if (comb.supports[k] < 0.55) continue
            val currentFit = comb.lines[0] + k * comb.step
            if (abs(comb.lines[k] - currentFit) > targetStep * 0.05) continue
            val w = comb.supports[k] * max(1.0, comb.strengths[k] / 6.0)
            sw += w
            sy += (comb.lines[k] - k * targetStep) * w
        }
        if (sw <= 0.0) return
        val origin = sy / sw
        if (origin < -targetStep * 0.08 || origin + 9.0 * targetStep > axisSize - 1 + targetStep * 0.08) return
        for (k in 0..9) {
            val expected = (origin + k * targetStep).coerceIn(0.0, (axisSize - 1).toDouble())
            val close = abs(comb.lines[k] - expected) <= max(2.0, targetStep * 0.032)
            if (comb.supports[k] < 0.55 || !close) {
                if (comb.supports[k] >= 0.40 && !close) comb.supports[k] *= 0.5
                comb.lines[k] = expected
            }
        }
        comb.step = targetStep
    }

    private fun outerSegmentHits(comb: Comb): Int {
        var hits = 0
        for (k in intArrayOf(0, 9)) {
            if (comb.supports[k] >= 0.45 && comb.strengths[k] >= 5.0) hits++
        }
        return hits
    }

    private fun meanStrength(strengths: DoubleArray, major: Boolean): Double {
        var sum = 0.0
        var count = 0
        for (k in 0..9) {
            if ((k % 3 == 0) == major && strengths[k] > 0.0) {
                sum += strengths[k]
                count++
            }
        }
        return if (count > 0) sum / count else 0.0
    }

    private fun regularSpacing(lines: DoubleArray): Boolean {
        val mean = (lines[9] - lines[0]) / 9.0
        if (mean < 14.0) return false
        for (k in 0..8) {
            val gap = lines[k + 1] - lines[k]
            if (gap < mean * 0.78 || gap > mean * 1.22) return false
        }
        return true
    }

    private class InteriorStats(
        val plausibleCells: Int,
        val digitLikeCells: Int,
        val centeredInkCells: Int,
        val background: Int
    )

    private fun inspectInterior(
        gray: IntArray,
        width: Int,
        height: Int,
        cols: DoubleArray,
        rows: DoubleArray
    ): InteriorStats {
        val cellMedians = IntArray(81)
        var plausible = 0
        var digitLike = 0
        var centered = 0
        val samples = IntArray(121)
        val sampleX = IntArray(121)
        val sampleY = IntArray(121)
        for (r in 0..8) {
            for (c in 0..8) {
                val cw = cols[c + 1] - cols[c]
                val ch = rows[r + 1] - rows[r]
                val x0 = max(0, ceil(cols[c] + cw * 0.20).toInt())
                val x1 = min(width - 1, floor(cols[c + 1] - cw * 0.20).toInt())
                val y0 = max(0, ceil(rows[r] + ch * 0.20).toInt())
                val y1 = min(height - 1, floor(rows[r + 1] - ch * 0.20).toInt())
                if (x1 <= x0 || y1 <= y0) continue
                val sx = max(1, (x1 - x0) / 10)
                val sy = max(1, (y1 - y0) / 10)
                var n = 0
                var y = y0
                while (y <= y1 && n < samples.size) {
                    var x = x0
                    val base = y * width
                    while (x <= x1 && n < samples.size) {
                        samples[n] = gray[base + x]
                        sampleX[n] = x
                        sampleY[n] = y
                        n++
                        x += sx
                    }
                    y += sy
                }
                if (n < 9) continue
                val median = quickSelect(samples.copyOf(n), n, (n * 0.55).toInt())
                cellMedians[r * 9 + c] = median
                var ink = 0
                var rough = 0
                var quietPairs = 0
                var inkX = 0.0
                var inkY = 0.0
                for (i in 0 until n) {
                    if (abs(samples[i] - median) > 32) {
                        ink++
                        inkX += sampleX[i]
                        inkY += sampleY[i]
                    }
                    if (i + 1 < n && abs(samples[i] - median) <= 20 && abs(samples[i + 1] - median) <= 20) {
                        quietPairs++
                        if (abs(samples[i + 1] - samples[i]) > 20) rough++
                    }
                }
                val inkFrac = ink.toDouble() / n
                val roughFrac = if (quietPairs > 0) rough.toDouble() / quietPairs else 0.0
                if (inkFrac <= 0.45 && roughFrac <= 0.25) plausible++
                if (inkFrac in 0.025..0.38 && roughFrac <= 0.20) {
                    digitLike++
                    val cx = inkX / ink
                    val cy = inkY / ink
                    val cellCx = (cols[c] + cols[c + 1]) / 2.0
                    val cellCy = (rows[r] + rows[r + 1]) / 2.0
                    val offset = hypot((cx - cellCx) / cw, (cy - cellCy) / ch)
                    if (offset <= 0.24) centered++
                }
            }
        }
        val bg = quickSelect(cellMedians, cellMedians.size, cellMedians.size / 2)
        return InteriorStats(plausible, digitLike, centered, bg)
    }

    /**
     * Analyses all 81 cell interiors against each cell's own background colour.
     * Works for dark/light boards, highlighted cells and coloured (blue/red) entries.
     */
    fun analyzeCells(
        pixels: IntArray,
        gray: IntArray,
        width: Int,
        height: Int,
        grid: Grid,
        glyphs: Array<DigitShape.Glyph?>? = null
    ): Array<CellInk> {
        glyphs?.fill(null)
        return Array(81) { index ->
            analyzeCell(pixels, gray, width, height, grid, index / 9, index % 9, glyphs)
        }
    }

    private class Component(
        var id: Int = 0,
        var area: Int = 0,
        var ownArea: Int = 0,
        var minX: Int = Int.MAX_VALUE,
        var maxX: Int = -1,
        var minY: Int = Int.MAX_VALUE,
        var maxY: Int = -1,
        var sumX: Double = 0.0,
        var sumY: Double = 0.0,
        var merged: Boolean = false
    ) {
        val cx: Double get() = sumX / max(1, area)
        val cy: Double get() = sumY / max(1, area)
    }

    fun analyzeCell(
        pixels: IntArray?,
        gray: IntArray,
        width: Int,
        height: Int,
        grid: Grid,
        row: Int,
        col: Int,
        glyphs: Array<DigitShape.Glyph?>? = null
    ): CellInk {
        val glyphIndex = row * 9 + col
        if (glyphs != null && glyphIndex in glyphs.indices) glyphs[glyphIndex] = null
        val left = grid.cols[col]
        val right = grid.cols[col + 1]
        val top = grid.rows[row]
        val bottom = grid.rows[row + 1]
        val cw = right - left
        val ch = bottom - top
        val x0 = max(0, ceil(left + cw * 0.11).toInt())
        val x1 = min(width - 1, floor(right - cw * 0.11).toInt())
        val y0 = max(0, ceil(top + ch * 0.11).toInt())
        val y1 = min(height - 1, floor(bottom - ch * 0.11).toInt())
        val boxW = x1 - x0 + 1
        val boxH = y1 - y0 + 1
        if (boxW < 6 || boxH < 6) {
            return CellInk(
                false, false, false, 0.0, 0.0, 0.0, 0.0, 0.0, 0,
                grid.boardBackground, grid.boardBackground, grid.boardBackground,
                grid.boardBackground, 22.0
            )
        }

        val count = boxW * boxH
        val lum = IntArray(count)
        val histogram = IntArray(256)
        var hasColor = false
        for (y in y0..y1) {
            val base = y * width
            for (x in x0..x1) {
                val v = gray[base + x]
                lum[(y - y0) * boxW + (x - x0)] = v
                histogram[v.coerceIn(0, 255)]++
            }
        }
        var seen = 0
        val bgTarget = (count * 0.55).toInt()
        var bg = 128
        for (v in 0..255) {
            seen += histogram[v]
            if (seen >= bgTarget) {
                bg = v
                break
            }
        }
        var bgR = bg
        var bgG = bg
        var bgB = bg
        if (pixels != null) {
            val rs = IntArray(count)
            val gs = IntArray(count)
            val bs = IntArray(count)
            for (i in 0 until count) {
                val y = y0 + i / boxW
                val x = x0 + i % boxW
                val argb = pixels[y * width + x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                rs[i] = r
                gs[i] = g
                bs[i] = b
                if (max(r, max(g, b)) - min(r, min(g, b)) > 12) hasColor = true
            }
            if (hasColor) {
                val target = (count * 0.55).toInt().coerceIn(0, count - 1)
                bgR = quickSelect(rs, count, target)
                bgG = quickSelect(gs, count, target)
                bgB = quickSelect(bs, count, target)
            }
        }
        val deviations = IntArray(count) { i -> abs(lum[i] - bg) }
        val mad = quickSelect(deviations, count, (count * 0.55).toInt().coerceIn(0, count - 1))
        val polarity = if (grid.darkBoard) 1 else -1
        val threshold = max(17.0, mad * 4.5 + 8.0)

        val ink = BooleanArray(count)
        val soft = if (glyphs != null) FloatArray(count) else null
        val softScale = max(8.0, threshold * 1.35)
        var inkPixels = 0
        for (i in 0 until count) {
            val lumDelta = (lum[i] - bg) * polarity
            var effective = lumDelta.toDouble()
            if (hasColor && pixels != null) {
                val y = y0 + i / boxW
                val x = x0 + i % boxW
                val argb = pixels[y * width + x]
                val colorDelta = max(
                    abs(((argb shr 16) and 0xFF) - bgR),
                    max(abs(((argb shr 8) and 0xFF) - bgG), abs((argb and 0xFF) - bgB))
                )
                if (colorDelta >= 26) effective = max(effective, colorDelta * 0.80)
            }
            if (effective >= threshold) {
                ink[i] = true
                inkPixels++
                soft?.set(i, ((effective - threshold * 0.35) / softScale).coerceIn(0.25, 1.0).toFloat())
            }
        }
        val inkRatio = inkPixels.toDouble() / count
        val minInkPixels = max(10, (cw * ch * 0.0025).roundToInt())
        if (inkPixels < minInkPixels) {
            return CellInk(
                false, false, false, inkRatio, 0.0, 0.0, 0.0, 0.0, 0,
                bg, bgR, bgG, bgB, threshold
            )
        }

        val visited = BooleanArray(count)
        val queue = IntArray(count)
        val labels = if (glyphs != null) IntArray(count) else null
        var nextComponentId = 1
        val minComponentArea = max(3, (count * 0.0009).roundToInt())
        val components = mutableListOf<Component>()
        for (start in 0 until count) {
            if (!ink[start] || visited[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            val compId = nextComponentId++
            val comp = Component(id = compId)
            if (labels != null) labels[start] = compId
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % boxW
                val cy = cur / boxW
                comp.area++
                comp.sumX += cx
                comp.sumY += cy
                if (cx < comp.minX) comp.minX = cx
                if (cx > comp.maxX) comp.maxX = cx
                if (cy < comp.minY) comp.minY = cy
                if (cy > comp.maxY) comp.maxY = cy
                val ny0 = if (cy > 0) cy - 1 else cy
                val ny1 = if (cy + 1 < boxH) cy + 1 else cy
                val nx0 = if (cx > 0) cx - 1 else cx
                val nx1 = if (cx + 1 < boxW) cx + 1 else cx
                for (ny in ny0..ny1) {
                    val rowBase = ny * boxW
                    for (nx in nx0..nx1) {
                        val next = rowBase + nx
                        if (ink[next] && !visited[next]) {
                            visited[next] = true
                            if (labels != null) labels[next] = compId
                            queue[tail++] = next
                        }
                    }
                }
            }
            if (comp.area < minComponentArea) continue
            val compW = comp.maxX - comp.minX + 1
            val compH = comp.maxY - comp.minY + 1
            val touchesX = comp.minX == 0 || comp.maxX == boxW - 1
            val touchesY = comp.minY == 0 || comp.maxY == boxH - 1
            val horizontalBleed = touchesY && compH <= ch * 0.11 && compW >= cw * 0.25
            val verticalBleed = touchesX && compW <= cw * 0.11 && compH >= ch * 0.25
            if (horizontalBleed || verticalBleed) {
                inkPixels -= comp.area
                continue
            }
            comp.ownArea = comp.area
            components.add(comp)
        }
        val cleanInkRatio = inkPixels.toDouble() / count
        if (components.isEmpty() || inkPixels < minInkPixels) {
            return CellInk(
                false, false, false, cleanInkRatio, 0.0, 0.0, 0.0, 0.0, 0,
                bg, bgR, bgG, bgB, threshold
            )
        }

        // Merge touching/nearby fragments of one glyph (e.g. a threshold-split '4').
        val mergeGap = max(1.5, min(cw, ch) * 0.04)
        var mergedAny = true
        while (mergedAny && components.size > 1) {
            mergedAny = false
            outer@ for (i in components.indices) {
                val a = components[i]
                if (a.merged) continue
                for (j in i + 1 until components.size) {
                    val b = components[j]
                    if (b.merged) continue
                    val gx = max(0, max(a.minX - b.maxX, b.minX - a.maxX))
                    val gy = max(0, max(a.minY - b.maxY, b.minY - a.maxY))
                    if (gx <= mergeGap && gy <= mergeGap) {
                        a.area += b.area
                        a.sumX += b.sumX
                        a.sumY += b.sumY
                        a.minX = min(a.minX, b.minX)
                        a.maxX = max(a.maxX, b.maxX)
                        a.minY = min(a.minY, b.minY)
                        a.maxY = max(a.maxY, b.maxY)
                        b.merged = true
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }
        val active = components.filter { !it.merged }
        val main = active.maxByOrNull { it.area }!!
        val mainH = (main.maxY - main.minY + 1) / ch
        val mainW = (main.maxX - main.minX + 1) / cw
        val share = main.area.toDouble() / inkPixels
        // Shape descriptors use the largest *unmerged* component so nearby notes
        // or confetti within mergeGap cannot fuse into a digit's silhouette.
        if (glyphs != null && labels != null && soft != null && glyphIndex in glyphs.indices &&
            components.isNotEmpty()
        ) {
            val raw = components.maxByOrNull { it.ownArea }!!
            val rawH = (raw.maxY - raw.minY + 1) / ch
            val rawW = (raw.maxX - raw.minX + 1) / cw
            val rawShare = raw.ownArea.toDouble() / inkPixels
            if (rawH >= 0.27 && rawH <= 0.90 && rawW <= 0.85 && rawShare >= 0.55) {
                val belongs = IntArray(nextComponentId) { it }
                glyphs[glyphIndex] = DigitShape.rasterizeComponent(
                    labels = labels,
                    belongs = belongs,
                    rootId = raw.id,
                    soft = soft,
                    boxW = boxW,
                    boxH = boxH,
                    minX = raw.minX,
                    maxX = raw.maxX,
                    minY = raw.minY,
                    maxY = raw.maxY,
                    area = raw.ownArea,
                    cw = cw,
                    ch = ch
                )
            }
        }
        val absCx = x0 + main.cx
        val absCy = y0 + main.cy
        val offset = hypot((absCx - (left + right) / 2.0) / cw, (absCy - (top + bottom) / 2.0) / ch)

        val clueLike = mainH >= 0.28 && mainH <= 0.88 && mainW <= 0.82 &&
            (share >= 0.40 || (mainH >= 0.35 && offset <= 0.18)) && offset <= 0.26
        val noteOnly = !clueLike && mainH < 0.27 &&
            (active.size >= 2 || share < 0.55 || mainH < 0.22)

        return CellInk(
            hasInk = true,
            noteOnly = noteOnly,
            clueLike = clueLike,
            inkRatio = cleanInkRatio,
            mainHeightRatio = mainH,
            mainWidthRatio = mainW,
            mainAreaShare = share,
            centerOffset = offset,
            components = active.size,
            background = bg,
            backgroundR = bgR,
            backgroundG = bgG,
            backgroundB = bgB,
            inkThreshold = threshold
        )
    }

    /** In-place average O(n) selection of the k-th smallest value in values[0 until count]. */
    private fun quickSelect(values: IntArray, count: Int, k: Int): Int {
        if (count <= 1) return if (count == 1) values[0] else 128
        var left = 0
        var right = count - 1
        val target = k.coerceIn(0, right)
        while (left < right) {
            val pivot = values[(left + right) ushr 1]
            var i = left
            var j = right
            while (i <= j) {
                while (values[i] < pivot) i++
                while (values[j] > pivot) j--
                if (i <= j) {
                    val tmp = values[i]
                    values[i] = values[j]
                    values[j] = tmp
                    i++
                    j--
                }
            }
            if (target <= j) right = j
            else if (target >= i) left = i
            else return values[target]
        }
        return values[left]
    }
}
