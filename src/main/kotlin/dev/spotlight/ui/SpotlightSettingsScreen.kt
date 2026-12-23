package dev.spotlight.ui

import dev.spotlight.platform.Spotlight
import dev.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen

class SpotlightSettingsScreen(private val parent: Screen?, private val focusSetting: String? = null) : Screen(catalogText("Spotlight settings")) {
    private var error: String? = Spotlight.spotlightSettingsError

    override fun init() {
        val w = minOf(360, (width - 20).coerceAtLeast(1))
        val x = (width - w) / 2
        val y = maxOf(24, (height - 264) / 2)
        val settings = Spotlight.spotlightSettings
        val toggle = addRenderableWidget(catalogButton(label(), x, y, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }
                    .setReplaceCommandKey(!settings.replaceCommandKey)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        toggle.active = settings != null
        toggle.setTooltip(Tooltip.create(catalogText("Use Minecraft's configured command key (default /) to open Spotlight with / pretyped. Off keeps vanilla command chat.")))
        val animationsToggle = addRenderableWidget(catalogButton(animationsLabel(), x, y + 26, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }
                    .setAnimations(!settings.animations)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        animationsToggle.active = settings != null
        animationsToggle.setTooltip(Tooltip.create(catalogText("Menu, toast, and hover animations. OFF makes everything appear instantly.")))
        val closeKeyToggle = addRenderableWidget(catalogButton("Press open key again to close: ${if (settings?.closeOnOpenKey != false) "ON" else "OFF"}", x, y + 52, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setCloseOnOpenKey(!settings.closeOnOpenKey)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        closeKeyToggle.active = settings != null
        closeKeyToggle.setTooltip(Tooltip.create(catalogText("After opening Spotlight with its keybind, press that key again to close. Once you start typing, it becomes normal text. OFF always types normally.")))
        val gridToggle = addRenderableWidget(catalogButton("Three-column grid: ${if (settings?.gridMode == true) "ON" else "OFF"}", x, y + 78, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setGridMode(!settings.gridMode)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        gridToggle.active = settings != null
        gridToggle.setTooltip(Tooltip.create(catalogText("Replace the result list with three columns of rectangular cards. Arrow keys navigate the grid.")))
        val macroToggle = addRenderableWidget(catalogButton("Run argument-free macros immediately: ${if (settings?.autoRunArgumentFreeMacros == true) "ON" else "OFF"}", x, y + 104, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setAutoRunArgumentFreeMacros(!settings.autoRunArgumentFreeMacros)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        macroToggle.active = settings != null
        macroToggle.setTooltip(Tooltip.create(catalogText("ON runs macros without arguments immediately. OFF previews them and requires Run.")))
        val retainToggle = addRenderableWidget(catalogButton("Retain chat history per server: ${if (settings?.retainChatHistory == true) "ON" else "OFF"}", x, y + 130, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRetainChatHistory(!settings.retainChatHistory)
                if (!settings.retainChatHistory) dev.spotlight.platform.ChatHistory.clearRetained()
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        retainToggle.active = settings != null
        retainToggle.setTooltip(Tooltip.create(catalogText("Keeps decrypted chat in memory per server until Minecraft closes. OFF clears it on disconnect.")))
        val clipboardToggle = addRenderableWidget(catalogButton("Retain Spotlight clipboard history: ${if (settings?.retainClipboardHistory == true) "ON" else "OFF"}", x, y + 156, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRetainClipboardHistory(!settings.retainClipboardHistory)
                if (!settings.retainClipboardHistory) dev.spotlight.platform.SpotlightClipboard.history().clear()
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        clipboardToggle.active = settings != null
        clipboardToggle.setTooltip(Tooltip.create(catalogText("Stores only values copied through Spotlight. Never reads external clipboard contents. OFF deletes saved history.")))
        val recommendationsToggle = addRenderableWidget(catalogButton("Context recommendations: ${if (settings?.recommendations != false) "ON" else "OFF"}", x, y + 182, w) {
            try {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRecommendations(!settings.recommendations)
                error = null
            } catch (failure: Exception) {
                error = "Cannot save Spotlight settings: ${failure.message}"
                notifySpotlight(error!!)
            }
            rebuildWidgets()
        })
        recommendationsToggle.active = settings != null
        recommendationsToggle.setTooltip(Tooltip.create(catalogText("Recommend commands based on your current context when the search is empty.")))
        addRenderableWidget(catalogButton("Back", x, y + 208, w) { onClose() })
        setInitialFocus(when (focusSetting) {
            "animations" -> animationsToggle
            "close_key" -> closeKeyToggle
            "grid" -> gridToggle
            "macros" -> macroToggle
            "chat_history" -> retainToggle
            "clipboard_history" -> clipboardToggle
            "recommendations" -> recommendationsToggle
            else -> toggle
        })
    }

    private fun label() = "Replace command key: ${if (Spotlight.spotlightSettings?.replaceCommandKey == true) "ON" else "OFF"}"
    private fun animationsLabel() = "Animations: ${if (Spotlight.spotlightSettings?.animations != false) "ON" else "OFF"}"

    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        if (!rendering) super.renderBackground(graphics, mouseX, mouseY, delta)
    }

    private var rendering = false

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        renderBackground(graphics, mouseX, mouseY, delta)
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        val y = maxOf(24, (height - 264) / 2)
        graphics.themeText(font, catalogText(title), maxOf(10, (width - font.width(title)) / 2), y - 24, SpotlightTheme.color(0xFFF2F5FC))
        error?.let { graphics.themeText(font, catalogClip(font, it, (width - 20).coerceAtLeast(0)), 10, y + 234, SpotlightTheme.color(0xFFFFB4A9)) }
        rendering = true
        try { super.render(graphics, mouseX, mouseY, delta) } finally { rendering = false; menuEnd(graphics) }
    }
}
