package zone.hory.spotlight.ui

import zone.hory.spotlight.core.ThemeColor
import zone.hory.spotlight.platform.BLOCK_DROP_TRIALS
import zone.hory.spotlight.platform.BlockDrops
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractTextAreaWidget
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.item.ItemStack

class BlockDropsScreen(private val parent: Screen, private val blockId: String) : Screen(catalogText("Block drops")) {
    private fun color(token: ThemeColor) = SpotlightTheme.color(token.defaultArgb)
    override fun isPauseScreen() = false
    override fun onClose() { minecraft.gui.setScreen(parent) }

    override fun init() {
        val panelWidth = minOf(760, (width - 16).coerceAtLeast(1))
        val left = (width - panelWidth) / 2
        val result = BlockDrops.preview(blockId)
        val rows = mutableListOf<Pair<String, ItemStack>>()
        fun text(value: String) { rows += value to ItemStack.EMPTY }
        text("Bundled vanilla data only; server datapacks / overrides unverified.")
        text("$BLOCK_DROP_TRIALS deterministic samples per mode. Observed counts, NOT exact ranges or chances.")
        text("Assumes suitable tool; Silk Touch I / Fortune I–III; no explosion.")
        text("No player, block entity contents, XP, world changes or chunk access.")
        text("State-dependent / server-only rules unsupported. Rare drops may be missed.")
        if (result.unavailable != null) text(result.unavailable)
        result.samples.forEach { sample ->
            text(sample.mode)
            if (sample.drops.isEmpty()) text("No items observed in samples")
            sample.drops.forEach { drop ->
                val id = Identifier.parse(drop.id)
                val stack = if (BuiltInRegistries.ITEM.containsKey(id)) ItemStack(BuiltInRegistries.ITEM.getValue(id)!!) else ItemStack.EMPTY
                rows += "${if (stack.isEmpty) drop.id else stack.hoverName.string} · ${drop.min}–${drop.max} observed · ${drop.id}" to stack
            }
        }
        val body = rows.flatMap { (text, stack) ->
            font.split(catalogText(text), (panelWidth - 40).coerceAtLeast(1)).mapIndexed { i, line -> line to if (i == 0) stack else ItemStack.EMPTY }
        }
        val narration = catalogText(rows.joinToString("\n") { it.first })
        val details = addRenderableWidget(object : AbstractTextAreaWidget(left, 38, panelWidth,
            (height - 70).coerceAtLeast(1), narration, defaultSettings(6)) {
            override fun getInnerHeight() = body.size * 22
            override fun extractContents(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
                body.forEachIndexed { i, (line, stack) ->
                    val y = innerTop + i * 22
                    g.fill(innerLeft, y, innerLeft + (panelWidth - 16).coerceAtLeast(1), y + 21, color(ThemeColor.PANEL_BACKGROUND))
                    if (!stack.isEmpty) g.item(stack, innerLeft + 2, y + 2)
                    g.themeText(font, line, innerLeft + 22, y + 6, color(ThemeColor.TEXT))
                    if (!stack.isEmpty && mouseX in innerLeft..innerLeft + 20 && mouseY in y..y + 21)
                        g.setTooltipForNextFrame(font, stack, mouseX, mouseY)
                }
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        })
        addRenderableWidget(catalogButton("Back (Esc)", left, (height - 26).coerceAtLeast(0), minOf(110, panelWidth)) { onClose() })
        setInitialFocus(details)
    }

    override fun extractRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, color(ThemeColor.SCREEN_BACKGROUND))
        menuBegin(g)
        g.themeText(font, catalogClip(font, "Block drops · $blockId · read only", (width - 16).coerceAtLeast(0)), 8, 14, color(ThemeColor.TEXT))
        super.extractRenderState(g, mouseX, mouseY, delta)
        menuEnd(g)
    }
}
