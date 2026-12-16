package dev.spotlight.ui

object EnchantsMenuLayoutCheck {
    @JvmStatic fun main(args: Array<String>) {
        for (width in listOf(320, 400, 536, 560, 580, 760, 1280)) {
            for (height in listOf(240, 300, 480)) {
                val layout = EnchantsMenuLayout(width, height)
                check(layout.left >= 0 && layout.left + layout.panelWidth <= width)
                check(layout.actions.size == 5)
                check(layout.listHeight >= 20)
                layout.actions.forEachIndexed { index, rect ->
                    check(rect.x >= layout.left && rect.x + rect.width <= layout.left + layout.panelWidth)
                    check(rect.y >= 112 + layout.listHeight + 6)
                    check(rect.y + 20 <= height - 38)
                    layout.actions.take(index).forEach { previous ->
                        check(rect.y >= previous.y + 20 || rect.x >= previous.x + previous.width + 4)
                    }
                }
            }
        }
        val narrow = EnchantsMenuLayout(400, 240)
        check(narrow.left == 12 && narrow.panelWidth == 376)
                check(narrow.listHeight >= 20)
        check(narrow.actions.map { it.y }.distinct().size == 2)
        check(EnchantsMenuLayout(800, 480).actions.map { it.y }.distinct().size == 1)
        check(enchantmentScrollAmount(500.0, 40, 100, reset = true) == 0.0)
        check(enchantmentScrollAmount(500.0, 8, 100) == 76.0)
        check(enchantmentScrollAmount(500.0, 0, 100) == 0.0)
        check(enchantmentScrollAmount(50.0, 40, 100) == 50.0)
        check(enchantmentScrollAmount(500.0, 40, 800) == 80.0)
        check(enchantmentScrollAmount(-10.0, 40, 100) == 0.0)
        check(shouldFocusEnchantmentLevel(pending = true, catalogOpen = true, validSelection = true))
        // Queued row activation followed by Escape must not focus hidden level editor.
        check(!shouldFocusEnchantmentLevel(pending = true, catalogOpen = false, validSelection = true))
        check(!shouldFocusEnchantmentLevel(pending = true, catalogOpen = true, validSelection = false))
        check(!shouldFocusEnchantmentLevel(pending = false, catalogOpen = true, validSelection = true))
        println("Enchants menu: geometry, scroll clamps and queued focus/Escape guards passed")
    }
}
