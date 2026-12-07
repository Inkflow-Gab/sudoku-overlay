package com.inkflow.sudokuoverlay

/**
 * Fast MRV backtracking solver. 9x9 only. Empty cells are 0.
 */
object SudokuSolver {

    data class Analysis(val solutions: Int, val solution: IntArray?)

    private class Counter(val limit: Int) {
        var count = 0
        var first: IntArray? = null
        var timedOut = false
        var nodes = 0
    }

    private const val FULL_MASK = (1 shl 10) - 2 // bits 1..9
    private const val DEADLINE_CHECK_MASK = 0x3FF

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

        if (timeoutMs <= 0L) {
            return if (grid.all { it != 0 }) grid else null
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val counter = Counter(1)
        return if (search(grid, rows, cols, boxes, deadline, counter) && !counter.timedOut) grid else null
    }

    /**
     * Counts up to two solutions. A unique solution is the only safe basis for
     * auto-fill: an ambiguous board means the OCR missed or misread a clue.
     */
    fun analyze(puzzle: IntArray, timeoutMs: Long = 8_000L): Analysis {
        if (puzzle.size != 81) return Analysis(0, null)
        val grid = puzzle.copyOf()
        val rows = IntArray(9)
        val cols = IntArray(9)
        val boxes = IntArray(9)

        for (i in 0 until 81) {
            val value = grid[i]
            if (value == 0) continue
            if (value !in 1..9) return Analysis(0, null)
            val row = i / 9
            val col = i % 9
            val box = (row / 3) * 3 + col / 3
            val bit = 1 shl value
            if ((rows[row] and bit) != 0 || (cols[col] and bit) != 0 || (boxes[box] and bit) != 0) {
                return Analysis(0, null)
            }
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit
        }

        if (timeoutMs <= 0L) {
            return if (grid.all { it != 0 }) Analysis(1, grid) else Analysis(2, null)
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val counter = Counter(2)
        searchCount(grid, rows, cols, boxes, deadline, counter)
        if (counter.timedOut) return Analysis(2, null)
        return Analysis(counter.count, counter.first)
    }

    private fun search(
        grid: IntArray,
        rows: IntArray,
        cols: IntArray,
        boxes: IntArray,
        deadline: Long,
        counter: Counter
    ): Boolean {
        if ((++counter.nodes and DEADLINE_CHECK_MASK) == 0 && System.nanoTime() > deadline) {
            counter.timedOut = true
            return false
        }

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

            if (search(grid, rows, cols, boxes, deadline, counter)) return true
            if (counter.timedOut) {
                grid[bestIndex] = 0
                rows[row] = rows[row] xor bit
                cols[col] = cols[col] xor bit
                boxes[box] = boxes[box] xor bit
                return false
            }

            grid[bestIndex] = 0
            rows[row] = rows[row] xor bit
            cols[col] = cols[col] xor bit
            boxes[box] = boxes[box] xor bit
            mask = mask xor bit
        }
        return false
    }

    private fun searchCount(
        grid: IntArray,
        rows: IntArray,
        cols: IntArray,
        boxes: IntArray,
        deadline: Long,
        counter: Counter
    ) {
        if (counter.count >= counter.limit || counter.timedOut) return
        if ((++counter.nodes and DEADLINE_CHECK_MASK) == 0 && System.nanoTime() > deadline) {
            counter.timedOut = true
            return
        }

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
            if (count == 0) return
            if (count < bestCount) {
                bestCount = count
                bestIndex = i
                bestMask = mask
                if (count == 1) break
            }
        }

        if (bestIndex == -1) {
            counter.count++
            if (counter.first == null) counter.first = grid.copyOf()
            return
        }

        val row = bestIndex / 9
        val col = bestIndex % 9
        val box = (row / 3) * 3 + col / 3
        var mask = bestMask
        while (mask != 0 && counter.count < counter.limit && !counter.timedOut) {
            val bit = mask and -mask
            val value = Integer.numberOfTrailingZeros(bit)
            grid[bestIndex] = value
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit

            searchCount(grid, rows, cols, boxes, deadline, counter)

            grid[bestIndex] = 0
            rows[row] = rows[row] xor bit
            cols[col] = cols[col] xor bit
            boxes[box] = boxes[box] xor bit
            mask = mask xor bit
        }
    }
}
