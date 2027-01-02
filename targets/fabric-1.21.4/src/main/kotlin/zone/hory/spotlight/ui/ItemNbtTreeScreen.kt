package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.BuiltInRegistries
import zone.hory.spotlight.core.NbtEditorTree
import zone.hory.spotlight.core.NbtEditorNode
import zone.hory.spotlight.platform.ItemNbtEditor
import zone.hory.spotlight.platform.SpotlightClipboard

internal class ItemNbtTreeScreen(
    private val parent: Screen?, private val session: ItemNbtEditor.Session,
    private val initial: String = session.originalText, private val saveDraft: ((String) -> Unit)? = null,
) : Screen(catalogText("Item components")) {
    private val dropdown = NbtSuggestionsDropdown()
    private var draft = initial
    private var completed = false
    private val collapsed = mutableSetOf<List<String>>()
    private val fields = linkedMapOf<List<String>, EditBox>()
    private val branches = linkedMapOf<List<String>, net.minecraft.client.gui.components.Button>()
    private var treeNodes = emptyList<NbtEditorNode>()
    private var visibleTreeRows = emptyList<NbtEditorNode>()
    private var treeGuides = emptyList<IntArray>()

    private var rowOffset = 0
    private var scrollRemainder = 0.0
    private var treeRowCount = 0
    private var visibleRowCount = 1
    private var fieldBase = draft
    private var retainedFields = emptyMap<List<String>, String>()
    private var notice: String? = null
    private var error: String? = null
    private var left = 0
    private var panelWidth = 0
    private val ids = BuiltInRegistries.ITEM.keySet().map { "\"$it\"" }

    override fun isPauseScreen() = false
    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {}

    private fun flush(): Boolean = try {
        retainedFields = retainedFields + fields.mapValues { it.value.value }
        var next = draft
        for ((path, input) in retainedFields) {
            val node = NbtEditorTree.parse(next).single { it.path == path }
            if (next.substring(node.start, node.end) != input) {
                try { next = NbtEditorTree.replace(next, node, input) }
                catch (failure: Exception) {
                    fields[path]?.let { setFocused(it) }
                    throw IllegalArgumentException("${path.joinToString(" / ")}: ${failure.message}", failure)
                }
            }
        }
        draft = next
        fieldBase = next
        error = null
        true
    } catch (failure: Exception) { error = failure.message ?: "Invalid field; fix it or reset"; false }


    private fun scrollTree(amount: Double): Boolean {
        if (!amount.isFinite() || amount == 0.0 || treeRowCount <= visibleRowCount) return false
        scrollRemainder -= amount
        val rows = scrollRemainder.toInt()
        scrollRemainder -= rows
        if (rows == 0) return true
        val next = (rowOffset.toLong() + rows).coerceIn(0L, (treeRowCount - visibleRowCount).toLong()).toInt()
        if (next == rowOffset) return true
        val focusedPath = fields.entries.firstOrNull { it.value === focused }?.key
        val cursor = focusedPath?.let { fields[it]?.cursorPosition }
        rowOffset = next
        rebuildWidgets()
        focusedPath?.let { path -> fields[path]?.let { box ->
            setFocused(box)
            cursor?.let { box.setCursorPosition(it.coerceIn(0, box.value.length)) }
        } }
        return true
    }

    private fun toggleBranch(path: List<String>) {
        retainedFields = retainedFields + fields.mapValues { it.value.value }
        if (!collapsed.add(path)) collapsed.remove(path)
        rebuildWidgets()
        branches[path]?.let { setFocused(it) }
    }


    override fun removed() {
        retainedFields = retainedFields + fields.mapValues { it.value.value }
    }

    override fun init() {
        if (fields.isNotEmpty()) retainedFields = retainedFields + fields.mapValues { it.value.value }
        if (fieldBase != draft) retainedFields = emptyMap()
        fieldBase = draft
        fields.clear()
        branches.clear()
        visibleTreeRows = emptyList()
        panelWidth = minOf(860, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        val part = ((panelWidth - 12) / 4).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Raw SNBT", left, 30, part) {
            if (flush()) {
                val expected = draft
                minecraft!!.setScreen(ItemNbtEditorScreen(this, session, expected) { next ->
                    requireCurrentComponentDraft(expected, draft); session.validate(next); draft = next
                })
            }
        })
        addRenderableWidget(catalogButton("Copy", left + part + 4, 30, part) { if (flush()) SpotlightClipboard.copy(draft) })
        addRenderableWidget(catalogButton("Add / Edit", left + (part + 4) * 2, 30, part) { addComponent() })
        addRenderableWidget(catalogButton("Reset", left + (part + 4) * 3, 30, part) {
            minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Reset item draft?", "Discard field edits; restore the draft opened here.", "Reset") {
                draft = initial; error = null; notice = "Changes reset"
                fields.clear(); retainedFields = emptyMap(); minecraft!!.setScreen(this)
            })
        })
        listOf("Name" to "minecraft:custom_name", "Item name" to "minecraft:item_name", "Lore" to "minecraft:lore").forEachIndexed { index, (label, id) ->
            addRenderableWidget(catalogButton("Edit $label", left + index * (panelWidth / 3), 56, (panelWidth / 3 - 4).coerceAtLeast(1)) {
                if (flush()) try {
                    val expected = draft
                    val initial = session.textDraft(expected, id)
                    minecraft!!.setScreen(TextEditorScreen(this, initial) { formatted ->
                        requireCurrentComponentDraft(expected, draft)
                        draft = session.withText(expected, id, formatted)
                        notice = "Text updated in draft; Validate / Apply when ready"
                    })
                } catch (failure: Exception) { error = failure.message }
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(catalogText("Replace $label formatting using colors, gradients and styles. Replaces existing formatting.")))
        }
        treeNodes = try { NbtEditorTree.parse(draft) }
        catch (failure: Exception) { error = failure.message; emptyList() }
        val rootWidth = (panelWidth / 2 - 4).coerceAtLeast(1)
        branches[emptyList()] = addRenderableWidget(catalogButton(if (emptyList<String>() in collapsed) "▶ Item /" else "▼ Item /", left, 82, rootWidth) { toggleBranch(emptyList()) })
        val treeActionWidth = ((panelWidth - rootWidth - 12) / 2).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Expand all", left + rootWidth + 4, 82, treeActionWidth) {
            retainedFields = retainedFields + fields.mapValues { it.value.value }
            collapsed.clear(); rebuildWidgets()
        })
        addRenderableWidget(catalogButton("Collapse all", left + rootWidth + treeActionWidth + 8, 82, treeActionWidth) {
            retainedFields = retainedFields + fields.mapValues { it.value.value }
            collapsed.addAll(treeNodes.filter { it.container }.map { it.path }); rowOffset = 0; scrollRemainder = 0.0; rebuildWidgets()
        })
        val nodes = treeNodes.filter { node -> node.path.isNotEmpty() && collapsed.none { node.path.size > it.size && node.path.take(it.size) == it } }
        val rows = ((height - 194) / 24).coerceAtLeast(1)
        treeRowCount = nodes.size
        visibleRowCount = rows
        rowOffset = rowOffset.coerceIn(0, (nodes.size - rows).coerceAtLeast(0))
        visibleTreeRows = nodes.drop(rowOffset).take(rows)
        val byPath = treeNodes.associateBy { it.path }
        val lastSibling = treeNodes.filter { it.path.isNotEmpty() }.groupBy { it.path.dropLast(1) }.mapValues { it.value.last().path }
        treeGuides = buildList {
            visibleTreeRows.forEachIndexed { index, node ->
                val y = 106 + index * 24
                val depth = minOf(node.depth, 8)
                val inset = (depth * 12).coerceAtMost((panelWidth / 3).coerceAtLeast(0))
                add(intArrayOf(left + inset - 7, y + 10, left + inset - 1, y + 11))
                for (level in 1..depth) {
                    val ancestor = node.path.take(level)
                    val continues = byPath.containsKey(ancestor) && lastSibling[ancestor.dropLast(1)] != ancestor
                    if (level == depth || continues) {
                        val x = left + (level * 12).coerceAtMost((panelWidth / 3).coerceAtLeast(0)) - 7
                        add(intArrayOf(x, y - 4, x + 1, if (continues) y + 24 else y + 11))
                    }
                }
            }
        }
        visibleTreeRows.forEachIndexed { index, node ->
            val y = 106 + index * 24
            val indent = (minOf(node.depth, 8) * 12).coerceAtMost((panelWidth / 3).coerceAtLeast(0))
            val labelWidth = (panelWidth * 2 / 5).coerceAtLeast(1)
            val label = "${if (node.path in collapsed) "▶ " else "▼ "}${node.label} /"
            if (node.container) {
                val component = node.path.size == 2 && node.path.first() == "components"
                branches[node.path] = addRenderableWidget(catalogButton(label, left + indent, y, (panelWidth - indent - 8 - if (component) 64 else 0).coerceAtLeast(1)) {
                    toggleBranch(node.path)
                }).also { it.setTooltip(net.minecraft.client.gui.components.Tooltip.create(catalogText(node.type))) }
                if (component) addRenderableWidget(catalogButton("Edit", left + panelWidth - 68, y, 60) { editComponent(node.path.last().removePrefix("!")) })
            } else {
                addRenderableWidget(catalogButton(node.label, left + indent, y, (labelWidth - indent - 4).coerceAtLeast(1)) {
                    if (node.path.size == 2 && node.path.first() == "components") editComponent(node.path.last().removePrefix("!"))
                    else fields[node.path]?.let { setFocused(it); it.moveCursorToEnd(false) }
                })
                val box = addRenderableWidget(SpotlightEditBox(font, left + labelWidth, y, (panelWidth - labelWidth - 8).coerceAtLeast(1), 20, catalogText(node.path.joinToString(" / "))))
                box.setMaxLength(32768)
                val hint = zone.hory.spotlight.core.NbtCompletion.typeHint(node.type)
                box.setHint(catalogText(hint))
                box.setTooltip(net.minecraft.client.gui.components.Tooltip.create(catalogText("${node.path.joinToString(" / ")}\n$hint")))
                box.value = retainedFields[node.path] ?: draft.substring(node.start, node.end)
                box.setResponder { error = null; notice = null; updateGhost(node, box) }
                fields[node.path] = box
            }
        }
        val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
        addRenderableWidget(catalogButton(if (saveDraft == null) "Apply" else "Use draft", left, height - 58, half) { apply() }).active = saveDraft != null || minecraft!!.player?.abilities?.instabuild == true
        addRenderableWidget(catalogButton("Back", left + half + 4, height - 58, half) { onClose() })
    }

    private fun focusedHint(): String {
        val nodes = runCatching { NbtEditorTree.parse(draft) }.getOrDefault(emptyList())
        val node = nodes.firstOrNull { fields[it.path]?.isFocused == true } ?: return "Expand folders · edit values · checked automatically on save"
        val box = fields.getValue(node.path)
                val document = draft.replaceRange(node.start, node.end, box.value)
                val hint = runCatching { session.hint(document, node.start + box.cursorPosition) }
                    .getOrDefault(zone.hory.spotlight.core.NbtCompletion.typeHint(node.type))
                return "${node.path.joinToString(" / ")} · $hint"
    }

    private fun options(node: NbtEditorNode, box: EditBox): List<String> {
        if (box.highlighted.isNotEmpty()) return emptyList()
        val componentIndex = node.path.indexOf("components")
        val component = if (componentIndex >= 0) node.path.getOrNull(componentIndex + 1) else node.path.getOrNull(1)
        val relative = if (componentIndex >= 0) node.path.drop(componentIndex + 2) else node.path.drop(2)
        val registryId = component?.let { zone.hory.spotlight.core.ComponentMenus.registry(it, relative) }
        val referenceOptions = registryId?.let { id -> runCatching {
            if (id == "dimension") zone.hory.spotlight.platform.CommandCatalog.catalog(zone.hory.spotlight.platform.SelectionKind.DIMENSIONS).map { it.value }
            else zone.hory.spotlight.platform.CommandCatalog.registry(id)?.let {
                zone.hory.spotlight.platform.CommandCatalog.entries(it, zone.hory.spotlight.platform.SelectionKind.REGISTRY).map { row -> row.value }
            }.orEmpty()
        }.getOrDefault(emptyList()) }.orEmpty()
        if (referenceOptions.isNotEmpty()) return searchComponentIds(ItemComponentForms.text(box.value), referenceOptions)
            .map(ItemComponentForms::quote).filter { it != box.value }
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

    private fun addComponent() = editComponent("")

    private fun editComponent(id: String) {
        if (!flush()) return
        val expected = draft
        try {
            openItemComponentEditor(this, session, expected, id) { next ->
                requireCurrentComponentDraft(expected, draft)
                session.validate(next); draft = next
                notice = "Component updated"
            }
        } catch (failure: Exception) { error = failure.message }
    }

    private fun apply() {
        if (completed || minecraft!!.screen !== this) return
        if (!flush()) return
        try { session.validate(draft) } catch (failure: Exception) { error = failure.message; return }
        if (saveDraft != null) {
            try { saveDraft.invoke(draft); completed = true; minecraft!!.setScreen(parent) }
            catch (failure: Exception) { error = failure.message }
            return
        }
        if (draft == session.originalText) { notice = "No changes to apply"; return }
        try {
            session.apply(draft)
            completed = true
            ToastManager.show("Item editor", "Item archived; update sent")
            minecraft!!.setScreen(parent)
        } catch (failure: Exception) { error = failure.message ?: "Could not apply item; draft preserved" }
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        refreshDropdown()
        if (!primaryModifier(event) && dropdown.key(event)) return true
        if (event.isEscape) { onClose(); return true }
        if (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN) {
            return scrollTree(if (event.key() == InputConstants.KEY_PAGEUP) visibleRowCount.toDouble() else -visibleRowCount.toDouble())
        }
        val branch = branches.entries.firstOrNull { it.value === focused }?.key
        if (branch != null && (event.key() == InputConstants.KEY_LEFT || event.key() == InputConstants.KEY_RIGHT)) {
            if (event.key() == InputConstants.KEY_LEFT) {
                if (branch !in collapsed) toggleBranch(branch)
                else branches[branch.dropLast(1)]?.let { setFocused(it) }
            } else if (branch in collapsed) toggleBranch(branch)
            else branches.entries.firstOrNull { it.key.size == branch.size + 1 && it.key.take(branch.size) == branch }?.value?.let { setFocused(it) }
            return true
        }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) && (focused is EditBox || focused == null || primaryModifier(event)) && !event.hasShiftDown() && !event.hasAltDown()) { apply(); return true }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun mouseClicked(x: Double, y: Double, button: Int): Boolean =
        dropdown.click(MouseButtonEvent(x, y, button)) || super.mouseClicked(x, y, button)

    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) ||
            (x >= left && x < left + panelWidth && y >= 106 && y < 106 + visibleRowCount * 24 && scrollTree(vertical)) ||
            super.mouseScrolled(x, y, horizontal, vertical)

    override fun onClose() {
        retainedFields = retainedFields + fields.mapValues { it.value.value }
                val changed = draft != initial || retainedFields.any { (path, input) ->
            val node = runCatching { NbtEditorTree.parse(draft).single { it.path == path } }.getOrNull()
            node == null || draft.substring(node.start, node.end) != input
        }
        if (!changed) minecraft!!.setScreen(parent)
        else minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Discard unsaved item edits?", "Cancel keeps the draft; no item changes sent.", "Discard") { minecraft!!.setScreen(parent) })
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogText("Item components · ${if (treeRowCount == 0) 0 else rowOffset + 1}–${rowOffset + visibleTreeRows.size} / $treeRowCount"), left, 10, SpotlightTheme.color(0xFFF2F5FC))
        val guide = SpotlightTheme.color(0xFF415877)
        if (visibleTreeRows.isNotEmpty()) graphics.fill(left + 5, 102, left + 6, 106 + visibleTreeRows.size * 24 - 14, guide)
        treeGuides.forEach { line -> graphics.fill(line[0], line[1], line[2], line[3], guide) }
        if (treeRowCount > visibleRowCount) {
            val trackHeight = visibleRowCount * 24 - 4
            val thumbHeight = (trackHeight * visibleRowCount / treeRowCount).coerceAtLeast(12).coerceAtMost(trackHeight)
            val thumbY = 106 + (trackHeight - thumbHeight) * rowOffset / (treeRowCount - visibleRowCount)
            graphics.fill(left + panelWidth - 4, 106, left + panelWidth - 2, 106 + trackHeight, guide)
            graphics.fill(left + panelWidth - 5, thumbY, left + panelWidth - 1, thumbY + thumbHeight, SpotlightTheme.color(0xFF81B8FF))
        }
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogClip(font, error ?: notice ?: focusedHint(), panelWidth), left, height - 80, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        catalogHints(graphics, font, width, height, "Scroll / PgUp/PgDn Browse · Left/Right Fold · Enter Save · Esc Back")
        fields.values.firstOrNull { it.isFocused }?.let { dropdown.render(graphics, font, it.x, it.y + 20, width, height) }
        menuEnd(graphics)
    }
}
