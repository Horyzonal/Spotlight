package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.MultiLineEditBox
import net.minecraft.client.gui.components.MultilineTextField
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.gui.screens.Screen

import zone.hory.spotlight.platform.ItemNbtEditor
import zone.hory.spotlight.platform.SpotlightClipboard

internal class ItemNbtEditorScreen(private val parent: Screen?, private val session: ItemNbtEditor.Session, private val initial: String = session.originalText, private val saveDraft: ((String) -> Unit)? = null) : Screen(catalogText("Item NBT & components")) {
    private val dropdown = NbtSuggestionsDropdown()
    private var draft = initial
    private var error: String? = null
    private var completed = false
    private var valid = false
    private var dirty = true
    private var checkedAt = 0L
    private lateinit var editor: MultiLineEditBox
    private lateinit var apply: Button
    private var cursor = initial.length
    private var scroll = 0.0
    private var left = 0
    private var panelWidth = 0
    private val fieldAccess by lazy {
        runCatching { MultiLineEditBox::class.java.declaredFields.single { it.type == MultilineTextField::class.java }.apply { isAccessible = true } }
    }
    private fun field() = fieldAccess.getOrThrow().get(editor) as MultilineTextField

    override fun isPauseScreen() = false

    override fun removed() {
        cursor = runCatching { field().cursor() }.getOrDefault(draft.length)
        scroll = editor.scrollAmount()
    }

    override fun init() {
        if (::editor.isInitialized) removed()
        panelWidth = minOf(760, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        val quarter = ((panelWidth - 12) / 4).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Copy SNBT", left, 30, quarter) { SpotlightClipboard.copy(draft) })
        addRenderableWidget(catalogButton("Paste", left + quarter + 4, 30, quarter) {
            val pasted = minecraft.keyboardHandler.clipboard
            if (pasted.length > 32768 || pasted.toByteArray(Charsets.UTF_8).size > 32768) error = "Paste exceeds 32 KiB UTF-8; draft preserved"
            else editor.value = pasted
        })
        addRenderableWidget(catalogButton("Reset", left + (quarter + 4) * 2, 30, quarter) {
            minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Reset item draft?", "Discard raw edits; restore the draft from when this editor opened.", "Reset") {
                draft = initial
                dirty = true
                minecraft.gui.setScreen(this)
            })
        })
        addRenderableWidget(catalogButton("Components", left + (quarter + 4) * 3, 30, quarter) {
            val index = draft.indexOf("components")
            if (index >= 0) runCatching { field().seekCursor(net.minecraft.client.gui.components.Whence.ABSOLUTE, (draft.indexOf('{', index) + 1).coerceAtLeast(index)) }
            else error = "Add components:{\"minecraft:custom_data\":{}} to the root compound"
            setFocused(editor)
        })
        editor = addRenderableWidget(MultiLineEditBox.builder().setX(left).setY(56)
            .setTextShadow(SpotlightTheme.textShadow()).setShowBackground(true)
            .build(font, panelWidth, (height - 154).coerceAtLeast(12), catalogText("Item SNBT; components use namespaced keys")))
        editor.setCharacterLimit(maxOf(32768, draft.length))
        editor.value = draft
        editor.setValueListener { draft = it; dirty = true; valid = false; error = null; apply.active = false }

        val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
        apply = addRenderableWidget(catalogButton(if (saveDraft == null) "Apply to held item" else "Use draft", left, height - 54, half) {
                    if (saveDraft == null) confirmApply() else useDraft()
                })
        apply.active = false
        addRenderableWidget(catalogButton("Back", left + half + 4, height - 54, half) { onClose() })
        dirty = true
        setInitialFocus(editor)
        runCatching { field().seekCursor(net.minecraft.client.gui.components.Whence.ABSOLUTE, cursor.coerceIn(0, draft.length)) }
        editor.setScrollAmount(scroll)
    }

    override fun tick() {
        val now = System.currentTimeMillis()
        if (dirty && now - checkedAt >= 250) {
            checkedAt = now
            dirty = false
            try {
                session.validate(draft)
                error = null
                valid = true
            } catch (failure: Exception) {
                error = failure.message ?: "Invalid item data"
                valid = false
            }
            apply.active = valid && (saveDraft != null || minecraft.player?.abilities?.instabuild == true) && draft != initial
        }
        refreshDropdown()
    }

    private fun refreshDropdown() {
        val cursor = runCatching { field().cursor() }.getOrDefault(-1)
        val text = draft
        val choices = if (editor.isFocused && cursor >= 0) runCatching { session.candidates(text, cursor) }.getOrDefault(emptyList()) else emptyList()
        dropdown.update(Triple(editor, text, if (editor.isFocused) cursor else -1), choices.map { it.value }) { chosen ->
            val candidate = choices.first { it.value == chosen }
            editor.value = text.replaceRange(candidate.start, candidate.end, chosen)
            runCatching { field().seekCursor(net.minecraft.client.gui.components.Whence.ABSOLUTE,
                candidate.start + chosen.length) }
            dropdown.preserveCycle(Triple(editor, draft, runCatching { field().cursor() }.getOrDefault(-1)))
        }
    }


    private fun useDraft() {
        if (completed || !valid || !apply.active || minecraft.gui.screen() !== this) return
        try {
            session.validate(draft)
            saveDraft?.invoke(draft)
            completed = true
            minecraft.gui.setScreen(parent)
        } catch (failure: Exception) {
            error = failure.message ?: "Could not use item draft"
        }
    }

    private fun confirmApply() {
        if (completed || !valid || !apply.active || minecraft.gui.screen() !== this) return
        apply.active = false
        try {
            session.apply(draft)
            completed = true
            ToastManager.show("Item editor", "Item archived; update sent")
            minecraft.gui.setScreen(parent)
        } catch (failure: Exception) {
            error = failure.message ?: "Could not apply item; draft preserved"
            dirty = true
        }
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (completed || minecraft.gui.screen() !== this) return false
        refreshDropdown()
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) && primaryModifier(event) && !event.hasAltDown() && !event.hasShiftDown()) {
            try { session.validate(draft); valid = true; apply.active = saveDraft != null || minecraft.player?.abilities?.instabuild == true }
            catch (failure: Exception) { error = failure.message ?: "Invalid item data"; return true }
            if (saveDraft == null) confirmApply() else useDraft()
            return true
        }
        if (dropdown.key(event)) return true
        if (event.isEscape) { onClose(); return true }
        return super.keyPressed(event)
    }

    override fun mouseClicked(event: net.minecraft.client.input.MouseButtonEvent, doubleClick: Boolean): Boolean =
        dropdown.click(event) || super.mouseClicked(event, doubleClick)
    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) || super.mouseScrolled(x, y, horizontal, vertical)

    override fun onClose() {
        if (draft == initial) minecraft.gui.setScreen(parent)
        else minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Discard unsaved item edits?", "No item changes have been sent. Cancel keeps the draft.", "Discard") { minecraft.gui.setScreen(parent) })
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogText("Item NBT & components · ${session.original.hoverName.string}"), left, 10, SpotlightTheme.color(0xFFF2F5FC))
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        val message = error ?: runCatching { session.hint(draft, field().cursor()) }.getOrDefault("SNBT draft · changes stay local until Apply")
        graphics.themeText(font, catalogClip(font, message, panelWidth), left, height - 76, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        catalogHints(graphics, font, width, height, "${primaryModifierLabel}+Enter Save · Enter New line / suggestion · Esc Back")
        dropdown.render(graphics, font, editor.x, editor.y + 20, width, height)
        menuEnd(graphics)
    }
}
