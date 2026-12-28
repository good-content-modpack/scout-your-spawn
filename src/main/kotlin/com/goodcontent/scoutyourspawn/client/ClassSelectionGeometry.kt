package com.goodcontent.scoutyourspawn.client

internal data class ClassSelectionGeometry(
    val width: Int, val height: Int, val classes: Panel, val detail: Panel, val preview: Panel?,
    val statusY: Int, val actionTop: Int, val actionColumns: Int
) {
    data class Panel(val x: Int, val top: Int, val width: Int, val bottom: Int) {
        val height get() = bottom - top
        val contentTop get() = top + 25
        val navY get() = bottom - 24
    }
    data class ButtonBox(val x: Int, val y: Int, val width: Int)
    data class Grid(val x: Int, val y: Int, val columns: Int, val rows: Int) {
        val capacity get() = columns * rows
        fun x(index: Int) = x + index % columns * ITEM_CELL
        fun y(index: Int) = y + index / columns * ITEM_CELL
    }

    val classCapacity = ((classes.navY - 4 - classes.contentTop + 4) / ROW_STRIDE).coerceIn(0, 24)
    val grid: Grid
        get() {
            val rows = ((detail.height - 76) / ITEM_CELL).coerceIn(1, 5)
            return Grid(detail.x + 8, detail.navY - 4 - rows * ITEM_CELL,
                ((detail.width - 16) / ITEM_CELL).coerceIn(0, 6), rows)
        }
    val usable = width >= 250 && classes.width >= 80 && detail.width >= 110 && classCapacity > 0 &&
        grid.capacity > 0 && grid.y >= detail.contentTop + 12

    fun action(index: Int): ButtonBox {
        require(index in 0 until ACTION_COUNT)
        val row = index / actionColumns
        val inRow = minOf(actionColumns, ACTION_COUNT - row * actionColumns)
        val col = index % actionColumns
        val w = (width - 28 - 4 * (inRow - 1)) / inRow
        return ButtonBox(14 + col * (w + 4), actionTop + row * ROW_STRIDE, w)
    }

    companion object {
        const val ROW_STRIDE = 24
        const val ITEM_CELL = 28
        private const val ACTION_COUNT = 5

        fun at(width: Int, height: Int): ClassSelectionGeometry {
            val fullWidth = width - 28
            val wide = fullWidth >= 116 + 152 + 144 + 20
            val columns = if (fullWidth >= 420) 5 else 3
            val rows = (ACTION_COUNT + columns - 1) / columns
            val actionTop = height - 16 - rows * ROW_STRIDE + 4
            val statusY = actionTop - 34
            val panelBottom = statusY - 6
            val classWidth = if (wide) (fullWidth / 5).coerceIn(116, 154) else (fullWidth / 3).coerceAtLeast(80)
            val rightWidth = if (wide) (fullWidth / 4).coerceIn(144, 190) else 0
            val classPanel = Panel(14, 28, classWidth, panelBottom)
            val previewWidth = if (wide) rightWidth + 10 else 0
            val detail = Panel(classPanel.x + classWidth + 10, 28, fullWidth - classWidth - 10 - previewWidth, panelBottom)
            val preview = if (wide) Panel(detail.x + detail.width + 10, 28, rightWidth, panelBottom) else null
            return ClassSelectionGeometry(width, height, classPanel, detail, preview, statusY, actionTop, columns)
        }

        fun lastPage(size: Int, capacity: Int): Int = ((size - 1) / capacity.coerceAtLeast(1)).coerceAtLeast(0)
        fun pageFor(index: Int, capacity: Int): Int = index.coerceAtLeast(0) / capacity.coerceAtLeast(1)
    }
}
