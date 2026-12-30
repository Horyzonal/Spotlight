package zone.hory.spotlight.ui

import zone.hory.spotlight.platform.ItemFacts
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractScrollArea
import net.minecraft.client.gui.components.AbstractTextAreaWidget
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.ItemStack
import java.util.Locale

internal data class FactCard(val label: String, val value: String, val light: Int? = null)

internal fun itemFactCards(value: ItemStack, blockInfo: ItemFacts.BlockInfo?, blockId: String? = null): List<FactCard> = buildList {
    if (blockInfo != null) {
        add(FactCard("Hardness", if (blockInfo.hardness < 0) "Unbreakable" else blockInfo.hardness.toString()))
        add(FactCard("Blast resistance", blockInfo.blastResistance.toString()))
        add(FactCard("Light emission", "${blockInfo.light} / 15", blockInfo.light.coerceIn(0, 15)))
        add(FactCard("Piston", blockInfo.piston.lowercase(Locale.ROOT).replace('_', ' ')))
    }
    ItemFacts.describe(value).forEach { fact ->
        val text = fact.string
        val separator = text.indexOf(": ")
        add(if (separator < 0) FactCard("Item", text) else FactCard(text.substring(0, separator), text.substring(separator + 2)))
    }
    if (blockInfo != null && blockId != null) ItemFacts.contextFacts(blockId).forEach { fact ->
        val text = fact.string
        val split = text.indexOf(": ")
        add(if (split < 0) FactCard("Assumption", text) else FactCard(text.substring(0, split), text.substring(split + 2)))
    }
}

internal fun itemFactsText(value: ItemStack, blockInfo: ItemFacts.BlockInfo?, id: String?): Component =
    Component.literal(itemFactCards(value, blockInfo, id).joinToString("\n") { "${it.label}: ${it.value}" } +
        if (id == null) "" else "\n$id")

private fun itemFactsColumns(width: Int) = if (width >= 300) 2 else 1

private fun itemFactsHeight(count: Int, width: Int): Int {
    val columns = itemFactsColumns(width)
    return 56 + ((count + columns - 1) / columns) * 40
}

internal fun itemFactsPreferredHeight(value: ItemStack, width: Int, blockId: String? = null): Int {
    val blockKey = blockId ?: (value.item as? BlockItem)?.let { BuiltInRegistries.BLOCK.getKey(it.block).toString() }
    val block = blockKey?.let(ItemFacts::block)
    return itemFactsHeight(itemFactCards(value, block, blockKey).size, width)
}

internal class ItemFactsPanel(private val font: Font, x: Int, y: Int, width: Int, height: Int) :
    AbstractTextAreaWidget(x, y, width, height, Component.empty(), AbstractScrollArea.defaultSettings(9)) {
    private var stack = ItemStack.EMPTY
    private var title = Component.empty()
    private var id = ""
    private var cards = emptyList<FactCard>()
    private var blockInfo: ItemFacts.BlockInfo? = null
    private var nextRefresh = 0L

    private fun refreshLiveFacts(force: Boolean = false) {
        val updated = itemFactCards(stack, blockInfo, id)
        if (force || updated != cards) {
            cards = updated
            setMessage(Component.empty().append(title).append(". ").append(cards.joinToString("\n") { "${it.label}: ${it.value}" }).append("\n$id"))
        }
    }
    private val columns get() = itemFactsColumns(width)
    val preferredHeight get() = itemFactsHeight(cards.size, width)
    private val cardWidth get() = ((width - 22 - (columns - 1) * 6) / columns).coerceAtLeast(1)
    private val cardHeight = 40

    fun select(value: ItemStack, blockId: String? = null) {
        stack = value
        val blockKey = blockId ?: (value.item as? BlockItem)?.let { BuiltInRegistries.BLOCK.getKey(it.block).toString() }
        val block = blockKey?.let(ItemFacts::block)
        blockInfo = block
        nextRefresh = System.nanoTime() + 250_000_000L
        id = blockKey ?: if (value.isEmpty) "" else BuiltInRegistries.ITEM.getKey(value.item).toString()
        title = if (value.isEmpty) block?.block?.name?.copy() ?: Component.empty() else value.hoverName.copy()
        refreshLiveFacts(force = true)
        visible = !value.isEmpty || block != null

        setScrollAmount(0.0)
    }

    override fun updateWidgetNarration(output: net.minecraft.client.gui.narration.NarrationElementOutput) {
        output.add(net.minecraft.client.gui.narration.NarratedElementType.TITLE, message)
    }

    override fun getInnerHeight(): Int = preferredHeight - 8

    private fun clipped(text: String, available: Int): String {
        if (available <= 0) return ""
        return if (font.width(text) <= available) text else font.plainSubstrByWidth(text, (available - font.width("…")).coerceAtLeast(0)) + "…"
    }

    override fun extractContents(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        if (blockInfo != null && System.nanoTime() >= nextRefresh) {
            nextRefresh = System.nanoTime() + 250_000_000L
            refreshLiveFacts()
        }
        val x = innerLeft
        val y = innerTop
        val textColor = SpotlightTheme.color(0xFFF2F5FC)
        val muted = SpotlightTheme.color(0xFF9DADC3)
        val accent = SpotlightTheme.color(0xFF81B8FF)
        if (!stack.isEmpty) {
            val pose = graphics.pose()
            pose.pushMatrix()
            pose.translate(x.toFloat(), (y + 2).toFloat())
            pose.scale(2f, 2f)
            graphics.item(stack, 0, 0)
            pose.popMatrix()
        }
        val headerX = x + if (stack.isEmpty) 0 else 40
        val headerWidth = (width - (headerX - this.x) - 16).coerceAtLeast(0)
        graphics.themeText(font, clipped(title.string, headerWidth), headerX, y + 2, textColor)
        graphics.themeText(font, clipped(id, headerWidth), headerX, y + 14, muted)
        graphics.themeText(font, if (stack.item is BlockItem || stack.isEmpty) "BLOCK · default state" else "ITEM FACTS", headerX, y + 26, accent)
        cards.forEachIndexed { index, card ->
            val cx = x + index % columns * (cardWidth + 6)
            val cy = y + 42 + index / columns * cardHeight
            graphics.fill(cx, cy, cx + cardWidth, cy + 36, SpotlightTheme.color(0xFF1A2637))
            graphics.fill(cx, cy, cx + 2, cy + 36, accent)
            graphics.themeText(font, clipped(card.label, cardWidth - 12), cx + 6, cy + 4, muted)
            graphics.themeText(font, clipped(card.value, cardWidth - 12), cx + 6, cy + 16, textColor)
            card.light?.let { level ->
                val barWidth = (cardWidth - 12).coerceAtLeast(0)
                for (segment in 0 until 15) {
                    val start = cx + 6 + segment * barWidth / 15
                    val end = cx + 6 + (segment + 1) * barWidth / 15 - 1
                    if (end > start) graphics.fill(start, cy + 28, end, cy + 31,
                        if (segment < level) SpotlightTheme.color(0xFFFFD166) else SpotlightTheme.color(0xFF344154))
                }
            }
        }
    }

    override fun extractBackground(graphics: GuiGraphicsExtractor) {
        graphics.fill(x, y, right, bottom, SpotlightTheme.color(0xFA101722))
        graphics.outline(x, y, width, height, SpotlightTheme.color(0xFF415877))
    }
}

internal class ItemDetailsScreen(private val parent: Screen, private val stack: ItemStack, private val blockId: String? = null) :
    Screen(Component.literal("Item details")) {
    override fun isPauseScreen() = false

    override fun init() {
        val panelWidth = minOf(480, (width - 16).coerceAtLeast(1))
        val panelHeight = (height - 56).coerceAtLeast(1)
        val panel = addRenderableWidget(ItemFactsPanel(font, (width - panelWidth) / 2, 8, panelWidth, panelHeight))
        panel.select(stack, blockId)
        addRenderableWidget(spotlightButton("Back", (width - minOf(120, panelWidth)) / 2,
            height - 28, minOf(120, panelWidth)) { onClose() })
        setInitialFocus(panel)
    }

    override fun onClose() { minecraft.gui.setScreen(parent) }
}
