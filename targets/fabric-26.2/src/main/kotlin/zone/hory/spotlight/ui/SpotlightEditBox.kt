package zone.hory.spotlight.ui

import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.EditBox
import net.minecraft.network.chat.Component

class SpotlightEditBox(font: Font, x: Int, y: Int, width: Int, height: Int, label: Component) :
    EditBox(font, x, y, width.coerceAtLeast(1), height.coerceAtLeast(1), label) {
    private var extractingText = false
    private var deleting = false
    private var pendingChange: String? = null
    private var changeListener: java.util.function.Consumer<String>? = null

    override fun setResponder(responder: java.util.function.Consumer<String>) {
        changeListener = responder
        super.setResponder { text ->
            if (deleting) pendingChange = text else changeListener?.accept(text)
        }
    }

    override fun deleteCharsToPos(position: Int) {
        // 26.4 calls the responder before fixing highlightPos, which the responder might read or replace
        deleting = true
        try {
            super.deleteCharsToPos(position)
        } catch (failure: Exception) {
            pendingChange = null
            throw failure
        } finally {
            deleting = false
        }
        val changed = pendingChange
        pendingChange = null
        if (changed != null) changeListener?.accept(changed)
    }

    init {
        setTextShadow(SpotlightTheme.textShadow())
        if (!SpotlightTheme.isDefault()) {
            setTextColor(SpotlightTheme.color(0xFFF2F5FC))
            setTextColorUneditable(SpotlightTheme.color(0xFF91A0B5))
        }
    }

    override fun setHint(hint: Component) {
        super.setHint(if (SpotlightTheme.isDefault()) hint
            else catalogText(hint).withStyle { it.withColor(SpotlightTheme.color(0xFF9DADC3)) })
    }


    override fun isBordered(): Boolean = !extractingText && super.isBordered()
    override fun getInnerWidth(): Int = if (super.isBordered()) width - 8 else width

    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        if (SpotlightTheme.isDefault()) {
            super.extractWidgetRenderState(graphics, mouseX, mouseY, delta)
            return
        }
        if (!isVisible) return
        graphics.fill(x, y, right, bottom, SpotlightTheme.color(0xFF161D29))
        graphics.outline(x, y, width, height,
            SpotlightTheme.color(if (isFocused && active) 0xFF81B8FF else 0xFF415877))

        extractingText = true
        try {
            super.extractWidgetRenderState(graphics, mouseX, mouseY, delta)
        } finally {
            extractingText = false
        }
    }
}

fun spotlightEditBox(font: Font, x: Int, y: Int, width: Int, height: Int, label: Component): EditBox =
    SpotlightEditBox(font, x, y, width, height, label)
