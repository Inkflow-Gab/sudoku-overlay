package com.inkflow.sudokuoverlay

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure geometry for the floating bubble and its companion menu.
 *
 * Kept free of Android types so placement rules (screen edges, status/navigation
 * insets, rotation and narrow split-screen widths) can be unit-tested directly.
 */
object OverlayGeometry {

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    data class Point(val x: Int, val y: Int)

    data class PanelPlacement(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val openedLeft: Boolean
    )

    fun clampAxis(value: Int, low: Int, high: Int): Int =
        value.coerceIn(low, max(low, high))

    fun clampBubble(
        safe: Bounds,
        x: Int,
        y: Int,
        bubbleWidth: Int,
        bubbleHeight: Int,
        margin: Int
    ): Point {
        val minX = safe.left + margin
        val maxX = max(minX, safe.right - margin - bubbleWidth)
        val minY = safe.top + margin
        val maxY = max(minY, safe.bottom - margin - bubbleHeight)
        return Point(clampAxis(x, minX, maxX), clampAxis(y, minY, maxY))
    }

    fun snapBubbleX(
        safe: Bounds,
        bubbleX: Int,
        bubbleWidth: Int,
        margin: Int
    ): Int {
        val left = safe.left + margin
        val right = max(left, safe.right - margin - bubbleWidth)
        return if (bubbleX - left <= right - bubbleX) left else right
    }

    /** Maps a saved bubble position from an old display size to the new safe area. */
    fun rescaleBubble(
        safe: Bounds,
        savedX: Int,
        savedY: Int,
        oldWidth: Int,
        oldHeight: Int,
        bubbleWidth: Int,
        bubbleHeight: Int,
        margin: Int
    ): Point {
        if (oldWidth <= 0 || oldHeight <= 0) {
            return clampBubble(
                safe,
                safe.right,
                safe.top + (safe.height / 4),
                bubbleWidth,
                bubbleHeight,
                margin
            )
        }
        val minX = safe.left + margin
        val maxX = max(minX, safe.right - margin - bubbleWidth)
        val minY = safe.top + margin
        val maxY = max(minY, safe.bottom - margin - bubbleHeight)
        val fx = savedX.toFloat() / oldWidth.toFloat()
        val fy = savedY.toFloat() / oldHeight.toFloat()
        return Point(
            (minX + fx * (maxX - minX)).roundToInt().coerceIn(minX, maxX),
            (minY + fy * (maxY - minY)).roundToInt().coerceIn(minY, maxY)
        )
    }

    /**
     * Fits beside the bubble when possible; otherwise uses all safe width up to
     * [desiredWidth], never going below [minWidth] unless the safe area itself is
     * narrower than [minWidth].
     */
    fun panelWidth(
        safe: Bounds,
        desiredWidth: Int,
        minWidth: Int,
        bubbleWidth: Int,
        margin: Int,
        gap: Int
    ): Int {
        val available = max(1, safe.width - margin * 2)
        val beside = available - bubbleWidth - gap
        val lower = min(minWidth, available)
        return min(available, min(max(1, desiredWidth), max(lower, beside)))
    }

    /**
     * Places an already-measured panel next to the bubble without ever moving the
     * bubble. Prefers the bubble's left side (right-handed default), then right,
     * then whichever side has more space, and clamps into [safe] minus [margin].
     */
    fun placePanel(
        safe: Bounds,
        bubbleX: Int,
        bubbleY: Int,
        bubbleWidth: Int,
        bubbleHeight: Int,
        measuredWidth: Int,
        measuredHeight: Int,
        margin: Int,
        gap: Int
    ): PanelPlacement {
        val width = clampAxis(measuredWidth, 1, max(1, safe.width - margin * 2))
        val maxHeight = max(1, safe.height - margin * 2)
        val height = clampAxis(measuredHeight, 1, maxHeight)

        val minX = safe.left + margin
        val maxX = max(minX, safe.right - margin - width)
        val minY = safe.top + margin
        val maxY = max(minY, safe.bottom - margin - height)

        val leftX = bubbleX - gap - width
        val rightX = bubbleX + bubbleWidth + gap
        val openLeft: Boolean
        val desiredX: Int
        when {
            leftX >= minX -> {
                openLeft = true
                desiredX = leftX
            }
            rightX <= maxX -> {
                openLeft = false
                desiredX = rightX
            }
            else -> {
                val spaceLeft = bubbleX - minX
                val spaceRight = maxX + width - (bubbleX + bubbleWidth)
                openLeft = spaceLeft >= spaceRight
                desiredX = if (openLeft) leftX else rightX
            }
        }
        return PanelPlacement(
            x = clampAxis(desiredX, minX, maxX),
            y = clampAxis(bubbleY - gap / 4, minY, maxY),
            width = width,
            height = height,
            openedLeft = openLeft
        )
    }
}
