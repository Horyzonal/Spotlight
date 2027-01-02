package zone.hory.spotlight.ui

import com.mojang.blaze3d.Blaze3D
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.network.chat.Component
import net.minecraft.util.Util
import java.net.URI

private fun Util.OS.openUri(uri: URI) = Blaze3D.openUri(uri)

internal fun confirmSpotlightLink(parent: Screen?, uri: URI) {
    require((uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
        uri.host != null && uri.rawUserInfo == null) { "Only HTTP(S) links with a host and no credentials are allowed" }
    val client = Minecraft.getInstance()
    client.gui.setScreen(ConfirmSpotlightScreen(
        parent,
        "Open external link",
        "$uri\n\nSecurity warning: Only open links you trust. External websites may be unsafe. Never share passwords or personal information.",
        "Open link",
    ) { Util.getPlatform().openUri(uri) })
}

internal object ConfirmSpotlightLinkCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        for (url in listOf(
            "file:///etc/passwd", "javascript:alert(1)", "ftp://example.com/", "/relative", "//example.com/",
            "https:/missing-host", "https://bad_host/", "https://user:password@example.com/", "https://@example.com/",
        )) {
            check(runCatching { confirmSpotlightLink(null, URI.create(url)) }.exceptionOrNull() is IllegalArgumentException) {
                "Unsafe link was not rejected before accessing Minecraft: $url"
            }
        }
        println("Spotlight link validation checks passed")
    }
}

internal class ConfirmSpotlightScreen(
    private val parent: Screen?,
    question: String,
    private val explanation: String,
    private val confirmLabel: String = "Delete",
    private val confirm: () -> Unit,
) : Screen(Component.literal(question)) {
    private var left = 0
    private var top = 0
    private var panelWidth = 1
    private var panelHeight = 1
    private var completed = false
    private var lines = emptyList<net.minecraft.util.FormattedCharSequence>()
    private var hints = emptyList<net.minecraft.util.FormattedCharSequence>()

    override fun isPauseScreen() = false

    override fun init() {
        panelWidth = minOf(SpotlightTheme.metric("layout.confirmWidth", 420, 160), (width - 16).coerceAtLeast(1))
        val textWidth = (panelWidth - 20).coerceAtLeast(1)
        lines = font.split(Component.literal("${title.string}\n\n$explanation"), textWidth)
        hints = font.split(Component.literal("Tab Focus · Enter Press focused button · ${primaryModifierLabel}+Enter $confirmLabel · Esc Cancel"), textWidth)
        panelHeight = minOf(height, 60 + (lines.size + hints.size) * font.lineHeight)
        left = (width - panelWidth) / 2
        top = (height - panelHeight) / 2
        val buttonWidth = ((panelWidth - 24) / 2).coerceAtLeast(1)
        val buttonY = top + panelHeight - 30 - hints.size * font.lineHeight
        val cancel = addRenderableWidget(spotlightButton("Cancel", left + 10, buttonY, buttonWidth) { onClose() })
        addRenderableWidget(spotlightButton(confirmLabel, left + 14 + buttonWidth, buttonY, buttonWidth) { finish(true) })
        setInitialFocus(cancel)
    }

    private fun finish(confirmed: Boolean) {
        if (completed) return
        completed = true
        minecraft.gui.setScreen(parent)
        if (confirmed) confirm()
    }

    override fun onClose() { finish(false) }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.isEscape) { onClose(); return true }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) &&
            primaryModifier(event) && !event.hasAltDown() && !event.hasShiftDown()) {
            finish(true)
            return true
        }
        return super.keyPressed(event)
    }

    override fun getNarrationMessage(): Component = Component.literal("${title.string}. $explanation. Cancel selected by default. ${primaryModifierLabel}+Enter confirms $confirmLabel. Escape cancels.")

    override fun extractBackground(graphics: GuiGraphicsExtractor) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0x99060A12))
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        menuBegin(graphics)
        graphics.fill(left, top, left + panelWidth, top + panelHeight, SpotlightTheme.color(0xFA101722))
        graphics.outline(left, top, panelWidth, panelHeight, SpotlightTheme.color(0xFF415877))
        val textBottom = top + panelHeight - 36 - hints.size * font.lineHeight
        graphics.enableScissor(left + 4, top + 4, left + panelWidth - 4, textBottom.coerceAtLeast(top + 4))
        lines.forEachIndexed { index, line ->
            graphics.themeText(font, line, left + 10, top + 10 + index * font.lineHeight, SpotlightTheme.color(0xFFF2F5FC))
        }
        graphics.disableScissor()
        super.extractRenderState(graphics)
        hints.forEachIndexed { index, line ->
            graphics.themeText(font, line, left + 10, top + panelHeight - 5 - (hints.size - index) * font.lineHeight, SpotlightTheme.color(0xFF9DADC3))
        }
        menuEnd(graphics)
    }
}
