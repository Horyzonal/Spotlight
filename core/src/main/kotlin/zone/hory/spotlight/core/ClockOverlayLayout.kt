package zone.hory.spotlight.core

/** Coordinates are logical pixels after the overlay's scale transform. */
data class ClockOverlayLayout(val x: Int, val top: Int, val width: Int, val rows: Int) {
    companion object {
        fun fit(screenWidth: Int, screenHeight: Int, requestedWidth: Int, rowCount: Int,
            anchor: String, offsetX: Int, offsetY: Int): ClockOverlayLayout {
            val width = requestedWidth.coerceIn(0, screenWidth.coerceAtLeast(0))
            // First row background begins two pixels above its text; last ends at top + rows*13 - 2.
            val rows = rowCount.coerceIn(0, (screenHeight.coerceAtLeast(0) / 13))
            val height = rows * 13
            val x = (if (anchor.endsWith("right")) screenWidth - width - offsetX else offsetX)
                .coerceIn(0, (screenWidth - width).coerceAtLeast(0))
            val top = (if (anchor.startsWith("bottom")) screenHeight - height + 2 - offsetY else offsetY)
                .coerceIn(2, (screenHeight - height + 2).coerceAtLeast(2))
            return ClockOverlayLayout(x, top, width, rows)
        }
    }
}
