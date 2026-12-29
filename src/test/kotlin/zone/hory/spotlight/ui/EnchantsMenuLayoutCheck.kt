package zone.hory.spotlight.ui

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
        check(enchantmentAddShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_SPACE, editing = false, modified = false))
        check(!enchantmentAddShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_SPACE, editing = true, modified = false))
        check(!enchantmentAddShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_SPACE, editing = false, modified = true))
        check(!enchantmentAddShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_DELETE, editing = false, modified = false))
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
            .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup()).forEach { it.apply() }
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
            val named = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE)
            named.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                net.minecraft.network.chat.Component.literal("Colored preview").withStyle { it.withColor(0x12AB34).withItalic(true) })
            val colors = mutableListOf<Int?>()
            val clipped = StringBuilder()
            catalogClip(font, named.styledHoverName, 30).accept { _, style, codepoint ->
                colors += style.color?.value
                check(style.isItalic)
                clipped.appendCodePoint(codepoint)
                true
            }
            check(clipped.isNotEmpty() && clipped.length < named.hoverName.string.length)
            check(colors.isNotEmpty() && colors.all { it == 0x12AB34 })
            val facts = ItemFactsPanel(font, 0, 0, 200, 60)
            facts.select(net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE))
            check(facts.message.string.contains("Hardness: 1.5") && facts.maxScrollAmount() > 0)
            facts.setScrollAmount(100.0)
            facts.select(net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STICK))
            check(facts.message.string.contains("Max stack:") && !facts.message.string.contains("Hardness:"))
            check(facts.scrollAmount() == 0.0)

            net.minecraft.client.Minecraft::class.java.getDeclaredField("lastInputType").apply { isAccessible = true }
                .set(client, net.minecraft.client.InputType.KEYBOARD_TAB)
            val palette = SpotlightScreen(null)
            val quantityInput = spotlightEditBox(font, 0, 0, 120, 20, net.minecraft.network.chat.Component.literal("Quantity"))
            val allTab = spotlightButton("All", 0, 24, 120) {}
            SpotlightScreen::class.java.getDeclaredField("input").apply { isAccessible = true }.set(palette, quantityInput)
            palette.setFocused(allTab)
            val initialFocus = SpotlightScreen::class.java.getDeclaredMethod("setInitialFocus").apply { isAccessible = true }
            repeat(2) {
                initialFocus.invoke(palette)
                check(palette.focused === quantityInput && quantityInput.isFocused)
                check(!allTab.isFocused)
            }
            val updateGhost = SpotlightScreen::class.java.getDeclaredMethod("updateGhost").apply { isAccessible = true }
            val editChanges = mutableListOf<String>()
            quantityInput.setResponder { text ->
                check(quantityInput.highlighted.isEmpty())
                updateGhost.invoke(palette)
                editChanges += text
            }
            val originalText = "a".repeat(22)
            quantityInput.value = originalText
            editChanges.clear()
            quantityInput.deleteChars(-1)
            check(quantityInput.value == originalText.dropLast(1) && editChanges == listOf(originalText.dropLast(1)))
            quantityInput.deleteWords(-1)
            check(quantityInput.value.isEmpty() && quantityInput.highlighted.isEmpty())
            quantityInput.value = "a雪b"
            quantityInput.moveCursorTo(1, false)
            quantityInput.deleteChars(1)
            check(quantityInput.value == "ab" && quantityInput.cursorPosition == 1)
            quantityInput.setHighlightPos(2)
            quantityInput.deleteChars(-1)
            check(quantityInput.value == "a" && quantityInput.highlighted.isEmpty())
            quantityInput.setResponder { }
            quantityInput.value = "replace"
            quantityInput.setResponder { if (it == "replac") quantityInput.value = "completion" }
            quantityInput.deleteChars(-1)
            check(quantityInput.value == "completion" && quantityInput.cursorPosition == "completion".length)
            check(quantityInput.highlighted.isEmpty())
            quantityInput.setResponder { }
            val actionMenu = CommandMenuScreen(palette, listOf(
                PaletteMenuAction("Copy item ID", group = "Selected result") {},
                PaletteMenuAction("Find in inventory", group = "Selected result") {},
            ))
            actionMenu.init(400, 300)
            val actionSearch = CommandMenuScreen::class.java.getDeclaredField("search").apply { isAccessible = true }
                .get(actionMenu) as net.minecraft.client.gui.components.EditBox
            check(actionMenu.focused === actionSearch && actionSearch.isFocused)
            actionSearch.value = "inventory"
            check(actionMenu.children().filterIsInstance<net.minecraft.client.gui.components.Button>().size == 1)
            actionSearch.value = "no match"
            check(actionMenu.children().filterIsInstance<net.minecraft.client.gui.components.Button>().isEmpty())
            actionMenu.keyPressed(net.minecraft.client.input.KeyEvent(com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE, 0, 0, false))
            check(actionSearch.value.isEmpty() && actionMenu.focused === actionSearch)
            check(actionMenu.children().filterIsInstance<net.minecraft.client.gui.components.Button>().size == 2)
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
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_SPACE)))
            val search = EnchantsMenuScreen::class.java.getDeclaredField("search").apply { isAccessible = true }
                .get(screen) as SpotlightEditBox
            check(screen.focused === search && search.isFocused)
            search.value = "unbreaking"
            // Headless client has no connection-backed enchantment catalog.
            @Suppress("UNCHECKED_CAST")
            val navigationRows = rowsField.get(screen) as MutableList<net.minecraft.client.gui.components.Button>
            repeat(3) { navigationRows += spotlightButton("Enchantment $it", 0, 0, 100) {} }
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_DOWN)))
            check(screen.focused === list && list.focused in rows())
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_HOME)))
            check(list.focused === rows().firstOrNull())
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_END)))
            check(list.focused === rows().lastOrNull())
            check(screen.keyPressed(key(com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE)))
            check(screen.focused === list)
        }
        println("Enchants menu: geometry, scrolling, queued focus, add shortcut, search navigation and keyboard return passed")
    }
}
