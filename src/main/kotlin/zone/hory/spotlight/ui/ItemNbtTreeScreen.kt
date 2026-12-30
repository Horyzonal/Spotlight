package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.core.registries.BuiltInRegistries
import zone.hory.spotlight.core.NbtEditorTree
import zone.hory.spotlight.core.NbtEditorNode
import zone.hory.spotlight.platform.ItemNbtEditor
import zone.hory.spotlight.platform.SpotlightClipboard

internal class ItemNbtTreeScreen(private val parent: Screen?, private val session: ItemNbtEditor.Session) : Screen(catalogText("Item components")) {
    private val dropdown = NbtSuggestionsDropdown()
    private var draft = session.originalText
    private val collapsed = mutableSetOf<List<String>>()
    private val fields = linkedMapOf<List<String>, EditBox>()
    private var page = 0
    private var fieldBase = draft
    private var retainedFields = emptyMap<List<String>, String>()
    private var notice: String? = null
    private var error: String? = null
    private var left = 0
    private var panelWidth = 0
    private var pages = 1
    private val ids = BuiltInRegistries.ITEM.keySet().map { "\"$it\"" }

    override fun isPauseScreen() = false

    private fun flush(): Boolean = try {
        var next = draft
        for ((path, box) in fields) {
            val node = NbtEditorTree.parse(next).single { it.path == path }
            if (next.substring(node.start, node.end) != box.value) {
                try { next = NbtEditorTree.replace(next, node, box.value) }
                catch (failure: Exception) {
                    setFocused(box)
                    throw IllegalArgumentException("${path.joinToString(" / ")}: ${failure.message}", failure)
                }
            }
        }
        draft = next
        error = null
        true
    } catch (failure: Exception) { error = failure.message ?: "Invalid field; fix it or reset"; false }

    private fun navigate(action: () -> Unit) { if (flush()) { action(); rebuildWidgets() } }

    override fun removed() {
        retainedFields = fields.mapValues { it.value.value }
    }

    override fun init() {
        if (fields.isNotEmpty()) retainedFields = fields.mapValues { it.value.value }
        if (fieldBase != draft) retainedFields = emptyMap()
        fieldBase = draft
        fields.clear()
        panelWidth = minOf(860, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        val part = ((panelWidth - 12) / 4).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Raw SNBT", left, 30, part) {
            if (flush()) minecraft.gui.setScreen(ItemNbtEditorScreen(this, session, draft) { draft = it })
        })
        addRenderableWidget(catalogButton("Copy", left + part + 4, 30, part) { if (flush()) SpotlightClipboard.copy(draft) })
        addRenderableWidget(catalogButton("Add component", left + (part + 4) * 2, 30, part) { addComponent() })
        addRenderableWidget(catalogButton("Reset", left + (part + 4) * 3, 30, part) {
            minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Reset item draft?", "Discard all field edits; restore captured item.", "Reset") {
                draft = session.originalText; error = null; notice = "Restored captured item; nothing sent"
                                fields.clear(); retainedFields = emptyMap(); minecraft.gui.setScreen(this)
            })
        })
        listOf("Name" to "minecraft:custom_name", "Item name" to "minecraft:item_name", "Lore" to "minecraft:lore").forEachIndexed { index, (label, id) ->
            addRenderableWidget(catalogButton("Edit $label", left + index * (panelWidth / 3), 56, (panelWidth / 3 - 4).coerceAtLeast(1)) {
                if (flush()) try {
                    val initial = session.textDraft(draft, id)
                    minecraft.gui.setScreen(TextEditorScreen(this, initial) { formatted ->
                        draft = session.withText(draft, id, formatted)
                        notice = "Text updated in draft; Validate / Apply when ready"
                    })
                } catch (failure: Exception) { error = failure.message }
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(catalogText("Replace $label formatting using colors, gradients and styles. Updates draft only; existing rich formatting is not imported.")))
        }
        val nodes = try { NbtEditorTree.parse(draft).filter { node -> node.path.isNotEmpty() && collapsed.none { node.path.size > it.size && node.path.take(it.size) == it } } }
        catch (failure: Exception) { error = failure.message; emptyList() }
        val rows = ((height - 170) / 24).coerceAtLeast(1)
        pages = ((nodes.size + rows - 1) / rows).coerceAtLeast(1)
        page = page.coerceIn(0, pages - 1)
        nodes.drop(page * rows).take(rows).forEachIndexed { index, node ->
            val y = 82 + index * 24
            val indent = minOf(node.depth - 1, 8) * 10
            val labelWidth = (panelWidth * 2 / 5).coerceAtLeast(1)
            val label = "${if (node.container) { if (node.path in collapsed) "+ " else "- " } else ""}${node.label} · ${node.type}"
            if (node.container) {
                addRenderableWidget(catalogButton(label, left + indent, y, (panelWidth - indent).coerceAtLeast(1)) {
                    navigate { if (!collapsed.add(node.path)) collapsed.remove(node.path) }
                })
            } else {
                addRenderableWidget(catalogButton("${node.label} · ${node.type}", left + indent, y, (labelWidth - indent - 4).coerceAtLeast(1)) {
                    fields[node.path]?.let { setFocused(it); it.moveCursorToEnd(false) }
                })
                val box = addRenderableWidget(SpotlightEditBox(font, left + labelWidth, y, panelWidth - labelWidth, 20, catalogText(node.path.joinToString(" / "))))
                box.setMaxLength(32768)
                val hint = zone.hory.spotlight.core.NbtCompletion.typeHint(node.type)
                box.setHint(catalogText(hint))
                box.setTooltip(net.minecraft.client.gui.components.Tooltip.create(catalogText("${node.path.joinToString(" / ")}\n$hint")))
                box.value = retainedFields[node.path] ?: draft.substring(node.start, node.end)
                box.setResponder { error = null; notice = null; updateGhost(node, box) }
                fields[node.path] = box
            }
        }
        val fifth = ((panelWidth - 16) / 5).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Previous", left, height - 58, fifth) { navigate { page-- } }).active = page > 0
        addRenderableWidget(catalogButton("Next", left + fifth + 4, height - 58, fifth) { navigate { page++ } }).active = page + 1 < pages
        addRenderableWidget(catalogButton("Validate", left + (fifth + 4) * 2, height - 58, fifth) {
            if (flush()) try { session.validate(draft); notice = "Valid item; nothing sent yet" } catch (failure: Exception) { error = failure.message }
        })
        addRenderableWidget(catalogButton("Apply", left + (fifth + 4) * 3, height - 58, fifth) { apply() }).active = minecraft.player?.abilities?.instabuild == true
        addRenderableWidget(catalogButton("Back", left + (fifth + 4) * 4, height - 58, fifth) { onClose() })
    }

    private fun focusedHint(): String {
        val nodes = runCatching { NbtEditorTree.parse(draft) }.getOrDefault(emptyList())
        val node = nodes.firstOrNull { fields[it.path]?.isFocused == true } ?: return "Expand folders · edit values · Validate before Apply"
        val box = fields.getValue(node.path)
                val document = draft.replaceRange(node.start, node.end, box.value)
                val hint = runCatching { session.hint(document, node.start + box.cursorPosition) }
                    .getOrDefault(zone.hory.spotlight.core.NbtCompletion.typeHint(node.type))
                return "${node.path.joinToString(" / ")} · $hint"
    }

    private fun options(node: NbtEditorNode, box: EditBox): List<String> {
        if (box.highlighted.isNotEmpty()) return emptyList()
        val options = if (node.path == listOf("id")) ids else {
            val document = draft.replaceRange(node.start, node.end, box.value)
            runCatching { session.candidates(document, node.start + box.cursorPosition).map { candidate ->
                val start = candidate.start - node.start
                val end = candidate.end - node.start
                if (start in 0..box.value.length && end in start..box.value.length)
                    box.value.replaceRange(start, end, candidate.value) else box.value
            } }.getOrDefault(emptyList())
        }
        return options.filter { (node.path != listOf("id") || it.contains(box.value.trim('"'), ignoreCase = true)) && it != box.value }.distinct()
    }

    private fun suggestion(node: NbtEditorNode, box: EditBox): String? = options(node, box).firstOrNull { it.startsWith(box.value) }

    private fun updateGhost(node: NbtEditorNode, box: EditBox) {
        box.setSuggestion(suggestion(node, box)?.removePrefix(box.value))
    }

    override fun tick() {
        val nodes = runCatching { NbtEditorTree.parse(draft) }.getOrDefault(emptyList())
        for (node in nodes) fields[node.path]?.let { updateGhost(node, it) }
        refreshDropdown()
    }

    private fun refreshDropdown() {
        val node = runCatching { NbtEditorTree.parse(draft) }.getOrDefault(emptyList()).firstOrNull { fields[it.path]?.isFocused == true }
        val box = node?.let { fields[it.path] }
        val key = box?.let { Triple(it, it.value, it.cursorPosition) }
        dropdown.update(key, if (node == null || box == null) emptyList() else options(node, box)) { text ->
            box?.let {
                it.value = text; it.moveCursorToEnd(false)

                dropdown.preserveCycle(Triple(it, it.value, it.cursorPosition))
            }
        }
    }

    private fun addComponent() {
        if (!flush()) return
        minecraft.gui.setScreen(ItemNbtComponentScreen(this, session, net.minecraft.nbt.TagParser.parseCompoundFully(draft).getCompound("components").orElseGet { net.minecraft.nbt.CompoundTag() }.keySet().toSet()) { id, value ->
            val root = net.minecraft.nbt.TagParser.parseCompoundFully(draft)
            val components = root.getCompound("components").orElseGet { net.minecraft.nbt.CompoundTag() }
            require(!components.contains(id)) { "Component already exists; edit its existing field" }
            zone.hory.spotlight.platform.ItemNbtInputGuard.validate("{value:$value}")
            components.put(id, net.minecraft.nbt.TagParser.parseCompoundFully("{value:$value}").get("value")!!)
            root.put("components", components)
            val next = root.toString()
            NbtEditorTree.parse(next)
            draft = next
            collapsed.remove(listOf("components"))
            page = 0
        })
    }

    private fun apply() {
        if (!flush()) return
        if (draft == session.originalText) { notice = "No changes to apply"; return }
        try { session.validate(draft) } catch (failure: Exception) { error = failure.message; return }
        minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Replace held item data?", "Creative only. Server rules still apply. Copy first to keep a backup.", "Apply") {
            try { session.apply(draft); minecraft.gui.setScreen(parent) }
            catch (failure: Exception) { error = failure.message; minecraft.gui.setScreen(this) }
        })
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        refreshDropdown()
        if (dropdown.key(event)) return true
        if (event.isEscape) { onClose(); return true }
        return super.keyPressed(event)
    }

    override fun mouseClicked(event: net.minecraft.client.input.MouseButtonEvent, doubleClick: Boolean): Boolean =
        dropdown.click(event) || super.mouseClicked(event, doubleClick)

    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) || super.mouseScrolled(x, y, horizontal, vertical)

    override fun onClose() {
        val changed = draft != session.originalText || fields.any { (path, box) ->
            val node = runCatching { NbtEditorTree.parse(draft).single { it.path == path } }.getOrNull()
            node == null || draft.substring(node.start, node.end) != box.value
        }
        if (!changed) minecraft.gui.setScreen(parent)
        else minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Discard unsaved item edits?", "Cancel keeps the draft; no item changes sent.", "Discard") { minecraft.gui.setScreen(parent) })
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogText("Item components · ${page + 1}/$pages"), left, 10, SpotlightTheme.color(0xFFF2F5FC))
        super.extractRenderState(graphics)
        graphics.themeText(font, catalogClip(font, error ?: notice ?: focusedHint(), panelWidth), left, height - 80, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        catalogHints(graphics, font, width, height, "Tab Complete/cycle · ↑↓ Select · Enter Accept · Esc Dismiss/back")
        fields.values.firstOrNull { it.isFocused }?.let { dropdown.render(graphics, font, it.x, it.y + 20, width, height) }
        menuEnd(graphics)
    }
}

private class ItemNbtComponentScreen(private val parent: Screen, private val session: ItemNbtEditor.Session, private val existing: Set<String>, private val submit: (String, String) -> Unit) : Screen(catalogText("Add component")) {
    private val dropdown = NbtSuggestionsDropdown()
    private lateinit var name: EditBox
    private lateinit var value: EditBox
    private var error: String? = null
    private var retainedName = ""
    private var retainedValue = ""
    override fun removed() { retainedName = name.value; retainedValue = value.value }
    private val ids = BuiltInRegistries.DATA_COMPONENT_TYPE.entrySet().filter { it.value.codec() != null }.map { it.key.identifier().toString() }.filter { it !in existing }.sorted()
    override fun init() {
        val w = minOf(560, (width - 24).coerceAtLeast(1)); val x = (width - w) / 2
        name = addRenderableWidget(SpotlightEditBox(font, x, 50, w, 20, catalogText("Component ID")))
        name.setMaxLength(256)
        name.value = retainedName
        name.setResponder {
                    error = null
                    name.setSuggestion(ids.firstOrNull { id -> id.startsWith(it) && id != it }?.removePrefix(it))
                }
        name.setHint(catalogText("minecraft:custom_data"))
        value = addRenderableWidget(SpotlightEditBox(font, x, 80, w, 20, catalogText("Component value SNBT")))
        value.setMaxLength(32768); value.value = retainedValue
        value.setHint(catalogText("Choose a component to see its expected value type"))
                value.setResponder { error = null }
        addRenderableWidget(catalogButton("Add", x, 110, w / 2 - 2) {
            try { require(name.value in ids) { "Choose a registered component ID" }; submit(name.value, value.value); minecraft.gui.setScreen(parent) }
            catch (failure: Exception) { error = failure.message }
        })
        addRenderableWidget(catalogButton("Cancel", x + w / 2 + 2, 110, w / 2 - 2) { onClose() })
        setInitialFocus(name)
    }
    private fun refreshDropdown() {
        val box = if (name.isFocused) name else if (value.isFocused) value else null
        val text = box?.value.orEmpty()
        val cursor = box?.cursorPosition ?: 0
        val candidates = if (box === value) runCatching { session.componentCandidates(name.value, text, cursor) }.getOrDefault(emptyList()) else emptyList()
        val options = if (box === name) ids.filter { it.contains(text, ignoreCase = true) && it != text } else candidates.map { it.value }
        dropdown.update(listOf(box, name.value, text, cursor), options) { chosen ->
            if (box === name) name.value = chosen
            else if (box === value) {
                val candidate = candidates.first { it.value == chosen }
                value.value = text.replaceRange(candidate.start, candidate.end, chosen)
                value.moveCursorTo(candidate.start + chosen.length, false)
            }
            if (box === name) name.moveCursorToEnd(false)
            dropdown.preserveCycle(listOf(box, name.value, box?.value.orEmpty(), box?.cursorPosition ?: 0))
        }
    }
    override fun tick() {
        value.setHint(catalogText(runCatching { session.componentHint(name.value, value.value, value.cursorPosition) }.getOrDefault("Enter an SNBT value")))
        refreshDropdown()
    }
    override fun keyPressed(event: KeyEvent): Boolean {
        refreshDropdown()
        return dropdown.key(event) || super.keyPressed(event)
    }
    override fun mouseClicked(event: net.minecraft.client.input.MouseButtonEvent, doubleClick: Boolean): Boolean =
        dropdown.click(event) || super.mouseClicked(event, doubleClick)
    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) || super.mouseScrolled(x, y, horizontal, vertical)
    override fun onClose() {
        if (name.value.isBlank() && value.value.isBlank()) minecraft.gui.setScreen(parent)
        else minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Discard new component?", "Cancel keeps the component ID and value intact.", "Discard") { minecraft.gui.setScreen(parent) })
    }
    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722)); menuBegin(graphics)
        graphics.themeText(font, catalogText("Add component · Tab completes ID"), 12, 12, SpotlightTheme.color(0xFFF2F5FC))
        super.extractRenderState(graphics)
        val hint = error ?: runCatching { session.componentHint(name.value, value.value, value.cursorPosition) }.getOrDefault("Enter an SNBT value")
        graphics.themeText(font, catalogClip(font, hint, width - 24), 12, 144, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        val box = if (name.isFocused) name else if (value.isFocused) value else null
        box?.let { dropdown.render(graphics, font, it.x, it.y + 20, width, height) }
        menuEnd(graphics)
    }
}
