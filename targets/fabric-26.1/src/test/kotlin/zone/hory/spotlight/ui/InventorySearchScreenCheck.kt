package zone.hory.spotlight.ui

import zone.hory.spotlight.core.InventorySource

object InventorySearchScreenCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        for (height in listOf(240, 270, 360, 480)) check(inventoryResultsHeight(height, 106) >= 40)
        check(inventoryResultsHeight(240, 106) == 92)
        check(inventoryHistoryLabel(false) == "History: Off")
        check(inventoryHistoryLabel(true) == "History: On")
        check(inventoryHistoryStatus(false) == "Persistence off · retained history searchable")
        check(inventoryHistoryStatus(true) == "Persistence on · local history retained")
        check(INVENTORY_HISTORY_CONSENT.contains("previously opened containers for this world/server"))
        check(INVENTORY_HISTORY_CONSENT.contains("persisted locally only"))
        check(INVENTORY_HISTORY_CONSENT.contains("live inventory search is always available"))
        check(INVENTORY_HISTORY_CONSENT.contains("retains searchable history; use Clear… separately"))
        check(INVENTORY_LEGACY_CONSENT.contains("ownership cannot be verified"))
        check(INVENTORY_LEGACY_CONSENT.contains("same path may be different"))
        check(INVENTORY_LEGACY_CONSENT.contains("Original files are retained; nothing is executed"))
        check(INVENTORY_LEGACY_CONSENT.contains("stays disabled until you explicitly enable History"))
        for (width in listOf(24, 144, 304, 480, 900)) {
            val grid = InventoryGridLayout(width)
            check(grid.columns in 1..4)
            for (count in listOf(0, 1, 3, 20, 1024)) {
                for (index in 0 until count) {
                    check(grid.x(index) >= 0 && grid.x(index) + grid.cellWidth - 6 <= width)
                    check(grid.y(index) + grid.cardHeight <= grid.contentHeight(count))
                }
                check(grid.move(-1, count, 1) == if (count == 0) -1 else 0)
                if (count > 0) check(grid.move(count - 1, count, 1) == count - 1)
            }
        }
        val grid = InventoryGridLayout(304)
        check(grid.columns == 2 && grid.move(0, 8, grid.columns) == 2)
        check(grid.move(3, 8, -grid.columns) == 1 && grid.move(0, 8, -1) == 0)
        check(InventoryGridLayout(900).columns == 4)
        check(inventoryToggleToken("diamond  qty:>=16\t", "is:duplicate") == "diamond  qty:>=16\tis:duplicate")
        check(inventoryToggleToken("diamond  IS:DUPLICATE\tqty:>=16", "is:duplicate") == "diamond  \tqty:>=16")
        check(inventoryToggleToken("is:duplicate is:duplicate", "is:duplicate") == " ")
        check(!inventoryHasToken("name:is:duplicate is:duplicates", "is:duplicate"))
        check(inventoryHasToken("diamond\u2003is:duplicate", "is:duplicate"))
        check(inventoryToggleToken("", "is:duplicate") == "is:duplicate")
        check(inventoryFreshness(true, 0, 1000) == "Live")
        check(inventoryFreshness(false, 0, 1000).startsWith("Unknown"))
        check(inventoryFreshness(false, 2000, 1000).startsWith("Unknown"))
        check(inventoryFreshness(false, 1000, 2000) == "Stale · observed 1s ago")
        check(inventoryFreshness(false, 1000, 61_000) == "Stale · observed 1m ago")
        check(inventoryFreshness(false, 1000, 3_601_000) == "Stale · observed 1h ago")
        check(inventoryFreshness(false, 1000, 86_401_000) == "Stale · observed 1d ago")
        val source = InventorySource("test", "Chest", "minecraft:overworld", observedAt = 0, items = emptyList())
        check(inventorySourceLocation(source) == "Chest · Unknown coordinates · minecraft:overworld")
        check(inventorySourceLocation(source.copy(x = 0, y = 64, z = -8)) == "Chest · 0, 64, -8 · minecraft:overworld")
        check(inventorySourceLocation(source.copy(x = 0)).contains("Unknown coordinates"))
    }
}
