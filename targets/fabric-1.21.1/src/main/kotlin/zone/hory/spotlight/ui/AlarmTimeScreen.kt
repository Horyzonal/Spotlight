package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.platform.AlarmTools

internal class AlarmTimeScreen(
    private val parent: Screen?, private val real: Boolean,
) : Screen(catalogText(if (real) "Local time alarm" else "Minecraft time alarm")) {
    private val expectedWorld = net.minecraft.client.Minecraft.getInstance().level
    private val initial = if (real) java.time.LocalTime.now().plusMinutes(1).withSecond(0) else java.time.LocalTime.NOON
    private val values = mutableListOf(initial.hour.toString(), initial.minute.toString(), initial.second.toString())
    private val fields = mutableListOf<EditBox>()
    private val labels = listOf("Hour", "Minute", "Second")
    private var error: String? = null
    private var completed = false
    private var left = 0
    private var top = 0
    private var panelWidth = 1

    override fun isPauseScreen() = false

    override fun init() {
        fields.clear()
        panelWidth = minOf(360, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        top = ((height - 184) / 2).coerceAtLeast(4)
        val cell = ((panelWidth - 16) / 3).coerceAtLeast(1)
        labels.forEachIndexed { index, label ->
            val x = left + index * (cell + 8)
            addRenderableWidget(catalogButton("↑", x, top + 40, cell) { nudge(index, 1) })
            val field = addRenderableWidget(SpotlightEditBox(font, x, top + 64, cell, 20, catalogText(label)))
            field.setMaxLength(2)
            field.value = values[index].padStart(2, '0')
            field.setResponder { values[index] = it; error = null }
            fields += field
            addRenderableWidget(catalogButton("↓", x, top + 88, cell) { nudge(index, -1) })
        }
        val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Set alarm", left, top + 120, half) { save() })
        addRenderableWidget(catalogButton("Cancel", left + half + 4, top + 120, half) { onClose() })
        setInitialFocus(fields.first())
    }

    private fun number(index: Int): Int {
        val value = values[index]
        val maximum = if (index == 0) 23 else 59
        require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "${labels[index]} must be a number from 0 to $maximum" }
        return requireNotNull(value.toIntOrNull()?.takeIf { it in 0..maximum }) { "${labels[index]} must be from 0 to $maximum" }
    }

    private fun nudge(index: Int, amount: Int) {
        try {
            val maximum = if (index == 0) 24 else 60
            fields[index].value = Math.floorMod(number(index) + amount, maximum).toString().padStart(2, '0')
        } catch (failure: Exception) { error = failure.message }
    }

    private fun save() {
        if (completed || minecraft!!.screen !== this) return
        try {
            val time = java.time.LocalTime.of(number(0), number(1), number(2))
            AlarmTools.add(real, time.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")), expectedWorld)
            completed = true
        } catch (failure: Exception) { error = failure.message ?: "Could not set alarm" }
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        val index = fields.indexOfFirst { it === focused }
        if (index >= 0 && !event.hasControlDown() && !event.hasAltDown()) {
            if (event.isUp || event.isDown) { nudge(index, if (event.isUp) 1 else -1); return true }
        }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) &&
            !event.hasShiftDown() && !event.hasAltDown() && (index >= 0 || primaryModifier(event))) {
            save(); return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, title, left, top, SpotlightTheme.color(0xFFF2F5FC))
        val cell = ((panelWidth - 16) / 3).coerceAtLeast(1)
        labels.forEachIndexed { index, label -> graphics.themeText(font, label, left + index * (cell + 8), top + 26, SpotlightTheme.color(0xFF9DADC3)) }
        super.render(graphics, mouseX, mouseY, delta)
        val hint = if (real) "24-hour local time · next occurrence" else "Minecraft time · rounded down to a game tick"
        graphics.themeText(font, catalogClip(font, error ?: hint, panelWidth), left, top + 148, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        catalogHints(graphics, font, width, height, "↑↓ Adjust · Tab Next · Enter Set alarm · Esc Cancel")
        menuEnd(graphics)
    }
}
