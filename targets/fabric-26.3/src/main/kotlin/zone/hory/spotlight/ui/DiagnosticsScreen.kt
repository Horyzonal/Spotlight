package zone.hory.spotlight.ui

import zone.hory.spotlight.platform.SpotlightClipboard
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.screens.Screen

internal class DiagnosticsScreen(private val parent: Screen?, heading: String, private val snapshot: () -> String) : Screen(catalogText(heading)) {
    private lateinit var body: FittingMultiLineTextWidget
    private var text = ""
    override fun isPauseScreen() = false
    override fun onClose() { minecraft.gui.setScreen(parent) }
    override fun init() {
        val panelWidth = minOf(640, (width - 16).coerceAtLeast(1))
        val left = (width - panelWidth) / 2
        body = addRenderableWidget(catalogDetails(left, 30, panelWidth, (height - 66).coerceAtLeast(1), catalogText(""), font))
        val third = panelWidth / 3
        addRenderableWidget(catalogButton("Refresh", left, height - 28, (third - 2).coerceAtLeast(1)) { refresh() })
        addRenderableWidget(catalogButton("Copy", left + third, height - 28, (third - 2).coerceAtLeast(1)) {
            SpotlightClipboard.copy(text); notifySpotlight("Diagnostic snapshot copied")
        })
        addRenderableWidget(catalogButton("Back", left + third * 2, height - 28, (panelWidth - third * 2).coerceAtLeast(1)) { onClose() })
        refresh()
        setInitialFocus(body)
    }
    private fun refresh() {
        text = try { snapshot() } catch (_: Exception) { "Snapshot unavailable; see local log. No private data included." }
        body.message = catalogText(text)
    }
    override fun extractRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        super.extractRenderState(g, mouseX, mouseY, delta)
        g.themeText(font, catalogClip(font, title.string, (width - 16).coerceAtLeast(1)), 8, 10, SpotlightTheme.color(0xFFF2F5FC))
        menuEnd(g)
    }
}
