package com.inkflow.sudokuoverlay

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Fast, Android-free glyph shape descriptor and template matcher for UI Sudoku
 * digits. Complements ML Kit (which is word-oriented and can miss isolated '7'
 * or '1' glyphs) with a sub-millisecond structural check per cell.
 */
object DigitShape {

    const val GW = 20
    const val GH = 28
    private const val REF_ASPECT = 0.80

    class Glyph(
        val mask: FloatArray,
        val aspect: Double,
        val fill: Double,
        val holes: Int,
        val hRatio: Double,
        val wRatio: Double,
        val topBar: Double,
        val bottomBar: Double
    )

    data class Template(val digit: Int, val glyph: Glyph)

    data class Match(
        val digit: Int,
        val distance: Double,
        val margin: Double,
        val secondDigit: Int
    ) {
        /** Very high precision band; larger distances fall back to OCR / solver checks. */
        val strong: Boolean get() = digit in 1..9 && distance <= 0.40 && margin >= 0.030
        /** Supporting vote only; needs OCR, a same-board twin, or solver confirmation. */
        val usable: Boolean get() = digit in 1..9 && distance <= 0.50 && margin >= 0.012
    }

    fun maskDistance(a: FloatArray, b: FloatArray): Double {
        var best = Double.POSITIVE_INFINITY
        for (dy in -1..1) {
            for (dx in -1..1) {
                var sum = 0.0
                for (y in 0 until GH) {
                    val sy = y - dy
                    val rowBase = y * GW
                    if (sy !in 0 until GH) {
                        for (x in 0 until GW) {
                            val av = a[rowBase + x]
                            sum += av * av
                        }
                        continue
                    }
                    val srcBase = sy * GW
                    for (x in 0 until GW) {
                        val av = a[rowBase + x]
                        val sx = x - dx
                        val bv = if (sx in 0 until GW) b[srcBase + sx] else 0f
                        val d = av - bv
                        sum += d * d
                    }
                }
                if (sum < best) best = sum
            }
        }
        return sqrt(best / (GW * GH))
    }

    fun distance(q: Glyph, t: Glyph): Double {
        val md = maskDistance(q.mask, t.mask)
        val aspectPen = abs(q.aspect - t.aspect) * 0.28
        val holePen = if (q.holes == t.holes) 0.0 else 0.055 + 0.03 * abs(q.holes - t.holes)
        val fillPen = abs(q.fill - t.fill) * 0.10
        val barPen = (abs(q.topBar - t.topBar) + abs(q.bottomBar - t.bottomBar)) * 0.035
        return md + aspectPen + holePen + fillPen + barPen
    }

    fun classify(q: Glyph, templates: List<Template>): Match {
        if (templates.isEmpty()) return Match(0, Double.POSITIVE_INFINITY, 0.0, 0)
        val bestByDigit = DoubleArray(10) { Double.POSITIVE_INFINITY }
        for (tpl in templates) {
            val d = distance(q, tpl.glyph)
            if (d < bestByDigit[tpl.digit]) bestByDigit[tpl.digit] = d
        }
        var bestDigit = 0
        var secondDigit = 0
        var best = Double.POSITIVE_INFINITY
        var runner = Double.POSITIVE_INFINITY
        for (digit in 1..9) {
            val d = bestByDigit[digit]
            if (d < best) {
                runner = best
                secondDigit = bestDigit
                best = d
                bestDigit = digit
            } else if (d < runner) {
                runner = d
                secondDigit = digit
            }
        }
        return Match(bestDigit, best, runner - best, secondDigit)
    }

    /** True when two cells on the same board render the same glyph in the same font. */
    fun areTwins(a: Glyph?, b: Glyph?): Boolean {
        if (a == null || b == null) return false
        return a.holes == b.holes &&
            abs(a.aspect - b.aspect) <= 0.07 &&
            abs(a.hRatio - b.hRatio) <= 0.08 &&
            maskDistance(a.mask, b.mask) <= 0.065
    }

    /**
     * Builds a base-less '1' template for UI fonts (Roboto / Easybrain) when the
     * rendered system '1' has a wide bottom foot (e.g. DejaVu / Noto Serif).
     * Trimming in source space before bbox extraction preserves the true narrow
     * aspect ratio and stem centering.
     */
    fun footlessOneFromGray(gray: IntArray, width: Int, height: Int): Glyph? {
        val count = width * height
        if (count < 16 || gray.size < count) return null
        val rowMin = IntArray(height) { width }
        val rowMax = IntArray(height) { -1 }
        var top = height
        var bottom = -1
        for (y in 0 until height) {
            val base = y * width
            for (x in 0 until width) {
                if (gray[base + x] < 150) {
                    if (x < rowMin[y]) rowMin[y] = x
                    if (x > rowMax[y]) rowMax[y] = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        val gh = bottom - top + 1
        if (gh < 12) return null
        fun runAt(y: Int): Int = if (rowMax[y] >= rowMin[y]) rowMax[y] - rowMin[y] + 1 else 0
        var upperMax = 0
        var bottomMax = 0
        var stemL = width
        var stemR = -1
        val footRows = max(3, (gh * 0.18).roundToInt())
        for (y in top until top + (gh * 0.72).toInt()) upperMax = max(upperMax, runAt(y))
        for (y in bottom - footRows + 1..bottom) bottomMax = max(bottomMax, runAt(y))
        if (bottomMax < upperMax * 1.35) return null
        for (y in top + (gh * 0.35).toInt()..top + (gh * 0.75).toInt()) {
            if (rowMax[y] < rowMin[y]) continue
            stemL = min(stemL, rowMin[y])
            stemR = max(stemR, rowMax[y])
        }
        if (stemR < stemL || bottomMax <= (stemR - stemL + 1) * 1.45) return null
        val pad = max(1, gh / 32)
        val keepL = (stemL - pad).coerceAtLeast(0)
        val keepR = (stemR + pad).coerceAtMost(width - 1)
        val trimmed = gray.copyOf(count)
        for (y in bottom - footRows + 1..bottom) {
            val base = y * width
            for (x in 0 until keepL) trimmed[base + x] = 255
            for (x in keepR + 1 until width) trimmed[base + x] = 255
        }
        return fromTemplateGray(trimmed, width, height)
    }

    /**
     * Builds an aspect-preserving descriptor from the main (possibly merged)
     * connected component of an ink mask. Called directly inside BoardDetector's
     * cell pass so no second flood-fill or pixel copy is needed.
     */
    fun rasterizeComponent(
        labels: IntArray,
        belongs: IntArray,
        rootId: Int,
        soft: FloatArray,
        boxW: Int,
        boxH: Int,
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int,
        area: Int,
        cw: Double,
        ch: Double
    ): Glyph? {
        val gw = maxX - minX + 1
        val gh = maxY - minY + 1
        if (gw < 2 || gh < 6) return null
        val hRatio = gh / ch
        val wRatio = gw / cw
        if (hRatio < 0.27 || hRatio > 0.90 || wRatio > 0.85) return null

        fun isMember(lx: Int, ly: Int): Boolean {
            if (lx !in 0 until boxW || ly !in 0 until boxH) return false
            val idx = ly * boxW + lx
            val lbl = labels[idx]
            return lbl > 0 && belongs[lbl] == rootId
        }

        // Count enclosed counters (8->2, 6/9/closed-4->1) inside a 1px-padded bbox.
        val pw = gw + 2
        val ph = gh + 2
        val seenBg = BooleanArray(pw * ph)
        val queue = IntArray(pw * ph)
        fun isFg(px: Int, py: Int): Boolean {
            if (px <= 0 || py <= 0 || px >= pw - 1 || py >= ph - 1) return false
            return isMember(minX + px - 1, minY + py - 1)
        }
        var head = 0
        var tail = 0
        fun pushOutside(px: Int, py: Int) {
            val idx = py * pw + px
            if (!seenBg[idx] && !isFg(px, py)) {
                seenBg[idx] = true
                queue[tail++] = idx
            }
        }
        for (px in 0 until pw) {
            pushOutside(px, 0)
            pushOutside(px, ph - 1)
        }
        for (py in 0 until ph) {
            pushOutside(0, py)
            pushOutside(pw - 1, py)
        }
        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % pw
            val cy = cur / pw
            if (cx > 0) pushOutside(cx - 1, cy)
            if (cx + 1 < pw) pushOutside(cx + 1, cy)
            if (cy > 0) pushOutside(cx, cy - 1)
            if (cy + 1 < ph) pushOutside(cx, cy + 1)
        }
        var holes = 0
        val minHoleArea = max(3, (area * 0.025).roundToInt())
        for (py in 1 until ph - 1) {
            for (px in 1 until pw - 1) {
                val start = py * pw + px
                if (seenBg[start] || isFg(px, py)) continue
                var hHead = 0
                var hTail = 0
                var hArea = 0
                seenBg[start] = true
                queue[hTail++] = start
                while (hHead < hTail) {
                    val cur = queue[hHead++]
                    val hx = cur % pw
                    val hy = cur / pw
                    hArea++
                    if (hx > 0 && !seenBg[cur - 1] && !isFg(hx - 1, hy)) {
                        seenBg[cur - 1] = true; queue[hTail++] = cur - 1
                    }
                    if (hx + 1 < pw && !seenBg[cur + 1] && !isFg(hx + 1, hy)) {
                        seenBg[cur + 1] = true; queue[hTail++] = cur + 1
                    }
                    if (hy > 0 && !seenBg[cur - pw] && !isFg(hx, hy - 1)) {
                        seenBg[cur - pw] = true; queue[hTail++] = cur - pw
                    }
                    if (hy + 1 < ph && !seenBg[cur + pw] && !isFg(hx, hy + 1)) {
                        seenBg[cur + pw] = true; queue[hTail++] = cur + pw
                    }
                }
                if (hArea >= minHoleArea) holes++
            }
        }

        var topBar = 0.0
        var bottomBar = 0.0
        val edgeRows = max(2, (gh * 0.16).roundToInt())
        for (ry in 0 until gh) {
            var run = 0
            var bestRun = 0
            for (rx in 0 until gw) {
                if (isMember(minX + rx, minY + ry)) {
                    run++
                    if (run > bestRun) bestRun = run
                } else {
                    run = 0
                }
            }
            if (ry < edgeRows) topBar = max(topBar, bestRun.toDouble() / gw)
            if (ry >= gh - edgeRows) bottomBar = max(bottomBar, bestRun.toDouble() / gw)
        }

        val out = FloatArray(GW * GH)
        val aspect = gw.toDouble() / gh.toDouble()
        val spanBins = (aspect / REF_ASPECT) * GW
        val usedBins = min(GW.toDouble(), max(2.0, spanBins))
        val xBinOffset = (GW - usedBins) / 2.0
        val sxScale = gw / usedBins
        val syScale = gh.toDouble() / GH
        val maxOx = min(GW - 1, ceil(xBinOffset + usedBins).toInt() - 1)
        val minOx = max(0, xBinOffset.toInt())
        for (oy in 0 until GH) {
            val fy0 = oy * syScale
            val fy1 = (oy + 1) * syScale
            val iy0 = fy0.toInt().coerceIn(0, gh - 1)
            val iy1 = ceil(fy1).toInt().coerceIn(iy0 + 1, gh)
            for (ox in minOx..maxOx) {
                val fx0 = max(0.0, (ox - xBinOffset) * sxScale)
                val fx1 = min(gw.toDouble(), (ox + 1 - xBinOffset) * sxScale)
                if (fx1 <= fx0) continue
                val ix0 = fx0.toInt()
                val ix1 = max(ix0 + 1, ceil(fx1).toInt().coerceAtMost(gw))
                var acc = 0.0
                var wsum = 0.0
                for (iy in iy0 until iy1) {
                    val wy = min(fy1, (iy + 1).toDouble()) - max(fy0, iy.toDouble())
                    if (wy <= 0.0) continue
                    val rowBase = (minY + iy) * boxW + minX
                    for (ix in ix0 until ix1) {
                        val wx = min(fx1, (ix + 1).toDouble()) - max(fx0, ix.toDouble())
                        if (wx <= 0.0) continue
                        val li = rowBase + ix
                        val lbl = labels[li]
                        val v = if (lbl > 0 && belongs[lbl] == rootId) soft[li].toDouble() else 0.0
                        acc += v * wx * wy
                        wsum += wx * wy
                    }
                }
                if (wsum > 0.0) out[oy * GW + ox] = (acc / wsum).toFloat()
            }
        }
        return Glyph(
            mask = out,
            aspect = aspect,
            fill = area.toDouble() / (gw * gh),
            holes = holes.coerceAtMost(2),
            hRatio = hRatio,
            wRatio = wRatio,
            topBar = topBar,
            bottomBar = bottomBar
        )
    }

    /** Extracts a template glyph from a dark-on-light grayscale bitmap. */
    fun fromTemplateGray(gray: IntArray, width: Int, height: Int): Glyph? {
        val count = width * height
        if (count == 0 || gray.size < count) return null
        val ink = BooleanArray(count) { gray[it] < 150 }
        val soft = FloatArray(count) { ((255 - gray[it].coerceIn(0, 255)) / 210f).coerceIn(0f, 1f) }
        val labels = IntArray(count)
        val queue = IntArray(count)
        var bestId = 0
        var bestArea = 0
        var minX = 0; var maxX = -1; var minY = 0; var maxY = -1
        var nextId = 0
        for (s in 0 until count) {
            if (!ink[s] || labels[s] != 0) continue
            nextId++
            var head = 0
            var tail = 0
            var area = 0
            var lx = width; var rx = -1; var ty = height; var by = -1
            queue[tail++] = s
            labels[s] = nextId
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % width
                val cy = cur / width
                area++
                if (cx < lx) lx = cx
                if (cx > rx) rx = cx
                if (cy < ty) ty = cy
                if (cy > by) by = cy
                val ny0 = if (cy > 0) cy - 1 else cy
                val ny1 = if (cy + 1 < height) cy + 1 else cy
                val nx0 = if (cx > 0) cx - 1 else cx
                val nx1 = if (cx + 1 < width) cx + 1 else cx
                for (ny in ny0..ny1) {
                    for (nx in nx0..nx1) {
                        val nxt = ny * width + nx
                        if (ink[nxt] && labels[nxt] == 0) {
                            labels[nxt] = nextId
                            queue[tail++] = nxt
                        }
                    }
                }
            }
            if (area > bestArea) {
                bestArea = area
                bestId = nextId
                minX = lx; maxX = rx; minY = ty; maxY = by
            }
        }
        if (bestId == 0 || bestArea < 12) return null
        val belongs = IntArray(nextId + 1) { it }
        val gw = maxX - minX + 1
        val gh = maxY - minY + 1
        // Template canvases correspond to ~2x a cell so ratio gates accept any font size.
        return rasterizeComponent(
            labels = labels,
            belongs = belongs,
            rootId = bestId,
            soft = soft,
            boxW = width,
            boxH = height,
            minX = minX,
            maxX = maxX,
            minY = minY,
            maxY = maxY,
            area = bestArea,
            cw = max(gw / 0.62, gh / 0.50),
            ch = gh / 0.50
        )
    }
}
