package zone.hory.spotlight.ui

import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics

import net.minecraft.client.gui.components.AbstractWidget
import kotlin.math.roundToInt
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen

class SpotlightSettingsScreen(private val parent: Screen?, private val focusSetting: String? = null) : Screen(catalogText("Spotlight settings")) {
    private var error: String? = Spotlight.spotlightSettingsError
    private var scroll = 0
    private var maxScroll = 0
    private var contentTop = 28
    private var contentBottom = 200
    private val rows = mutableListOf<AbstractWidget>()
    private val rowStep = 26

    override fun init() {
        rows.clear()
        val w = minOf(360, (width - 20).coerceAtLeast(1))
        val x = (width - w) / 2
        val settings = Spotlight.spotlightSettings
        val defs = listOf(
            Triple("replace_key", "Replace command key: ${if (settings?.replaceCommandKey == true) "ON" else "OFF"}",
                "Use Minecraft's configured command key (default /) to open Spotlight with / pretyped. OFF keeps vanilla command chat.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setReplaceCommandKey(!settings.replaceCommandKey)
            },
            Triple("animations", "Animations: ${if (settings?.animations != false) "ON" else "OFF"}",
                "Menu, toast, and hover animations. OFF makes everything appear instantly.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setAnimations(!settings.animations)
            },
            Triple("close_key", "Press open key again to close: ${if (settings?.closeOnOpenKey != false) "ON" else "OFF"}",
                "After opening Spotlight with its keybind, press that key again to close. Once you start typing, it becomes normal text. OFF always types normally.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setCloseOnOpenKey(!settings.closeOnOpenKey)
            },
            Triple("grid", "Three-column grid: ${if (settings?.gridMode == true) "ON" else "OFF"}",
                "Replace the result list with three columns of rectangular cards. Arrow keys navigate the grid.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setGridMode(!settings.gridMode)
            },
            Triple("side_preview", "Side preview: ${if (settings?.sidePreview == true) "ON" else "OFF"}",
                "Show selected-result details beside Spotlight when the window is wide enough.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setSidePreview(!settings.sidePreview)
            },
            Triple("macros", "Run argument-free macros immediately: ${if (settings?.autoRunArgumentFreeMacros == true) "ON" else "OFF"}",
                "ON runs macros without arguments immediately. OFF previews them and requires Run.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setAutoRunArgumentFreeMacros(!settings.autoRunArgumentFreeMacros)
            },
            Triple("chat_history", "Retain chat history per server: ${if (settings?.retainChatHistory == true) "ON" else "OFF"}",
                "Keeps decrypted chat in memory per server until Minecraft closes. OFF clears it on disconnect.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRetainChatHistory(!settings.retainChatHistory)
                if (!settings.retainChatHistory) zone.hory.spotlight.platform.ChatHistory.clearRetained()
            },
            Triple("clipboard_history", "Retain Spotlight clipboard history: ${if (settings?.retainClipboardHistory == true) "ON" else "OFF"}",
                "Stores only values copied through Spotlight. Never reads external clipboard contents. OFF deletes saved history.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRetainClipboardHistory(!settings.retainClipboardHistory)
                if (!settings.retainClipboardHistory) zone.hory.spotlight.platform.SpotlightClipboard.history().clear()
            },
            Triple("recommendations", "Context recommendations: ${if (settings?.recommendations != false) "ON" else "OFF"}",
                "Recommend commands based on your current context when the search is empty.") to {
                requireNotNull(settings) { "Spotlight settings unavailable" }.setRecommendations(!settings.recommendations)
            },
        )
        val totalRows = defs.size + 3
        val totalHeight = totalRows * rowStep - 6
        val reservedBottom = if (error != null) 42 else 28
        contentTop = maxOf(28, (height - reservedBottom - totalHeight) / 2)
        contentBottom = (height - reservedBottom).coerceAtLeast(contentTop + 22)
        val viewport = (contentBottom - contentTop).coerceAtLeast(1)
        maxScroll = (totalHeight - viewport).coerceAtLeast(0)
        scroll = scroll.coerceIn(0, maxScroll)

        var focusTarget: AbstractWidget? = null
        defs.forEachIndexed { index, (meta, action) ->
            val (key, label, tooltip) = meta
            val button = addRenderableWidget(catalogButton(label, x, contentTop + index * rowStep - scroll, w) {
                try {
                    action()
                    error = null
                } catch (failure: Exception) {
                    error = "Cannot save Spotlight settings: ${failure.message}"
                    notifySpotlight(error!!)
                }
                rebuildWidgets()
            })
            button.active = settings != null
            button.setTooltip(Tooltip.create(catalogText(tooltip)))
            rows += button
            if (focusSetting == key) focusTarget = button
        }
        fun slider(key: String, label: String, initial: Int, save: (Int) -> Unit) {
            val slider = object : SpotlightSlider(x, contentTop + rows.size * rowStep - scroll, w, 20,
                catalogText("$label: $initial%"), (initial - 50) / 150.0) {
                private var saved = initial
                private val percent get() = 50 + (value * 150).roundToInt()
                override fun updateMessage() = setMessage(catalogText("$label: $percent%"))
                override fun applyValue() {}
                private fun commit() {
                    if (percent == saved) return
                    try {
                        save(percent)
                        saved = percent
                        error = null
                    } catch (failure: Exception) {
                        value = (saved - 50) / 150.0
                        updateMessage()
                        error = "Cannot save Spotlight settings: ${failure.message}"
                        notifySpotlight(error!!)
                    }
                }
                override fun onRelease(mouseX: Double, mouseY: Double) {
                    super.onRelease(mouseX, mouseY)
                    commit()
                }
                override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean =
                    super.keyPressed(KeyEvent(keyCode, scanCode, modifiers).key(), KeyEvent(keyCode, scanCode, modifiers).scancode(), KeyEvent(keyCode, scanCode, modifiers).modifiers()).also { commit() }
            }
            slider.active = settings != null
            rows += addRenderableWidget(slider)
            if (focusSetting == key) focusTarget = slider
        }
        slider("palette_size", "Palette size", settings?.paletteSize ?: 100) { settings?.setPaletteSize(it) }
        slider("animation_speed", "Animation speed", settings?.animationSpeed ?: 100) { settings?.setAnimationSpeed(it) }
        val back = addRenderableWidget(catalogButton("Back · Esc", x, contentTop + rows.size * rowStep - scroll, w) { onClose() })
        rows += back
        val initial = focusTarget ?: rows.first()
        ensureVisible(rows.indexOf(initial))
        setInitialFocus(initial)
    }

    private fun ensureVisible(index: Int) {
        if (index !in rows.indices) return
        val top = index * rowStep
        val bottom = top + 20
        val viewport = (contentBottom - contentTop).coerceAtLeast(1)
        val next = when {
            top < scroll -> top
            bottom > scroll + viewport -> bottom - viewport
            else -> scroll
        }.coerceIn(0, maxScroll)
        if (next != scroll) {
            scroll = next
            layoutRows()
        }
    }

    private fun layoutRows() {
        rows.forEachIndexed { index, button ->
            val y = contentTop + index * rowStep - scroll
            button.y = y
            button.visible = y + button.height > contentTop && y < contentBottom
        }
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (maxScroll > 0 && vertical != 0.0) {
            setFocused(null)
            scroll = (scroll - (vertical * rowStep).toInt()).coerceIn(0, maxScroll)
            layoutRows()
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    }

    override fun tick() {
        super.tick()
        val focusedIndex = rows.indexOfFirst { it.isFocused }
        if (focusedIndex >= 0) ensureVisible(focusedIndex)
    }

    override fun onClose() { minecraft!!.setScreen(parent) }

    private var rendering = false

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        if (!rendering) super.renderBackground(graphics, mouseX, mouseY, delta)
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        renderBackground(graphics, mouseX, mouseY, delta)
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        layoutRows()
        graphics.themeText(font, catalogText(title), maxOf(10, (width - font.width(title)) / 2), maxOf(8, contentTop - 20), SpotlightTheme.color(0xFFF2F5FC))
        graphics.enableScissor(0, contentTop, width, contentBottom)
        rendering = true
        try { super.render(graphics, mouseX, mouseY, delta) } finally { rendering = false; graphics.disableScissor() }
        if (maxScroll > 0) {
            val track = (contentBottom - contentTop).coerceAtLeast(1)
            val totalHeight = rows.size * rowStep - 6
            val thumb = (track * track / totalHeight).coerceAtLeast(8).coerceAtMost(track)
            val thumbY = contentTop + (track - thumb) * scroll / maxScroll
            val barX = minOf(width - 6, (width + minOf(360, (width - 20).coerceAtLeast(1))) / 2 + 4)
            graphics.fill(barX, contentTop, barX + 2, contentBottom, SpotlightTheme.color(0xFF243146))
            graphics.fill(barX, thumbY, barX + 2, thumbY + thumb, SpotlightTheme.color(0xFF81B8FF))
        }
        error?.let { graphics.themeText(font, catalogClip(font, it, (width - 20).coerceAtLeast(0)), 10, height - 30, SpotlightTheme.color(0xFFFFB4A9)) }
        catalogHints(graphics, font, width, height, "Tab / ↑↓ Navigate · Enter Select · ←→ Adjust · Esc Back")
        menuEnd(graphics)
    }
}
