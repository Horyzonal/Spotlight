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
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        HeadlessInputClient().use {
            val client = net.minecraft.client.Minecraft.getInstance()
            val narrator = net.minecraft.client.GameNarrator(client)
            net.minecraft.client.GameNarrator::class.java.getDeclaredField("narrator").apply { isAccessible = true }
                .set(narrator, com.mojang.text2speech.Narrator.EMPTY)
            net.minecraft.client.Minecraft::class.java.getDeclaredField("narrator").apply { isAccessible = true }.set(client, narrator)
            val glyph = object : net.minecraft.client.gui.font.glyphs.BakedGlyph {
                override fun info(): com.mojang.blaze3d.font.GlyphInfo = com.mojang.blaze3d.font.GlyphInfo.simple(6f)
                override fun createGlyph(x: Float, y: Float, color: Int, shadowColor: Int, style: net.minecraft.network.chat.Style, boldOffset: Float, shadowOffset: Float): net.minecraft.client.gui.font.TextRenderable.Styled = error("Unexpected rendering")
            }
            val source = object : net.minecraft.client.gui.GlyphSource {
                override fun getGlyph(codePoint: Int) = glyph
                override fun getRandomGlyph(random: net.minecraft.util.RandomSource, width: Int) = glyph
            }
            val font = net.minecraft.client.gui.Font(object : net.minecraft.client.gui.Font.Provider {
                override fun glyphs(description: net.minecraft.network.chat.FontDescription): net.minecraft.client.gui.GlyphSource = source
                override fun effect(): net.minecraft.client.gui.font.glyphs.EffectGlyph = error("Unexpected glyph access")
            })
            net.minecraft.client.Minecraft::class.java.getDeclaredField("font").apply { isAccessible = true }.set(client, font)
            val parent = object : net.minecraft.client.gui.screens.Screen(net.minecraft.network.chat.Component.literal("parent")) {}
            val screen = EnchantsMenuScreen(parent)
            screen.init(400, 300)
            val rowsField = EnchantsMenuScreen::class.java.getDeclaredField("rows").apply { isAccessible = true }
            val listField = EnchantsMenuScreen::class.java.getDeclaredField("list").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            fun rows() = rowsField.get(screen) as List<net.minecraft.client.gui.components.Button>
            val list = listField.get(screen) as net.minecraft.client.gui.components.AbstractContainerWidget
            fun key(code: Int) = net.minecraft.client.input.KeyEvent(code, code, 0, false)
            screen.setFocused(list)
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_DOWN)))
            val oldRow = list.focused
            check(oldRow in rows())
            (oldRow as net.minecraft.client.gui.components.Button).onPress(key(com.mojang.blaze3d.platform.InputConstants.KEY_RETURN))
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE)))
            check(screen.focused === list && list.focused == null && oldRow !in rows())
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_DOWN)))
            check(list.focused in rows())
        }
        println("Enchants menu: geometry, scrolling, queued focus and keyboard return passed")
    }
}
