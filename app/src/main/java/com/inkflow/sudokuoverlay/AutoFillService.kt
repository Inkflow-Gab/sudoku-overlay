package com.inkflow.sudokuoverlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.min

/**
 * Optional accessibility service used only by the Fill (auto-play) button.
 * Besides dispatching taps, it reads the game's own number-pad buttons and
 * mistake counter from the accessibility tree when the game exposes them.
 */
class AutoFillService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoFillService? = null
            private set

        private val MISTAKE_SLASH = Regex("(\\d+)\\s*/\\s*(\\d+)")
        private val FIRST_NUMBER = Regex("(\\d+)")
        private val VALUE_ONLY = Regex("(\\d+)\\s*/\\s*\\d+")

        fun isServiceEnabled(context: Context): Boolean {
            val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val enabled = manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            return enabled.any { info ->
                info.resolveInfo?.serviceInfo?.packageName == context.packageName
            }
        }
    }

    private fun displayBounds(): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds?.let {
                return Rect(it)
            }
        }
        val metrics = resources.displayMetrics
        return Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private data class PadNode(
        val digit: Int,
        val x: Float,
        val y: Float,
        val width: Int,
        val height: Int
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /**
     * Reads the real number-pad button bounds from the game's accessibility tree.
     * Accepts a horizontal 1..9 row below the board or a row / 3x3 pad beside it
     * (landscape and tablet layouts), while ignoring digits on the board itself.
     */
    fun findNumberPad(board: Rect): Map<Int, PointF>? {
        val root = rootInActiveWindow ?: return null
        val bounds = displayBounds()
        val excluded = Rect(board).apply { inset(-dp(3f).toInt(), -dp(3f).toInt()) }
        val nodes = mutableListOf<PadNode>()
        collectPadNodes(root, 0, excluded, bounds.width(), bounds.height(), intArrayOf(450), nodes)
        if (nodes.size < 9) return null
        return selectPadRow(nodes) ?: selectGridPad(nodes)
    }

    /** Backward-compatible overload when only the board's bottom edge is known. */
    fun findNumberPad(gridBottom: Int): Map<Int, PointF>? {
        val bounds = displayBounds()
        return findNumberPad(Rect(0, 0, bounds.width(), gridBottom))
    }

    /**
     * Reads the game's "Mistakes: 0/3" counter, or null when it isn't exposed.
     * Display metrics are queried once per call (never per node) and traversal is
     * budgeted so per-cell checks stay cheap on the accessibility main thread.
     */
    fun readMistakes(): Int? {
        val root = rootInActiveWindow ?: return null
        val maxTop = (displayBounds().height() * 0.35f).toInt()
        return findMistakes(root, 0, maxTop, intArrayOf(300))
    }

    /** Taps the game's Undo button if it can be found. */
    suspend fun clickUndo(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeWithText(root, "undo", 0, intArrayOf(350)) ?: return false
        var target: AccessibilityNodeInfo? = node
        var hops = 0
        while (target != null && !target.isClickable && hops++ < 6) target = target.parent
        if (target != null && target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false
        return tap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun collectPadNodes(
        node: AccessibilityNodeInfo?,
        depth: Int,
        board: Rect,
        screenW: Int,
        screenH: Int,
        budget: IntArray,
        out: MutableList<PadNode>
    ) {
        if (node == null || depth > 32 || budget[0] <= 0) return
        budget[0]--
        if (!node.isVisibleToUser) return

        val label = node.text?.toString()
        val description = node.contentDescription?.toString()
        if (label != null || description != null) {
            val texts = listOfNotNull(label, description)
            for (raw in texts) {
                val digit = parseDigit(raw) ?: continue
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (board.contains(rect.centerX(), rect.centerY())) continue
                if (rect.left < -40 || rect.top < -40) continue
                if (rect.right > screenW + 40 || rect.bottom > screenH + 40) continue
                if (rect.width() < 4 || rect.height() < 10) continue
                out.add(PadNode(digit, rect.exactCenterX(), rect.exactCenterY(), rect.width(), rect.height()))
            }
        }

        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) return
            collectPadNodes(node.getChild(i), depth + 1, board, screenW, screenH, budget, out)
        }
    }

    /**
     * Matches a 3x3 number pad beside the board in row-major (123/456/789),
     * calculator (789/456/123) or column-major (147/258/369) order.
     */
    private fun selectGridPad(nodes: List<PadNode>): Map<Int, PointF>? {
        val byDigit = nodes.groupBy { it.digit }
        if ((1..9).any { byDigit[it].isNullOrEmpty() }) return null
        // Prefer larger button containers over tiny remaining-count labels.
        val chosen = HashMap<Int, PadNode>()
        for (digit in 1..9) {
            val options = byDigit[digit]!!
            val tallest = options.maxOf { maxOf(it.width, it.height) }
            chosen[digit] = options
                .filter { maxOf(it.width, it.height) >= tallest * 0.8f }
                .maxByOrNull { it.width * it.height }!!
        }
        val layouts: Array<IntArray> = arrayOf(
            intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9),
            intArrayOf(7, 8, 9, 4, 5, 6, 1, 2, 3),
            intArrayOf(1, 4, 7, 2, 5, 8, 3, 6, 9),
            intArrayOf(7, 4, 1, 8, 5, 2, 9, 6, 3)
        )
        for (layout in layouts) {
            val colXs = Array(3) { c -> (0..2).map { r -> chosen[layout[r * 3 + c]]!!.x }.average().toFloat() }
            val rowYs = Array(3) { r -> (0..2).map { c -> chosen[layout[r * 3 + c]]!!.y }.average().toFloat() }
            val gapX = (colXs[2] - colXs[0]) / 2f
            val gapY = (rowYs[2] - rowYs[0]) / 2f
            if (gapX < dp(24f) || gapY < dp(24f)) continue
            if (!(colXs[1] > colXs[0] && colXs[2] > colXs[1])) continue
            if (!(rowYs[1] > rowYs[0] && rowYs[2] > rowYs[1])) continue
            val evenX = abs((colXs[1] - colXs[0]) - gapX) <= gapX * 0.25f &&
                abs((colXs[2] - colXs[1]) - gapX) <= gapX * 0.25f
            val evenY = abs((rowYs[1] - rowYs[0]) - gapY) <= gapY * 0.25f &&
                abs((rowYs[2] - rowYs[1]) - gapY) <= gapY * 0.25f
            if (!evenX || !evenY) continue
            val aligned = (0..8).all { slot ->
                val node = chosen[layout[slot]]!!
                abs(node.x - colXs[slot % 3]) <= gapX * 0.30f &&
                    abs(node.y - rowYs[slot / 3]) <= gapY * 0.30f
            }
            if (aligned) {
                return (1..9).associateWith { d -> PointF(chosen[d]!!.x, chosen[d]!!.y) }
            }
        }
        return null
    }

    /**
     * Picks the row of large pad buttons. The game also shows a small remaining
     * count under each digit, so a row is accepted only when all nine digits sit
     * on one line, have the same size, and are evenly spaced in 1..9 order.
     */
    private fun selectPadRow(nodes: List<PadNode>): Map<Int, PointF>? {
        val heights = nodes.map { it.height }.sorted()
        val medianAll = heights[heights.size / 2].toFloat()
        val tolerance = (medianAll * 0.35f).coerceIn(10f, 42f)
        val sorted = nodes.sortedBy { it.y }

        val clusters = mutableListOf<MutableList<PadNode>>()
        var current = mutableListOf(sorted.first())
        clusters.add(current)
        for (i in 1 until sorted.size) {
            val node = sorted[i]
            val avgY = current.map { it.y }.average().toFloat()
            if (abs(node.y - avgY) <= tolerance) {
                current.add(node)
            } else {
                current = mutableListOf(node)
                clusters.add(current)
            }
        }

        var best: Map<Int, PointF>? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (cluster in clusters) {
            val byDigit = cluster.groupBy { it.digit }
            if (byDigit.size < 9) continue
            val clusterAvgY = cluster.map { it.y }.average().toFloat()
            val chosen = mutableMapOf<Int, PadNode>()
            for (digit in 1..9) {
                val options = byDigit[digit] ?: break
                // The big button digit (or button container) is taller than the count.
                val tallest = options.maxOf { it.height }
                val bestOption = options
                    .filter { it.height >= tallest * 0.85f }
                    .minByOrNull { abs(it.y - clusterAvgY) }
                    ?: continue
                chosen[digit] = bestOption
            }
            if (chosen.size != 9) continue

            val values = (1..9).map { chosen[it]!! }
            val rowHeights = values.map { it.height }.sorted()
            val medianHeight = rowHeights[rowHeights.size / 2].toFloat()
            if (values.any {
                    it.height < medianHeight * 0.72f || it.height > medianHeight * 1.28f
                }
            ) {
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
            // Reject a whole-pad container masquerading as one digit.
            if (values.any { it.width > averageGap * 1.15f }) continue
            if (gaps.any { abs(it - averageGap) > averageGap * 0.18f }) continue

            val score = medianHeight -
                (ys.max() - ys.min()) * 0.5 -
                (rowHeights.last() - rowHeights.first()) * 0.2
            if (score > bestScore) {
                bestScore = score
                best = (1..9).associateWith { PointF(chosen[it]!!.x, chosen[it]!!.y) }
            }
        }
        return best
    }

    private fun findMistakes(
        node: AccessibilityNodeInfo?,
        depth: Int,
        maxTop: Int,
        budget: IntArray
    ): Int? {
        if (node == null || depth > 32 || budget[0] <= 0) return null
        budget[0]--
        if (!node.isVisibleToUser) return null
        val label = node.text?.toString()
        val description = node.contentDescription?.toString()
        if (label != null || description != null) {
            val texts = listOfNotNull(label, description)
            for (raw in texts) {
                if (raw.contains("mistake", ignoreCase = true)) {
                    val combined = buildString {
                        append(raw)
                        val parent = node.parent
                        if (parent != null) {
                            val siblings = min(12, parent.childCount)
                            for (i in 0 until siblings) {
                                val child = parent.getChild(i) ?: continue
                                child.text?.toString()?.let { append(' ').append(it) }
                                child.contentDescription?.toString()?.let { append(' ').append(it) }
                            }
                        }
                    }
                    val slash = MISTAKE_SLASH.find(combined)
                    if (slash != null) {
                        val value = slash.groupValues[1].toIntOrNull()
                        if (value != null && value in 0..3) return value
                    }
                    val labelIndex = combined.indexOf("mistake", ignoreCase = true)
                    val afterLabel = if (labelIndex >= 0) {
                        combined.substring(labelIndex + "mistake".length)
                    } else {
                        combined
                    }
                    val number = FIRST_NUMBER.find(afterLabel)?.value?.toIntOrNull()
                    if (number != null && number in 0..3) return number
                }

                // Some games split the label and the value into separate nodes.
                if (raw.length <= 10) {
                    val valueOnly = VALUE_ONLY.matchEntire(raw.trim())
                    if (valueOnly != null) {
                        val value = valueOnly.groupValues[1].toIntOrNull()
                        if (value != null && value in 0..3) {
                            val rect = Rect()
                            node.getBoundsInScreen(rect)
                            if (rect.top in 0..maxTop) return value
                        }
                    }
                }
            }
        }

        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) return null
            findMistakes(node.getChild(i), depth + 1, maxTop, budget)?.let { return it }
        }
        return null
    }

    private fun findNodeWithText(
        node: AccessibilityNodeInfo?,
        needle: String,
        depth: Int,
        budget: IntArray
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 32 || budget[0] <= 0) return null
        budget[0]--
        if (!node.isVisibleToUser) return null
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        if (text?.contains(needle, ignoreCase = true) == true ||
            description?.contains(needle, ignoreCase = true) == true
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) return null
            findNodeWithText(node.getChild(i), needle, depth + 1, budget)?.let { return it }
        }
        return null
    }

    private fun parseDigit(raw: String?): Int? {
        if (raw == null) return null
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

    /**
     * Dispatches a tap and waits for the system to finish it, so the next tap is
     * never sent while the game is still handling the previous one. An 18ms press
     * is well above a 1-frame touch down/up pair without the old 45ms hold.
     */
    suspend fun tap(x: Float, y: Float, durationMs: Long = 18L): Boolean =
        suspendCancellableCoroutine { continuation ->
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(12L, 60L)))
            .build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (continuation.isActive) continuation.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (continuation.isActive) continuation.resume(false)
            }
        }
        if (!dispatchGesture(gesture, callback, null)) {
            if (continuation.isActive) continuation.resume(false)
        }
    }
}
