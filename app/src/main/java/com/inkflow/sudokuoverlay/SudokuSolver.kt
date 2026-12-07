package com.inkflow.sudokuoverlay

/**
 * Fast MRV backtracking solver. 9x9 only. Empty cells are 0.
 */
object SudokuSolver {

    private const val FULL_MASK = (1 shl 10) - 2 // bits 1..9

    fun solve(puzzle: IntArray, timeoutMs: Long = 10_000L): IntArray? {
        if (puzzle.size != 81) return null
        val grid = puzzle.copyOf()
        val rows = IntArray(9)
        val cols = IntArray(9)
        val boxes = IntArray(9)

        for (i in 0 until 81) {
            val value = grid[i]
            if (value == 0) continue
            if (value !in 1..9) return null
            val row = i / 9
            val col = i % 9
            val box = (row / 3) * 3 + col / 3
            val bit = 1 shl value
            if ((rows[row] and bit) != 0 || (cols[col] and bit) != 0 || (boxes[box] and bit) != 0) {
                return null
            }
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        return if (search(grid, rows, cols, boxes, deadline)) grid else null
    }

    private fun search(
        grid: IntArray,
        rows: IntArray,
        cols: IntArray,
        boxes: IntArray,
        deadline: Long
    ): Boolean {
        if (System.currentTimeMillis() > deadline) return false

        var bestIndex = -1
        var bestMask = 0
        var bestCount = 10

        for (i in 0 until 81) {
            if (grid[i] != 0) continue
            val row = i / 9
            val col = i % 9
            val box = (row / 3) * 3 + col / 3
            val mask = FULL_MASK and (rows[row] or cols[col] or boxes[box]).inv()
            val count = Integer.bitCount(mask)
            if (count == 0) return false
            if (count < bestCount) {
                bestCount = count
                bestIndex = i
                bestMask = mask
                if (count == 1) break
            }
        }

        if (bestIndex == -1) return true

        val row = bestIndex / 9
        val col = bestIndex % 9
        val box = (row / 3) * 3 + col / 3
        var mask = bestMask
        while (mask != 0) {
            val bit = mask and -mask
            val value = Integer.numberOfTrailingZeros(bit)
            grid[bestIndex] = value
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit

            if (search(grid, rows, cols, boxes, deadline)) return true

            grid[bestIndex] = 0
            rows[row] = rows[row] xor bit
            cols[col] = cols[col] xor bit
            boxes[box] = boxes[box] xor bit
            mask = mask xor bit
        }
        return false
    }
}
