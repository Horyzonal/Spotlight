package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.core.NoteMarkdown
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.components.MultiLineEditBox
import net.minecraft.client.gui.components.MultilineTextField
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.Whence
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FontDescription
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier

internal class NoteEditorScreen(
    private val parent: Screen,
    title: String,
    private val initial: String = "",
    private val submit: (String) -> Unit,
) : Screen(catalogText(title)) {
    private var text = initial
    private var error: String? = null
    private var previewing = false
    private var anchor = initial.length
    private var cursor = initial.length
    private var editorScroll = 0.0
    private lateinit var editor: MultiLineEditBox
    private lateinit var preview: FittingMultiLineTextWidget
    private lateinit var status: FittingMultiLineTextWidget
    private lateinit var bold: Button
    private lateinit var italic: Button
    private lateinit var toggle: Button
    private var left = 0
    private var panelWidth = 1

    // replace with a native accessor when available. Failure disables formatting, never editing/saving.
    private val textFieldAccess by lazy {
        runCatching {
            MultiLineEditBox::class.java.declaredFields.single { it.type == MultilineTextField::class.java }
                .apply { isAccessible = true }
        }
    }
    private fun textField(): MultilineTextField = textFieldAccess.getOrThrow().get(editor) as MultilineTextField

    override fun isPauseScreen() = false
    override fun setInitialFocus() {
        if (::editor.isInitialized) setFocused(if (previewing) preview else editor) else super.setInitialFocus()
    }

    override fun init() {
        rememberSelection()
        panelWidth = minOf(SpotlightTheme.metric("editorWidth", 760, 160, 4096), (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        val third = ((panelWidth - 8) / 3).coerceAtLeast(1)
        bold = addRenderableWidget(catalogButton("Bold", left, 28, third) { format("**") })
        italic = addRenderableWidget(catalogButton("Italic", left + third + 4, 28, third) { format("_") })
        toggle = addRenderableWidget(catalogButton("Preview", left + 2 * (third + 4), 28, third) { togglePreview() })
        bold.setTooltip(Tooltip.create(catalogText("Wrap selection in **bold** · $primaryModifierLabel+B")))
        italic.setTooltip(Tooltip.create(catalogText("Wrap selection in _italic_ · $primaryModifierLabel+I")))
        toggle.setTooltip(Tooltip.create(catalogText("Local preview: headings, bullets, bold, italic, code. Links/HTML stay literal.")))
        val editorHeight = (height - 150).coerceAtLeast(12)
        editor = addRenderableWidget(MultiLineEditBox.builder().setX(left).setY(54)
            .setTextShadow(SpotlightTheme.textShadow())
            .setTextColor(catalogNativeColor(-2039584, 0xFFF2F5FC))
            .setCursorColor(catalogNativeColor(-3092272, 0xFFF2F5FC))
            .setShowBackground(!catalogCustomFrame())
            .build(font, panelWidth, editorHeight, catalogText("Note · multiline Markdown")))
        // Preserve an oversized supplied draft rather than silently truncating user data.
        editor.setCharacterLimit(maxOf(NoteMarkdown.MAX_TEXT_LENGTH, text.length))
        editor.value = text
        preview = addRenderableWidget(catalogDetails(left, 54, panelWidth, editorHeight, Component.empty(), font))
        status = addRenderableWidget(catalogDetails(left, height - 90, panelWidth, 34, Component.empty(), font))
        editor.setValueListener {
            text = it
            error = null
            refresh()
        }
        val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Save", left, height - 50, half) { save() })
        addRenderableWidget(catalogButton("Cancel", left + half + 4, height - 50, half) { onClose() })
        restoreSelection()
        editor.setScrollAmount(editorScroll)
        refresh()
        setInitialFocus(if (previewing) preview else editor)
    }

    private fun rememberSelection() {
        if (!::editor.isInitialized) return
        text = editor.value
        editorScroll = editor.scrollAmount()
        runCatching {
            val field = textField()
            cursor = field.cursor()
            val selected: Any = field.selected
            val bounds = selected.javaClass.recordComponents.map { it.accessor.invoke(selected) as Int }
            anchor = if (cursor == bounds[0]) bounds[1] else bounds[0]
        }
    }

    private fun restoreSelection() {
        runCatching {
            val field = textField()
            field.setSelecting(false)
            field.seekCursor(Whence.ABSOLUTE, anchor.coerceIn(0, text.length))
            field.setSelecting(true)
            field.seekCursor(Whence.ABSOLUTE, cursor.coerceIn(0, text.length))
            field.setSelecting(false)
        }
    }

    private fun format(marker: String) {
        if (previewing) return
        try {
            // Resolve before changing the draft: unsupported native access must not lose text.
            textField()
            rememberSelection()
            val edit = NoteMarkdown.wrap(text, anchor, cursor, marker)
            text = edit.text
            anchor = edit.anchor
            cursor = edit.cursor
            editor.value = text
            restoreSelection()
            setInitialFocus(editor)
        } catch (failure: Exception) {
            showError(failure)
        }
    }

    private fun togglePreview() {
        rememberSelection()
        previewing = !previewing
        refresh()
        setInitialFocus(if (previewing) preview else editor)
    }

    private fun refresh() {
        editor.visible = !previewing
        editor.active = !previewing
        preview.visible = previewing
        preview.active = previewing
        val canFormat = !previewing && textFieldAccess.isSuccess
        bold.active = canFormat
        italic.active = canFormat
        toggle.message = catalogText(if (previewing) "Edit" else "Preview")
        val component = Component.empty()
        for (run in NoteMarkdown.parse(text)) {
            var style = Style.EMPTY.withBold(run.bold).withItalic(run.italic)
            if (run.code) style = style.withFont(FontDescription.Resource(Identifier.withDefaultNamespace("uniform")))
                .withColor(SpotlightTheme.color(0xFFB8D5ED))
            component.append(Component.literal(run.text).withStyle(style))
        }
        preview.message = component
        val message = error ?: "${text.length}/${NoteMarkdown.MAX_TEXT_LENGTH} UTF-16 units · Markdown · **bold** · _italic_ · `code` · # Heading"
        status.message = catalogText(message).withStyle { it.withColor(SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9)) }
    }

    private fun showError(failure: Exception) {
        error = failure.message ?: failure.javaClass.simpleName
        refresh()
        triggerImmediateNarration(true)
    }

    private fun save() {
        try {
            NoteMarkdown.validateDraft(text)
            submit(text)
            if (minecraft.gui.screen() === this) minecraft.gui.setScreen(parent)
        } catch (failure: Exception) {
            showError(failure)
        }
    }

    override fun onClose() {
        if (text == initial) minecraft.gui.setScreen(parent)
        else minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Discard unsaved note?",
            "Your changes have not been saved. Cancel returns to the editor with the draft intact.", "Discard") {
            minecraft.gui.setScreen(parent)
        })
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.isEscape) { onClose(); return true }
        if (primaryModifier(event) && !event.hasAltDown() && !event.hasShiftDown()) {
            when (event.key()) {
                InputConstants.KEY_S -> { save(); return true }
                InputConstants.KEY_B -> if (editor.isFocused && !previewing) { format("**"); return true }
                InputConstants.KEY_I -> if (editor.isFocused && !previewing) { format("_"); return true }
            }
        }
        return super.keyPressed(event)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, title.string, panelWidth), left, 10, SpotlightTheme.color(0xFFF2F5FC))
        if (!previewing && catalogCustomFrame()) catalogFrame(graphics, editor)
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        catalogHints(graphics, font, width, height, "$primaryModifierLabel+B Bold · $primaryModifierLabel+I Italic · $primaryModifierLabel+S Save · Tab Focus · Esc Cancel")
        menuEnd(graphics)
    }
}
