package zone.hory.spotlight.ui

import zone.hory.spotlight.core.HotkeyAction
import zone.hory.spotlight.core.HotkeyContext
import zone.hory.spotlight.core.HotkeySettings
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal class HotkeyCaptureScreen(
    private val parent: Screen,
    title: String,
    private val current: String,
    initialSettings: HotkeySettings = HotkeySettings.DEFAULT,
    private val submit: (String, HotkeySettings) -> Unit,
) : Screen(catalogText(title)) {
    private var chord = current
    private var options = initialSettings
    private var recording = current.isEmpty()
    private var preview = ""
    private var error: String? = null
    private var warning: String? = null
    private var savedOrCleared = false
    private var scroll = 0
    private var maxScroll = 0
    private var contentTop = 28
    private var contentBottom = 200
    private val panelWidgets = mutableListOf<Button>()
    private val widgetOffsets = mutableListOf<Int>()
    private val recordHeight = 28
    private val rowStep = 24
    private val totalHeight = recordHeight + 10 + 5 * rowStep

    override fun isPauseScreen() = false

    override fun init() {
        panelWidgets.clear()
        widgetOffsets.clear()
        val w = minOf(SpotlightTheme.metric("promptWidth", 440, 160, 4096), (width - 20).coerceAtLeast(1))
        val x = (width - w) / 2
        val half = ((w - 4) / 2).coerceAtLeast(1)
        contentTop = maxOf(34, (height - 44 - totalHeight) / 2)
        contentBottom = (height - 44).coerceAtLeast(contentTop + recordHeight)
        val viewport = (contentBottom - contentTop).coerceAtLeast(1)
        maxScroll = (totalHeight - viewport).coerceAtLeast(0)
        scroll = scroll.coerceIn(0, maxScroll)

        updateWarning()

        fun addAt(offsetY: Int, widget: Button, tooltip: String? = null): Button {
            widget.y = contentTop + offsetY - scroll
            if (tooltip != null) widget.setTooltip(Tooltip.create(catalogText(tooltip)))
            panelWidgets += widget
            widgetOffsets += offsetY
            return addRenderableWidget(widget)
        }

        val recordLabel = when {
            recording && preview.isNotEmpty() -> "Recording: ${displayChord(preview)}…"
            recording -> "Press a key combo… (Esc cancels)"
            chord.isEmpty() -> "Keybind: None  ·  Click to record"
            else -> "Keybind: ${displayChord(chord)}  ·  Click to rebind"
        }
        val recordBtn = addAt(0, object : Button(
            x, 0, w, recordHeight,
            catalogText(recordLabel),
            OnPress {
                recording = !recording
                preview = ""
                error = null
                rebuildWidgets()
            },
            CreateNarration { it.get() },
        ) {
            override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                val activeHover = active && (isHovered || isFocused)
                val bg = SpotlightTheme.color(when {
                    recording -> 0xFF293F5B
                    activeHover -> 0xFF2B3F59
                    else -> 0xFF22334B
                })
                val border = SpotlightTheme.color(when {
                    recording || activeHover -> 0xFF81B8FF
                    chord.isEmpty() -> 0xFFE0AA85
                    else -> 0xFF81B8FF
                })
                graphics.fill(this.x, this.y, right, bottom, bg)
                graphics.renderOutline(this.x, this.y, this.width, this.height, border)
                graphics.fill(this.x, this.y, this.x + 3, bottom, border)
                graphics.fill(right - 3, this.y, right, bottom, border)
                val f = Minecraft.getInstance().font
                val boldLabel = catalogText(Component.literal(recordLabel).withStyle { it.withBold(true) })
                graphics.enableScissor(this.x + 4, this.y, right - 4, bottom)
                graphics.themeText(
                    f,
                    boldLabel,
                    this.x + (this.width - f.width(boldLabel)) / 2,
                    this.y + (this.height - f.lineHeight) / 2,
                    SpotlightTheme.color(0xFFF2F5FC),
                )
                graphics.disableScissor()
            }
        }, "Primary keybind setting. Click to record a new key or combination; pressing any non-modifier key binds it.")

        val optionsStart = recordHeight + 10
        val actionBtn = addAt(optionsStart, catalogButton("Activate on: ${options.activateOn.label}", x, 0, w) {
            val next = HotkeyAction.entries[(options.activateOn.ordinal + 1) % HotkeyAction.entries.size]
            options = options.copy(activateOn = next)
            rebuildWidgets()
        }, "Press: fires when pressed. Release: fires when released. Both: fires on press and release.")

        addAt(optionsStart + rowStep, catalogButton("Context: ${options.context.label}", x, 0, w) {
            val next = HotkeyContext.entries[(options.context.ordinal + 1) % HotkeyContext.entries.size]
            options = options.copy(context = next)
            rebuildWidgets()
        }, "In-game: active during gameplay only. Menu: active inside screens only. Both: active in-game and in menus.")

        addAt(optionsStart + rowStep * 2, catalogButton("Allow extra keys: ${onOff(options.allowExtraKeys)}", x, 0, w) {
            options = options.copy(allowExtraKeys = !options.allowExtraKeys)
            rebuildWidgets()
        }, "ON lets you hold extra keys (e.g. walking with W) while activating the hotkey. OFF requires an exact key match.")

        val isCombo = '+' in chord
        val orderBtn = addAt(optionsStart + rowStep * 3, catalogButton(
            if (isCombo) "Order sensitive: ${onOff(options.orderSensitive)}" else "Order sensitive: N/A (single key)",
            x, 0, w,
        ) {
            options = options.copy(orderSensitive = !options.orderSensitive)
            rebuildWidgets()
        }, "For multi-key combinations: ON requires pressing keys in chord order (modifiers before the main key). OFF accepts any order.")
        orderBtn.active = isCombo

        addAt(optionsStart + rowStep * 4, catalogButton("Reset options", x, 0, half) {
            options = HotkeySettings.DEFAULT
            rebuildWidgets()
        }, "Restore default hotkey settings without changing the key binding.")
        val clearBtn = addAt(optionsStart + rowStep * 4, catalogButton("Clear binding", x + half + 4, 0, w - half - 4) {
            persistAndClose("", HotkeySettings.DEFAULT)
        })
        clearBtn.active = current.isNotEmpty() || chord.isNotEmpty()

        val footerY = height - 38
        addRenderableWidget(catalogButton("Done · Esc", x, footerY, w) { onClose() })

        layoutRows()
        if (!recording) setInitialFocus(actionBtn) else setInitialFocus(recordBtn)
    }

    private fun layoutRows() {
        panelWidgets.forEachIndexed { index, widget ->
            val y = contentTop + widgetOffsets[index] - scroll
            widget.y = y
            widget.visible = y + widget.height > contentTop && y < contentBottom
        }
    }

    private fun updateWarning() {
        warning = when {
            chord.isEmpty() -> null
            chord in setOf("W", "A", "S", "D", "E", "T", "SPACE") ->
                "Warning: $chord conflicts with default gameplay controls."
            else -> null
        }
    }

    private fun persistAndClose(value: String, settings: HotkeySettings) {
        if (savedOrCleared) {
            minecraft!!.setScreen(parent)
            return
        }
        try {
            submit(value, settings)
            savedOrCleared = true
            if (minecraft!!.screen === this) minecraft!!.setScreen(parent)
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
            triggerImmediateNarration(true)
        }
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (recording) {
            if (event.isEscape && HotkeyCapture.hasNoModifiers(event.modifiers())) {
                recording = false
                preview = ""
                rebuildWidgets()
                return true
            }
            if (event.key() in modifierCodes) {
                preview = modifierNames(event.modifiers()).joinToString("+")
                rebuildWidgets()
                return true
            }
            val name = keyName(event.key()) ?: return true
            chord = (modifierNames(event.modifiers()) + name).joinToString("+")
            recording = false
            preview = ""
            error = null
            updateWarning()
            rebuildWidgets()
            return true
        }
        if (event.isEscape) { onClose(); return true }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun keyReleased(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (recording && event.key() in modifierCodes) {
            val remaining = event.modifiers() and HotkeyCapture.modifierBit(event.key()).inv()
            preview = modifierNames(remaining).joinToString("+")
            rebuildWidgets()
            return true
        }
        return super.keyReleased(event.key(), event.scancode(), event.modifiers())
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (maxScroll > 0 && vertical != 0.0) {
            scroll = (scroll - (vertical * rowStep).toInt()).coerceIn(0, maxScroll)
            layoutRows()
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    }

    override fun onClose() {
        persistAndClose(chord, options)
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        layoutRows()
        val titleText = catalogText(title)
        graphics.themeText(font, titleText, maxOf(10, (width - font.width(titleText)) / 2), maxOf(8, contentTop - 22), SpotlightTheme.color(0xFFF2F5FC))
        val statusText = error ?: warning
        if (statusText != null) {
            val statusColor = SpotlightTheme.color(if (error != null) 0xFFFFB4A9 else 0xFFFFC0A0)
            graphics.themeText(font, catalogClip(font, statusText, (width - 20).coerceAtLeast(0)),
                maxOf(10, (width - font.width(statusText)) / 2), contentTop - 11, statusColor)
        }
        graphics.enableScissor(0, contentTop, width, contentBottom)
        panelWidgets.forEach { it.render(graphics, mouseX, mouseY, delta) }
        graphics.disableScissor()
        if (maxScroll > 0) {
            val track = (contentBottom - contentTop).coerceAtLeast(1)
            val thumb = (track * track / totalHeight).coerceAtLeast(8).coerceAtMost(track)
            val thumbY = contentTop + (track - thumb) * scroll / maxScroll
            val barX = minOf(width - 6, (width + minOf(SpotlightTheme.metric("promptWidth", 440, 160, 4096), (width - 20).coerceAtLeast(1))) / 2 + 4)
            graphics.fill(barX, contentTop, barX + 2, contentBottom, SpotlightTheme.color(0xFF243146))
            graphics.fill(barX, thumbY, barX + 2, thumbY + thumb, SpotlightTheme.color(0xFF81B8FF))
        }
        children().filter { it !in panelWidgets && it is Button }.forEach { (it as Button).render(graphics, mouseX, mouseY, delta) }
        val hint = if (recording) "Press key combo to bind · Esc cancels recording" else "Tab / Enter Edit options · Esc Save & Close"
        catalogHints(graphics, font, width, height, hint)
        menuEnd(graphics)
    }

    private companion object {
        fun onOff(value: Boolean) = if (value) "ON" else "OFF"
        fun keyName(code: Int): String? = HotkeyCapture.keyName(code)
        fun modifierNames(bits: Int): List<String> = HotkeyCapture.modifierNames(bits, macShortcuts)
        val modifierCodes get() = HotkeyCapture.modifierCodes
    }
}
