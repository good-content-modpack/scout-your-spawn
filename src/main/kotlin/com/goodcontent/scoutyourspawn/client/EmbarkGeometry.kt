package com.goodcontent.scoutyourspawn.client

/** Pixel budgets are independent of the selected filter and its current item count. */
internal data class EmbarkGeometry(
    val leftX: Int, val rightX: Int, val top: Int, val bottom: Int, val leftWidth: Int, val rightWidth: Int
) {
    val height = bottom - top
    val innerWidth = leftWidth - 16
    val columns = if (innerWidth >= 2 * MIN_CELL_WIDTH) 2 else 1
    val filterTop = top + 52
    val itemTop = filterTop + 26
    val pageY = bottom - 28
    val actionTop = bottom - 8 - 5 * 24
    val summaryTop = top + 24 // Below the panel's title and divider.
    val summaryBottom = actionTop - 8
    val compactSummary = summaryBottom - summaryTop < 150

    fun summaryFits(y: Int, lineHeight: Int): Boolean = y >= summaryTop && y + lineHeight <= summaryBottom

    val capacity = ((pageY - 4 - itemTop) / ROW_HEIGHT).coerceIn(0, 20) * columns
    val usable = innerWidth >= 110 && rightWidth >= 80 && capacity > 0 && height >= 158

    data class Cell(val x: Int, val y: Int, val width: Int, val controlX: Int) {
        val textWidth: Int get() = controlX - x - 26
    }

    fun cell(index: Int): Cell {
        require(index in 0 until capacity)
        val column = index % columns
        val columnWidth = innerWidth / columns
        val width = if (column == columns - 1) innerWidth - column * columnWidth else columnWidth
        val x = leftX + 8 + column * columnWidth
        return Cell(x, itemTop + index / columns * ROW_HEIGHT, width, x + width - 44)
    }

    fun maxPage(itemCount: Int): Int = ((itemCount - 1) / capacity.coerceAtLeast(1)).coerceAtLeast(0)

    companion object {
        const val ROW_HEIGHT = 32
        private const val MIN_CELL_WIDTH = 138

        fun at(width: Int, height: Int): EmbarkGeometry {
            val fullWidth = width - 28
            val rightWidth = (fullWidth / 3).coerceIn(90, 230)
            val leftWidth = fullWidth - rightWidth - 10
            return EmbarkGeometry(14, 14 + leftWidth + 10, 28, height - 16, leftWidth, rightWidth)
        }
    }
}
