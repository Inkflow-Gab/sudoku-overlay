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
     * This is exact, so it avoids OCR mistakes and tapping the wrong digit.
     */
    fun findNumberPad(gridBottom: Int): Map<Int, PointF>? {
        val root = rootInActiveWindow ?: return null
        // Accessibility bounds and tap coordinates use the full display. Use
        // maximumWindowMetrics so a navigation bar never hides the pad row.
        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        } else {
            null
        }
        val screenW = bounds?.width() ?: resources.displayMetrics.widthPixels
        val screenH = bounds?.height() ?: resources.displayMetrics.heightPixels
        val nodes = mutableListOf<PadNode>()
        collectPadNodes(
            root,
            0,
            (gridBottom - 8).coerceAtLeast(0),
            screenW,
            screenH,
            nodes
        )
        if (nodes.size < 9) return null
        return selectPadRow(nodes)
    }

    /** Reads the game's "Mistakes: 0/3" counter, or null when it isn't exposed. */
    fun readMistakes(): Int? {
        val root = rootInActiveWindow ?: return null
        return findMistakes(root, 0)
    }

    /** Taps the game's Undo button if it can be found. */
    suspend fun clickUndo(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeWithText(root, "undo", 0) ?: return false
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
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
        minTop: Int,
        screenW: Int,
        screenH: Int,
        out: MutableList<PadNode>
    ) {
        if (node == null || depth > 40) return
        if (!node.isVisibleToUser) return

        val texts = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString()
        )
        for (raw in texts) {
            val digit = parseDigit(raw) ?: continue
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.top < minTop) continue
            if (rect.left < -40 || rect.top < -40) continue
            if (rect.right > screenW + 40 || rect.bottom > screenH + 40) continue
            if (rect.width() < 4 || rect.height() < 10) continue
            out.add(PadNode(digit, rect.exactCenterX(), rect.exactCenterY(), rect.width(), rect.height()))
        }

        for (i in 0 until node.childCount) {
            collectPadNodes(node.getChild(i), depth + 1, minTop, screenW, screenH, out)
        }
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

    private fun findMistakes(node: AccessibilityNodeInfo?, depth: Int): Int? {
        if (node == null || depth > 40) return null
        if (!node.isVisibleToUser) return null
        val texts = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString()
        )
        val screenH = resources.displayMetrics.heightPixels
        for (raw in texts) {
            if (raw.contains("mistake", ignoreCase = true)) {
                val combined = buildString {
                    append(raw)
                    val parent = node.parent
                    if (parent != null) {
                        for (i in 0 until parent.childCount) {
                            val child = parent.getChild(i) ?: continue
                            child.text?.toString()?.let { append(' ').append(it) }
                            child.contentDescription?.toString()?.let { append(' ').append(it) }
                        }
                    }
                }
                val slash = Regex("(\\d+)\\s*/\\s*(\\d+)").find(combined)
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
                val number = Regex("(\\d+)")
                    .find(afterLabel)
                    ?.value
                    ?.toIntOrNull()
                if (number != null && number in 0..3) return number
            }

            // Some games split the label and the value into separate nodes.
            val valueOnly = Regex("^\\s*(\\d+)\\s*/\\s*\\d+\\s*$").find(raw)
            if (valueOnly != null) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val value = valueOnly.groupValues[1].toIntOrNull()
                if (value != null && value in 0..3 && rect.top in 0..(screenH * 0.35f).toInt()) {
                    return value
                }
            }
        }

        for (i in 0 until node.childCount) {
            findMistakes(node.getChild(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun findNodeWithText(
        node: AccessibilityNodeInfo?,
        needle: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        if (!node.isVisibleToUser) return null
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        if (text?.contains(needle, ignoreCase = true) == true ||
            description?.contains(needle, ignoreCase = true) == true
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            findNodeWithText(node.getChild(i), needle, depth + 1)?.let { return it }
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
     * never sent while the game is still handling the previous one.
     */
    suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { continuation ->
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 45L))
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
