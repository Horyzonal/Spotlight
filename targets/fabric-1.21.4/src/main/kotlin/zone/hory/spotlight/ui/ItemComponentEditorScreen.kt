package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.core.ComponentMenus
import zone.hory.spotlight.core.NbtEditorTree
import zone.hory.spotlight.core.NbtEditorNode
import zone.hory.spotlight.platform.ItemNbtEditor
import zone.hory.spotlight.platform.SpotlightClipboard

internal fun openItemComponentEditor(
    parent: Screen?, session: ItemNbtEditor.Session,
    initial: String, componentId: String, saveDraft: (String) -> Unit,
) {
    val common = when (componentId) {
        "minecraft:food", "minecraft:consumable" -> if (session.supportsConsumable()) "edible" else null
        "minecraft:item_model" -> if (session.supportsItemModel()) "item_model" else null
        "minecraft:max_stack_size" -> "stack_size"
        "minecraft:unbreakable" -> "unbreakable"
        "minecraft:damage", "minecraft:max_damage" -> "durability"
        "minecraft:dyed_color" -> "dyed_color"
        "minecraft:enchantment_glint_override" -> "glint"
        else -> null
    }
    if (common != null) {
        openItemQuickEdit(parent, session, common, initial, saveDraft)
        return
    }
    if (componentId in listOf("minecraft:container", "minecraft:bundle_contents", "minecraft:charged_projectiles")) {
        openItemContainerEditor(parent, session, initial, componentId, saveDraft)
        return
    }
    Minecraft.getInstance().setScreen(
        if (componentId.isBlank()) ItemComponentBrowser(parent, session, initial, saveDraft)
        else ItemComponentEditorScreen(parent, session, initial, componentId, saveDraft)
    )
}

internal fun containerSavedParent(parent: Screen?): Screen? =
    if (parent is ItemComponentBrowser) parent.savedParent() else parent

internal fun openItemComponentFields(
    parent: Screen?, session: ItemNbtEditor.Session, initial: String, id: String, saveDraft: (String) -> Unit,
) {
    Minecraft.getInstance().setScreen(ItemComponentEditorScreen(parent, session, initial, id, saveDraft))
}

internal fun searchComponentIds(query: String, ids: List<String>): List<String> =
    zone.hory.spotlight.core.Fuzzy.search(query, ids.map {
        zone.hory.spotlight.core.Entry(it, it.substringAfter(":").replace("_", " "), it)
    }, limit = ids.size).map { it.id }

private class ItemComponentBrowser(
    private val parent: Screen?, private val session: ItemNbtEditor.Session,
    private val initial: String, private val saveDraft: (String) -> Unit,
) : Screen(catalogText("Add / Edit components")) {
    private var draft = initial
    private var query = ""
    private var focusedId: String? = null
    private var rowOffset = 0
    private var rowCapacity = 1
    private var resultCount = 0
    private var wheelRemainder = 0.0
    private var error: String? = null
    private val resultWidgets = mutableListOf<net.minecraft.client.gui.components.AbstractWidget>()
    override fun isPauseScreen() = false
    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {}
    override fun onClose() { minecraft!!.setScreen(parent) }
    fun savedParent(): Screen? = parent
    override fun init() {
        val w = minOf(720, (width - 24).coerceAtLeast(1)); val x = (width - w) / 2
        val search = addRenderableWidget(SpotlightEditBox(font, x, 32, w, 20, catalogText("Search components")))
        search.setMaxLength(256); search.value = query
        resultWidgets.clear()
        search.setResponder { query = it; rowOffset = 0; focusedId = null; refreshRows() }
        refreshRows()
        if (focusedId == null) setInitialFocus(search)
    }

    private fun refreshRows() {
        resultWidgets.forEach(::removeWidget)
        resultWidgets.clear()
        error = null
        val w = minOf(720, (width - 24).coerceAtLeast(1)); val x = (width - w) / 2
        val ids = runCatching { searchComponentIds(query, session.componentIds()) }
            .onFailure { error = it.message }.getOrDefault(emptyList())
        val rows = ((height - 124) / 24).coerceAtLeast(1)
        rowCapacity = rows
        resultCount = ids.size
        rowOffset = rowOffset.coerceIn(0, (ids.size - rows).coerceAtLeast(0))
        ids.drop(rowOffset).take(rows).forEachIndexed { index, id ->
            val editable = runCatching { session.componentEditable(id) }.getOrDefault(false)
            val suitability = session.componentSuitability(draft, id)
            resultWidgets += addRenderableWidget(catalogButton(if (!editable) "$id · read-only" else if (suitability != null) "$id · unusual" else id, x, 56 + index * 24, w) {
                focusedId = id
                val expected = draft
                try {
                    openItemComponentEditor(this, session, expected, id) { next ->
                        requireCurrentComponentDraft(expected, draft)
                        saveDraft(next); draft = next
                    }
                } catch (failure: Exception) { error = failure.message }
            }).also { button ->
                (button as? SpotlightButton)?.subdued = suitability != null
                if (focusedId == id) setInitialFocus(button)
                button.setTooltip(Tooltip.create(catalogText(if (!editable) "Read-only on this version" else suitability?.let { "$it; adding is still allowed" } ?: "Edit component")))
            }
        }
        resultWidgets += addRenderableWidget(catalogButton("Back", x, height - 42, w) { onClose() })
    }
    private fun scrollResults(amount: Double): Boolean {
        if (!amount.isFinite() || amount == 0.0 || resultCount <= rowCapacity) return false
        wheelRemainder -= amount
        val delta = wheelRemainder.toInt(); wheelRemainder -= delta
        rowOffset = (rowOffset.toLong() + delta).coerceIn(0L, (resultCount - rowCapacity).toLong()).toInt()
        if (delta != 0) refreshRows()
        return true
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN) {
            return scrollResults(if (event.key() == InputConstants.KEY_PAGEUP) rowCapacity.toDouble() else -rowCapacity.toDouble())
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        (y >= 56 && y < height - 62 && scrollResults(vertical)) || super.mouseScrolled(x, y, horizontal, vertical)

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722)); menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, "Loaded components · ${session.original.hoverName.string} · ${net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(session.original.item)}", width - 24), 12, 12, SpotlightTheme.color(0xFFF2F5FC))
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogClip(font, error ?: "$resultCount matches", width - 24), 12, height - 62, SpotlightTheme.color(0xFF9DADC3))
        menuEnd(graphics)
    }
}

private class ItemComponentEditorScreen(
    private val parent: Screen?, private val session: ItemNbtEditor.Session,
    private val initial: String, private val id: String, private val saveDraft: (String) -> Unit,
) : Screen(catalogText(id.removePrefix("minecraft:").replace("_", " "))) {
    private val editable = session.componentEditable(id)
    private val before = if (editable) session.componentValue(initial, id) else null
    private val openingValue = ItemComponentForms.componentOverride(initial, id) ?: before.orEmpty()
    private val formShape by lazy { zone.hory.spotlight.core.ComponentMenus.combine(session.componentFormShape(id), zone.hory.spotlight.core.ComponentMenus.shape(id)) }
    private fun fieldShape(path: List<String>): zone.hory.spotlight.core.NbtShape? {
        if (id == "minecraft:block_state" || id == "BlockStateTag") {
            val block = (session.validate(itemDraft).item as? net.minecraft.world.item.BlockItem)?.block
            if (block != null) {
                val properties = block.stateDefinition.properties.associate { property ->
                    property.name to blockPropertyShape(property)
                }
                return zone.hory.spotlight.core.ComponentMenus.at(zone.hory.spotlight.core.NbtShape("compound", keys = properties), path)
            }
        }
        val base = zone.hory.spotlight.core.ComponentMenus.at(formShape, path)
        val holderRegistry = zone.hory.spotlight.core.ComponentMenus.tagRegistry(id, path)
        if (holderRegistry != null && id !in listOf("minecraft:damage_resistant", "minecraft:provides_banner_patterns") && path != listOf("bypassed_by")) {
            val node = runCatching { NbtEditorTree.parse(value).single { it.path == path } }.getOrNull()
            if (node?.type == "list") return zone.hory.spotlight.core.NbtShape("list", element = zone.hory.spotlight.core.NbtShape("string"))
        }
        if (id !in listOf("minecraft:consumable", "minecraft:death_protection")) return base
        val nodes = runCatching { NbtEditorTree.parse(value) }.getOrDefault(emptyList())
        for (size in path.size downTo 0) {
            val parent = path.take(size)
            val type = nodes.firstOrNull { it.path == parent + "type" } ?: continue
            val effect = zone.hory.spotlight.core.ComponentMenus.consumeEffect(ItemComponentForms.text(value.substring(type.start, type.end))) ?: continue
            return zone.hory.spotlight.core.ComponentMenus.at(effect, path.drop(size)) ?: base
        }
        return base
    }
    private fun <T : Comparable<T>> blockPropertyShape(property: net.minecraft.world.level.block.state.properties.Property<T>) =
        zone.hory.spotlight.core.NbtShape("string", choices = property.possibleValues.map { ItemComponentForms.quote(property.getName(it)) })

    private var prepared = false
    private var itemDraft = initial
    private var value = openingValue
    private var advanced = false
    private var path = emptyList<String>()
    private var rowOffset = 0
    private var valueRowCount = 0
    private var valueRowCapacity = 1
    private var wheelRemainder = 0.0
    private val inputs = linkedMapOf<List<String>, String>()
    private val fieldBoxes = linkedMapOf<List<String>, net.minecraft.client.gui.components.EditBox>()
    private val dropdown = NbtSuggestionsDropdown()
    private var newKey = ""
    private var error: String? = null
    private var notice: String? = null
    private var left = 0
    private var panelWidth = 0

    private var revision = 0
    private var completed = false

    private fun childGuard(): () -> Unit {
        val expectedRevision = revision
        val expectedPath = path
        val expectedDraft = itemDraft
        return {
            check(!completed && revision == expectedRevision && path == expectedPath && itemDraft == expectedDraft) {
                "Draft changed; reopen this picker to continue"
            }
        }
    }

    override fun isPauseScreen() = false
    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {}

    private val nativeDefaults by lazy {
        val registry = net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_TYPE
        val type = registry.firstOrNull { registry.getKey(it).toString() == id }
        if (type == null) emptyList() else nativeDefaultValues(type)
    }

    private fun <T : Any> nativeDefaultValues(type: net.minecraft.core.component.DataComponentType<T>): List<Pair<String, String>> {
        val codec = type.codec() ?: return emptyList()
        val level = Minecraft.getInstance().level ?: return emptyList()
        val ops = level.registryAccess().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE)
        val found = linkedMapOf<String, String>()
        for (item in net.minecraft.core.registries.BuiltInRegistries.ITEM) {
            val component = item.defaultInstance.get(type) ?: continue
            val encoded = runCatching { codec.encodeStart(ops, component).getOrThrow().toString() }.getOrNull() ?: continue
            if (encoded !in found && runCatching { session.withComponent(itemDraft, id, encoded) }.isSuccess) {
                found[encoded] = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).toString()
                if (found.size == 16) break
            }
        }
        return found.map { (encoded, source) -> source to encoded }
    }

    private val creationDefault by lazy {
        ItemComponentForms.creationCandidates(id).firstOrNull { candidate ->
            runCatching { session.withComponent(itemDraft, id, candidate) }.isSuccess
        }
    }

    private var defaultIndex = 0

    private fun editableValue(text: String): String =
        ItemComponentForms.componentOverride(text, id) ?: session.componentValue(text, id).orEmpty()

    private fun formattedPath(candidate: List<String>): Boolean = when (id) {
        "minecraft:custom_name", "minecraft:item_name", "Name" -> candidate.isEmpty()
        "minecraft:lore", "Lore" -> candidate.size == 1 && candidate[0].toIntOrNull() != null
        "minecraft:written_book_content" -> candidate.size in 2..3 && candidate[0] == "pages" && candidate[1].toIntOrNull() != null &&
            (candidate.size == 2 && NbtEditorTree.parse(value).none { it.path == candidate + "raw" } || candidate.size == 3 && candidate[2] in listOf("raw", "filtered"))
        "pages" -> session.original.item === net.minecraft.world.item.Items.WRITTEN_BOOK && candidate.size == 1 && candidate[0].toIntOrNull() != null
        else -> false
    }

    private fun editFormattedField(selectedPath: List<String>) {
        if (!flush()) return
        attempt {
            val selected = NbtEditorTree.parse(value).single { it.path == selectedPath }
            val text = session.formattedValueText(value.substring(selected.start, selected.end))
            val guard = childGuard()
            minecraft!!.setScreen(TextEditorScreen(this, text) { formatted ->
                guard()
                val next = ItemComponentForms.replace(value, selected, session.formattedValue(formatted))
                nativeValue(next)
                value = next; inputs.clear(); revision++
            })
        }
    }

    private fun attempt(action: () -> Unit) {
        try { action(); error = null }
        catch (failure: Exception) { error = failure.message ?: "Invalid value; draft preserved" }
    }

    private fun flush(): Boolean {
        return try {
            var next = value
            for ((key, input) in inputs) {
                val node = NbtEditorTree.parse(next).single { it.path == key }
                val type = if (node.type == "string" && key.isEmpty() && id in listOf("minecraft:item_model", "minecraft:tooltip_style")) "resource_id" else node.type
                val encoded = ItemComponentForms.scalar(type, input)
                ItemComponentForms.checkSemanticNumber(id, key, encoded)
                next = ItemComponentForms.replace(next, node, encoded)
            }
            nativeValue(next)
            if (value != next) revision++
            value = next; inputs.clear(); error = null; true
        } catch (failure: Exception) { error = failure.message ?: "Invalid field; draft preserved"; false }
    }

    private fun nativeValue(encoded: String): String {
        NbtEditorTree.parse(encoded)
        zone.hory.spotlight.platform.ItemNbtInputGuard.validate("{value:$encoded}")
        net.minecraft.nbt.TagParser.parseTag("{value:$encoded}")
        return encoded
    }

    private fun mutate(action: (String) -> String) {
        if (!flush()) return
        attempt {
            val node = NbtEditorTree.parse(value).single { it.path == path }
            val replacement = action(value.substring(node.start, node.end))
            val next = ItemComponentForms.replace(value, node, replacement)
            nativeValue(next)
            value = next; revision++
            rebuildWidgets()
        }
    }

    override fun init() {
        fieldBoxes.clear()
        dropdown.update(null, emptyList()) {}
        if (!prepared) {
            prepared = true
            if (editable && value.isBlank()) {
                val candidate = creationDefault ?: fieldShape(emptyList())?.let { zone.hory.spotlight.core.ComponentMenus.initial(it) } ?: nativeDefaults.firstOrNull()?.second
                if (candidate != null) { value = candidate; notice = "New component; review before saving" }
            }
            advanced = !editable || fieldShape(emptyList()) == null || value.isBlank() || runCatching { NbtEditorTree.parse(value).any { it.type == "primitive" } }.getOrDefault(true)
        }
        panelWidth = minOf(820, (width - 24).coerceAtLeast(1)); left = (width - panelWidth) / 2
        if (height < 240 || width < 320) {
            notice = "Resize to at least 320 × 240; draft and invalid input retained"
            addRenderableWidget(catalogButton("Back", left, height - 54, panelWidth) { onClose() })
            return
        }
        val quarter = ((panelWidth - 12) / 4).coerceAtLeast(1)
        addRenderableWidget(catalogButton(if (advanced) "Fields" else "SNBT", left, 52, quarter) {
            if (flush()) { advanced = !advanced; path = emptyList(); rowOffset = 0; wheelRemainder = 0.0; rebuildWidgets() }
        }).active = editable
        addRenderableWidget(catalogButton("Copy before", left + quarter + 4, 52, quarter) { SpotlightClipboard.copy(before ?: "<absent>") }).active = editable
        addRenderableWidget(catalogButton("Copy after", left + (quarter + 4) * 2, 52, quarter) { if (flush()) SpotlightClipboard.copy(value) }).active = editable
        addRenderableWidget(catalogButton("Copy item", left + (quarter + 4) * 3, 52, quarter) { preview(copy = true) }).active = editable
        addRenderableWidget(catalogButton("Up", left, 76, quarter) { if (flush()) { path = path.dropLast(1); rowOffset = 0; rebuildWidgets() } }).active = editable && !advanced && path.isNotEmpty()
        if (path.isEmpty() && id in listOf("minecraft:custom_name", "minecraft:item_name", "minecraft:lore")) {
            addRenderableWidget(catalogButton("Text editor", left + quarter + 4, 76, quarter) {
                if (flush()) attempt {
                    val guard = childGuard()
                    val expected = session.withComponent(itemDraft, id, value)
                    val text = session.textDraft(expected, id)
                    minecraft!!.setScreen(TextEditorScreen(this, text) { formatted ->
                        guard()
                        val next = session.withText(expected, id, formatted)
                        itemDraft = next
                        value = editableValue(next)
                        inputs.clear(); revision++
                    })
                }
            }).setTooltip(Tooltip.create(catalogText("Replace text formatting deliberately; existing rich formatting is not imported")))
        } else if (!advanced && formattedPath(path)) {
            addRenderableWidget(catalogButton("Text editor", left + quarter + 4, 76, quarter) { editFormattedField(path) })
                .setTooltip(Tooltip.create(catalogText("Replace this entry's formatting; other lines/pages and filtered text stay unchanged")))
        }
        addRenderableWidget(catalogButton("Preview", left + (quarter + 4) * 2, 76, quarter) { preview(copy = false) }).active = editable
        addRenderableWidget(catalogButton("Back", left + (quarter + 4) * 3, 76, quarter) { onClose() })

        if (!editable) {
            notice = "Read-only on this version"
        } else if (advanced) {
            val box = addRenderableWidget(SpotlightEditBox(font, left, 100, panelWidth, 20, catalogText("Advanced component value SNBT")))
            box.setMaxLength(NbtEditorTree.MAX_INPUT); box.value = value
            box.setResponder { value = it; revision++; error = null }
            if (before == null && value.isBlank() && id.startsWith("minecraft:")) {
                addRenderableWidget(catalogButton("Create component", left, height - 112, panelWidth) {
                    attempt {
                        val candidates = creationDefault?.let { listOf("new component" to it) } ?: nativeDefaults
                        require(candidates.isNotEmpty()) { "No compatible native default; edit this component in Advanced SNBT" }
                        val (source, encoded) = candidates[defaultIndex.mod(candidates.size)]
                        defaultIndex++
                        value = encoded; inputs.clear(); revision++; advanced = false; path = emptyList()
                        notice = "Draft source: $source; review before saving"
                        rebuildWidgets()
                    }
                })
            }
        } else {
            attempt { addValueControls() }
        }
        val third = ((panelWidth - 8) / 3).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Set override", left, height - 48, third) { submit(ItemComponentAction.SET) }).active = editable
        addRenderableWidget(catalogButton("Remove component", left + third + 4, height - 48, third) { submit(ItemComponentAction.REMOVE) }).active = editable
        addRenderableWidget(catalogButton("Reset to item default", left + (third + 4) * 2, height - 48, third) { submit(ItemComponentAction.RESET) }).active = editable
    }

    private fun registryChoices(registry: String, tags: Boolean = false): List<String> = runCatching {
        if (registry == "dimension") return@runCatching zone.hory.spotlight.platform.CommandCatalog
            .catalog(zone.hory.spotlight.platform.SelectionKind.DIMENSIONS).map { ItemComponentForms.quote(it.value) }
        zone.hory.spotlight.platform.CommandCatalog.registry(registry)?.let { source ->
            zone.hory.spotlight.platform.CommandCatalog.entries(source, zone.hory.spotlight.platform.SelectionKind.REGISTRY, tags = tags).map { ItemComponentForms.quote(it.value) }
        }.orEmpty()
    }.getOrDefault(emptyList())

    private fun nativeChoices(node: NbtEditorNode): List<String> {
        val schema = fieldShape(node.path)?.choices.orEmpty()
        val references = zone.hory.spotlight.core.ComponentMenus.registry(id, node.path)?.let { registryChoices(it) }.orEmpty()
        val observed = runCatching {
            val document = value.replaceRange(node.start, node.end, "")
            session.componentCandidates(id, document, node.start).filter { it.start == node.start && it.end == node.start }
                .map { it.value }.filter { runCatching { NbtEditorTree.parse(it) }.isSuccess }
        }.getOrDefault(emptyList())
        val tags = zone.hory.spotlight.core.ComponentMenus.tagRegistry(id, node.path)?.let { registryChoices(it, tags = true) }.orEmpty()
        return (schema + references + tags + observed).distinct()
    }

    private fun semanticEntries(): List<Pair<String, String>> {
        val nodes = NbtEditorTree.parse(value)
        val root = nodes.single { it.path == path }
        if (root.type != "list") return emptyList()
        val family = id.removePrefix("minecraft:")
        val field = path.lastOrNull()
        val candidates = when {
            family in listOf("consumable", "death_protection") && field in listOf("on_consume_effects", "death_effects") -> listOf(
                "Apply status effects" to "{type:\"minecraft:apply_effects\",effects:[],probability:1f}",
                "Remove status effects" to "{type:\"minecraft:remove_effects\",effects:[]}",
                "Clear all status effects" to "{type:\"minecraft:clear_all_effects\"}",
                "Random teleport" to "{type:\"minecraft:teleport_randomly\",diameter:16f}",
                "Play sound" to "{type:\"minecraft:play_sound\",sound:\"minecraft:entity.generic.eat\"}",
            )
            family == "food" && field == "effects" -> listOf(
                "Status effect" to "{effect:{id:\"minecraft:speed\",duration:200,amplifier:0},probability:1f}")
            family == "potion_contents" && field == "custom_effects" -> listOf(
                "Status effect" to "{id:\"minecraft:speed\",duration:200,amplifier:0}")
            family == "suspicious_stew_effects" && path.isEmpty() -> listOf(
                "Status effect" to "{id:\"minecraft:speed\",duration:200}")
            else -> emptyList()
        }
        return candidates.filter { (_, candidate) ->
            runCatching {
                val list = value.substring(root.start, root.end)
                val replacement = list.dropLast(1) + (if (ItemComponentForms.children(list).isEmpty()) "" else ",") + candidate + "]"
                val updated = ItemComponentForms.replace(value, root, replacement)
                session.withComponent(itemDraft, id, updated)
            }.isSuccess
        }
    }

    private fun addValueControls() {
        val nodes = NbtEditorTree.parse(value)
        val root = nodes.single { it.path == path }
        val children = if (root.container) nodes.filter { it.path.size == path.size + 1 && it.path.take(path.size) == path } else listOf(root)
        val expected = fieldShape(path)
        val mapRegistry = ComponentMenus.mapRegistry(id, path)?.takeUnless { expected?.keys?.containsKey("levels") == true }
        val mapAction = ComponentMenus.mapAction(id, path)
        val listAction = ComponentMenus.listAction(id, path)
        val fixed = if (root.type == "compound" && mapAction == null) expected?.keys.orEmpty().filterKeys { key ->
            mapRegistry == null || key == "show_in_tooltip"
        } else emptyMap()
        val present = children.associateBy { it.label }
        val fields = fixed.map { (key, shape) -> present[key] ?: NbtEditorNode(path + key, key, -1, -1,
            root.depth + 1, shape.type in listOf("compound", "list"), shape.type) } + children.filterNot { it.label in fixed }
        val rows = ((height - 232) / 28 + 1).coerceAtLeast(1)
        valueRowCount = fields.size
        valueRowCapacity = rows
        rowOffset = rowOffset.coerceIn(0, (fields.size - rows).coerceAtLeast(0))
        fields.drop(rowOffset).take(rows).forEachIndexed { index, node ->
            val y = 100 + index * 28
            if (node.start < 0) {
                val shape = fixed.getValue(node.label)
                addRenderableWidget(catalogButton(node.label.replace('_', ' ') + " · not set", left, y, panelWidth) {
                    val addition = ComponentMenus.initialField(node.label, shape)
                    mutate { compound -> ItemComponentForms.put(compound, node.label, addition) }
                }).also { button ->
                    button.active = shape.type != "tag"
                    button.setTooltip(Tooltip.create(catalogText("Optional · " + shape.type)))
                }
                return@forEachIndexed
            }
            val raw = value.substring(node.start, node.end)
            val removable = when (root.type) {
                "compound" -> node.label !in fixed && (mapRegistry != null || mapAction != null)
                "list" -> listAction != null
                else -> root.type.endsWith("_array") && listAction == "Add color"
            }
            val fieldWidth = panelWidth - if (removable) 104 else 0
            val labelWidth = panelWidth / 3
            if (node.container) {
                val label = if (root.type == "list" && listAction != null) {
                    listAction.removePrefix("Add ").replaceFirstChar { it.uppercase() } + " ${children.indexOf(node) + 1}"
                } else node.label
                addRenderableWidget(catalogButton(label, left, y, fieldWidth) {
                    if (flush()) { path = node.path; rowOffset = 0; rebuildWidgets() }
                }).setTooltip(Tooltip.create(catalogText(node.type)))
            } else {
                val choices = (fieldShape(node.path)?.choices.orEmpty() + nativeChoices(node)).distinct()
                val boolean = fieldShape(node.path)?.type == "boolean" || node.type == "boolean" || (choices.contains("true") && choices.contains("false"))
                addRenderableWidget(catalogButton(if (boolean) "${if (node.path.isEmpty()) id.removePrefix("minecraft:").replace("_", " ") else node.label}: ${if ((inputs[node.path] ?: raw) in listOf("true", "1b", "1")) "On" else "Off"}" else "${if (node.path.isEmpty()) id.removePrefix("minecraft:").replace("_", " ") else node.label}", left, y, if (boolean) fieldWidth else labelWidth - 4) {
                    if (boolean) {
                        val current = inputs[node.path] ?: raw
                        val next = current !in listOf("true", "1b", "1")
                        inputs[node.path] = if (node.type == "byte") (if (next) "1" else "0") else next.toString()
                        revision++; rebuildWidgets()
                    } else if (formattedPath(node.path)) {
                        editFormattedField(node.path)
                    } else if (flush()) attempt {
                        val current = NbtEditorTree.parse(value).single { it.path == node.path }
                        val options = (fieldShape(current.path)?.choices.orEmpty() + nativeChoices(current)).distinct()
                        require(options.isNotEmpty()) { "No choices available" }
                        val guard = childGuard()
                        minecraft!!.setScreen(ComponentChoiceScreen(this, options) { selected ->
                            guard()
                            val next = ItemComponentForms.replace(value, current, selected)
                            nativeValue(next); value = next; revision++
                        })
                    }
                }).also { button ->
                    button.active = boolean || formattedPath(node.path) || choices.isNotEmpty()
                    button.setTooltip(Tooltip.create(catalogText(if (boolean) "Toggle value" else if (formattedPath(node.path)) "Edit this text entry; replaces its formatting without changing other entries" else "Choose or type a value")))
                }
                if (!boolean) {
                val box = addRenderableWidget(SpotlightEditBox(font, left + labelWidth, y, (fieldWidth - labelWidth).coerceAtLeast(1), 20, catalogText("${node.label} · ${node.type} ${ItemComponentForms.fieldLabel(id, node.path)}")))
                box.setTooltip(Tooltip.create(catalogText("${node.path.joinToString(" / ")} · ${node.type} · ${ItemComponentForms.fieldLabel(id, node.path)}")))
                box.setMaxLength(NbtEditorTree.MAX_INPUT)
                box.value = inputs[node.path] ?: if (node.type == "string") ItemComponentForms.text(raw) else if (node.type in listOf("byte", "short", "long", "float", "double")) if (raw.lastOrNull()?.lowercaseChar() in listOf('b', 's', 'l', 'f', 'd')) raw.dropLast(1) else raw else raw
                box.setResponder { inputs[node.path] = it; revision++; error = null }
                fieldBoxes[node.path] = box
                }
            }
            if (removable) {
                val position = children.indexOf(node)
                addRenderableWidget(catalogButton("×", left + panelWidth - 100, y, 30) { mutate { ItemComponentForms.remove(it, position) } })
                if (root.type != "compound") {
                    addRenderableWidget(catalogButton("↑", left + panelWidth - 66, y, 30) { mutate { ItemComponentForms.move(it, position, -1) } }).active = position > 0
                    addRenderableWidget(catalogButton("↓", left + panelWidth - 32, y, 30) { mutate { ItemComponentForms.move(it, position, 1) } }).active = position + 1 < children.size
                }
            }
        }
        val tagRegistry = zone.hory.spotlight.core.ComponentMenus.tagRegistry(id, path)
        if (root.type == "list" && tagRegistry != null) {
            addRenderableWidget(catalogButton("Use registry tag", left, height - 112, panelWidth) {
                if (flush()) {
                    val guard = childGuard()
                    minecraft!!.setScreen(ComponentChoiceScreen(this, registryChoices(tagRegistry, tags = true)) { selected ->
                        guard()
                        mutate { selected }
                    })
                }
            }).setTooltip(Tooltip.create(catalogText("Replace this explicit list with one loaded registry tag; changes stay in the draft")))
        }
        if (root.type == "string" && tagRegistry != null &&
            id !in listOf("minecraft:damage_resistant", "minecraft:provides_banner_patterns") && path != listOf("bypassed_by")) {
            addRenderableWidget(catalogButton("Use explicit list", left, height - 112, panelWidth) {
                if (flush()) {
                    val guard = childGuard()
                    minecraft!!.setScreen(ComponentChoiceScreen(this, registryChoices(tagRegistry)) { selected ->
                        guard()
                        mutate { "[" + selected + "]" }
                    })
                }
            })
        }
        if (path.isEmpty() && id == "minecraft:lodestone_tracker") {
            addRenderableWidget(catalogButton("Use targeted block", left, height - 112, panelWidth) {
                if (flush()) attempt {
                    session.componentValue(itemDraft, id)
                    val client = Minecraft.getInstance()
                    val hit = client.hitResult as? net.minecraft.world.phys.BlockHitResult
                    require(hit != null && hit.type == net.minecraft.world.phys.HitResult.Type.BLOCK && client.level?.hasChunkAt(hit.blockPos) == true) {
                        "Aim at a loaded block within normal reach before opening the editor"
                    }
                    val pos = hit.blockPos
                    val targetNode = NbtEditorTree.parse(value).firstOrNull { it.path == listOf("target") }
                    var target = targetNode?.let { value.substring(it.start, it.end) } ?: "{}"
                    target = ItemComponentForms.put(target, "dimension", ItemComponentForms.quote(zone.hory.spotlight.platform.Spotlight.dimension()))
                    target = ItemComponentForms.put(target, "pos", "[I;" + pos.x + "," + pos.y + "," + pos.z + "]")
                    val next = ItemComponentForms.put(value, "target", target)
                    nativeValue(next)
                    value = next; inputs.clear(); revision++
                    notice = "Targeted block copied to draft; tracked flag unchanged"
                    rebuildWidgets()
                }
            })
        }
        if (root.container) {
            if (root.type == "compound" && mapRegistry != null) {
                addRenderableWidget(catalogButton("Add enchantment", left, height - 88, panelWidth) {
                    if (flush()) {
                        val guard = childGuard()
                        val options = registryChoices(mapRegistry).filter { encoded -> children.none { it.label == ItemComponentForms.text(encoded) } }
                        minecraft!!.setScreen(ComponentChoiceScreen(this, options) { selected ->
                            guard()
                            mutate { compound -> compound.dropLast(1) + (if (ItemComponentForms.children(compound).isEmpty()) "" else ",") + selected + ":1}" }
                        })
                    }
                })
            } else if (root.type == "int_array" && listAction == "Add color") {
                addRenderableWidget(catalogButton("Add color", left, height - 88, panelWidth) {
                    if (flush()) {
                        val guard = childGuard()
                        minecraft!!.setScreen(ColorPickerScreen(this, 0xFFFFFF) { rgb ->
                            guard()
                            mutate { array -> array.dropLast(1) + (if (ItemComponentForms.children(array).isEmpty()) "" else ",") + rgb.toString() + "]" }
                        })
                    }
                })
            } else if (root.type == "list" && listAction != null && (expected?.element != null || children.isNotEmpty())) {
                addRenderableWidget(catalogButton(listAction, left, height - 88, panelWidth) {
                    val effects = semanticEntries().toMap()
                    if (effects.isNotEmpty()) {
                        if (flush()) {
                            val guard = childGuard()
                            minecraft!!.setScreen(ComponentChoiceScreen(this, effects.keys.toList()) { selected ->
                                guard()
                                val entry = requireNotNull(effects[selected]) { "Effect unavailable; reopen the picker" }
                                mutate { list -> list.dropLast(1) + (if (ItemComponentForms.children(list).isEmpty()) "" else ",") + entry + "]" }
                            })
                        }
                        return@catalogButton
                    }
                    val element = expected?.element ?: zone.hory.spotlight.core.NbtShape(children.first().type)
                    val registry = zone.hory.spotlight.core.ComponentMenus.registry(id, path + "0")
                    if (element.type == "string" && registry != null) {
                        if (flush()) {
                            val guard = childGuard()
                            minecraft!!.setScreen(ComponentChoiceScreen(this, registryChoices(registry)) { selected ->
                                guard()
                                mutate { list -> list.dropLast(1) + (if (ItemComponentForms.children(list).isEmpty()) "" else ",") + selected + "]" }
                            })
                        }
                    } else {
                        val rule = id == "minecraft:tool" && path == listOf("rules")
                        val addition = if (rule) "{blocks:[]}" else ComponentMenus.initial(element)
                        mutate { list -> list.dropLast(1) + (if (ItemComponentForms.children(list).isEmpty()) "" else ",") + addition + "]" }
                        if (rule && error == null) { path = path + children.size.toString(); rowOffset = 0; rebuildWidgets() }
                    }
                })
            } else if (root.type == "compound" && mapAction != null && expected?.element != null) {
                val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
                val keyBox = addRenderableWidget(SpotlightEditBox(font, left, height - 88, half, 20, catalogText(if (id == "minecraft:map_decorations") "Decoration ID" else "Block ID")))
                keyBox.setMaxLength(256); keyBox.value = newKey; keyBox.setResponder { newKey = it }
                addRenderableWidget(catalogButton(mapAction, left + half + 4, height - 88, half) {
                    if (newKey.isBlank()) { error = "Enter an entry name"; return@catalogButton }
                    val addition = zone.hory.spotlight.core.ComponentMenus.initial(expected.element!!)
                    mutate { compound ->
                        require(ItemComponentForms.children(compound).none { it.label == newKey }) { "Entry already exists" }
                        compound.dropLast(1) + (if (ItemComponentForms.children(compound).isEmpty()) "" else ",") + ItemComponentForms.quote(newKey) + ":" + addition + "}"
                    }
                })
            } else if (root.type == "compound" && root.path.isEmpty() && expected?.keys?.isEmpty() == true &&
                id.removePrefix("minecraft:") in setOf("glider", "fire_resistant", "hide_tooltip", "hide_additional_tooltip", "waxed", "intangible_projectile")) {
                addRenderableWidget(catalogButton("Enabled: On · select to remove", left, height - 88, panelWidth) { submit(ItemComponentAction.REMOVE) })
            } else if (expected?.keys.isNullOrEmpty() && root.type == "compound" && children.isEmpty()) {
                notice = "Use Advanced SNBT to add unknown fields"
            }
        }
        if (path.isEmpty() && id in listOf("minecraft:use_remainder", "minecraft:sulfur_cube_content")) {
            addRenderableWidget(catalogButton("Choose nested item", left, height - 112, panelWidth) {
                if (flush()) {
                    val guard = childGuard()
                    val items = registryChoices("item").filter { it != ItemComponentForms.quote("minecraft:air") }
                    minecraft!!.setScreen(ComponentChoiceScreen(this, items) { selected ->
                        guard()
                        val item = "{id:" + selected + ",count:1}"
                        session.withComponent(itemDraft, id, item)
                        value = item; inputs.clear(); revision++
                    })
                }
            }).setTooltip(Tooltip.create(catalogText("Choosing another nested item replaces its draft data; changes remain local")))
        }


        val colorPath = when {
            id in listOf("minecraft:dyed_color", "minecraft:map_color", "MapColor") && path.isEmpty() && root.type == "int" -> emptyList()
            id == "minecraft:dyed_color" && path.isEmpty() && nodes.any { it.path == listOf("rgb") && it.type == "int" } -> listOf("rgb")
            id == "display" && path.isEmpty() && nodes.any { it.path == listOf("color") && it.type == "int" } -> listOf("color")
            path.lastOrNull() in listOf("colors", "fade_colors") && root.type == "int_array" -> null
            !root.container && root.type == "int" && root.label in listOf("color", "custom_color", "rgb") -> root.path
            else -> null
        }
        if (colorPath != null) {
            addRenderableWidget(catalogButton("Color picker · RGB", left, height - 112, panelWidth) {
                if (flush()) attempt {
                    val guard = childGuard()
                    val selected = NbtEditorTree.parse(value).single { it.path == colorPath }
                    val rgb = value.substring(selected.start, selected.end).toInt()
                    require(rgb in 0..0xFFFFFF) { "Color is outside RGB range; use Advanced to preserve its native representation" }
                    minecraft!!.setScreen(ColorPickerScreen(this, rgb) { color ->
                        guard()
                        value = ItemComponentForms.replace(value, selected, color.toString()); inputs.clear(); revision++
                    })
                }
            })
        }
    }

    private fun refreshDropdown() {
        val entry = fieldBoxes.entries.firstOrNull { it.value.isFocused }
        val box = entry?.value
        val node = entry?.let { field -> runCatching { NbtEditorTree.parse(value).single { it.path == field.key } }.getOrNull() }
        val options = if (node == null || box == null) emptyList() else {
            val choices = nativeChoices(node).map { encoded ->
                when (node.type) {
                    "string" -> ItemComponentForms.text(encoded)
                    "byte", "short", "long", "float", "double" -> if (encoded.lastOrNull()?.lowercaseChar() in listOf('b', 's', 'l', 'f', 'd')) encoded.dropLast(1) else encoded
                    else -> encoded
                }
            }
            searchComponentIds(box.value, choices).filter { it != box.value }
        }
        dropdown.update(box?.let { Triple(it, it.value, it.cursorPosition) }, options) { selected ->
            box?.let { it.value = selected; it.moveCursorToEnd(false); dropdown.preserveCycle(Triple(it, it.value, it.cursorPosition)) }
        }
    }

    override fun tick() { refreshDropdown() }

    private fun preview(copy: Boolean) {
        if (!flush()) return
        attempt {
            val next = session.withComponent(itemDraft, id, value)
            if (copy) SpotlightClipboard.copy(next)
            notice = if (copy) "Item data copied" else "Valid item data"
        }
    }

    private fun scrollFields(amount: Double): Boolean {
        if (advanced || !amount.isFinite() || amount == 0.0 || valueRowCount <= valueRowCapacity) return false
        wheelRemainder -= amount
        val delta = wheelRemainder.toInt()
        wheelRemainder -= delta
        if (delta == 0) return true
        val next = (rowOffset.toLong() + delta).coerceIn(0L, (valueRowCount - valueRowCapacity).toLong()).toInt()
        if (next == rowOffset) return true
        rowOffset = next
        rebuildWidgets()
        return true
    }

    override fun mouseClicked(x: Double, y: Double, button: Int): Boolean =
        dropdown.click(MouseButtonEvent(x, y, button)) || super.mouseClicked(x, y, button)

    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) ||
        (x >= left && x < left + panelWidth && y >= 100 && y < height - 112 && scrollFields(vertical)) ||
            super.mouseScrolled(x, y, horizontal, vertical)

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        refreshDropdown()
        if (!primaryModifier(event) && dropdown.key(event)) return true
        if (event.isEscape) { onClose(); return true }
        if (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN) {
            return scrollFields(if (event.key() == InputConstants.KEY_PAGEUP) valueRowCapacity.toDouble() else -valueRowCapacity.toDouble())
        }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) && !event.hasShiftDown() && !event.hasAltDown() &&
            (primaryModifier(event) || focused is net.minecraft.client.gui.components.EditBox || focused == null)) {
            submit(ItemComponentAction.SET)
            return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    private fun savedParent(): Screen? = containerSavedParent(parent)

    private fun submit(action: ItemComponentAction) {
        if (completed || minecraft!!.screen !== this) return
        if (!editable) { error = "Read-only on this version"; return }
        if (action == ItemComponentAction.SET && itemDraft != initial && inputs.isEmpty() && value == editableValue(itemDraft)) {
            attempt { session.validate(itemDraft); saveDraft(itemDraft); completed = true; minecraft!!.setScreen(savedParent()) }
            return
        }
        if (action == ItemComponentAction.SET && itemDraft == initial && inputs.isEmpty() && value == editableValue(itemDraft)) {
            attempt { session.validate(initial); saveDraft(initial); completed = true; minecraft!!.setScreen(savedParent()) }
            return
        }
        if (action == ItemComponentAction.SET && !flush()) return
        attempt {
            val next = componentActionDraft(action, itemDraft, id, value, session::withComponent, session::withoutComponent, editable = editable)
            session.validate(next)
            saveDraft(next); completed = true; minecraft!!.setScreen(savedParent())
        }
    }

    override fun onClose() {
        if (itemDraft == initial && value == openingValue && inputs.isEmpty()) minecraft!!.setScreen(parent)
        else minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Discard component edits?", "Cancel keeps every field, including invalid input.", "Discard") { minecraft!!.setScreen(parent) })
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722)); menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, "$id · ${session.original.hoverName.string} · ${net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(session.original.item)}", width - 24), 12, 10, SpotlightTheme.color(0xFFF2F5FC))
        graphics.themeText(font, catalogClip(font, "Before: ${if (!editable) "read-only" else before ?: "<absent>"}", width - 24), 12, 24, SpotlightTheme.color(0xFF9DADC3))
        graphics.themeText(font, catalogClip(font, "Draft: $value", width - 24), 12, 38, SpotlightTheme.color(0xFF9DADC3))
        super.render(graphics, mouseX, mouseY, delta)
        val status = error ?: notice ?: path.joinToString(" / ")
        graphics.themeText(font, catalogClip(font, status, width - 24), 12, height - 64, SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        catalogHints(graphics, font, width, height, "Enter Save field edits / activate button · Tab Focus · Esc Back")
        refreshDropdown()
        fieldBoxes.values.firstOrNull { it.isFocused }?.let { dropdown.render(graphics, font, it.x, it.y + it.height + 2, width, height) }
        menuEnd(graphics)
    }
}

private class ComponentChoiceScreen(
    private val parent: Screen, private val options: List<String>, private val choose: (String) -> Unit,
) : Screen(catalogText("Choose value")) {
    private var query = ""
    private var offset = 0
    private val rows = mutableListOf<net.minecraft.client.gui.components.Button>()
    private lateinit var search: net.minecraft.client.gui.components.EditBox
    private var count = 1
    private var selected = 0
    private var matches = emptyList<String>()
    private var completed = false

    override fun isPauseScreen() = false
    override fun init() {
        val w = minOf(580, (width - 24).coerceAtLeast(1)); val x = (width - w) / 2
        count = ((height - 112) / 24).coerceAtLeast(1)
        search = addRenderableWidget(SpotlightEditBox(font, x, 32, w, 20, catalogText("Search choices")))
        search.setMaxLength(256); search.value = query
        rows.clear()
        search.setResponder { query = it; offset = 0; selected = 0; refresh() }
        addRenderableWidget(catalogButton("Back", x, height - 30, w) { onClose() })
        refresh(); setInitialFocus(search)
    }
    private fun accept(value: String) {
        if (completed || minecraft!!.screen !== this) return
        try { choose(value); completed = true; minecraft!!.setScreen(parent) }
        catch (failure: Exception) { search.setHint(catalogText(failure.message ?: "Value rejected; choose another")) }
    }
    private fun refresh() {
        val hadRowFocus = rows.any { it === focused }
        rows.forEach(::removeWidget); rows.clear()
        if (hadRowFocus) setFocused(search)
        matches = searchComponentIds(query, options.distinct())
        selected = selected.coerceIn(0, (matches.size - 1).coerceAtLeast(0))
        if (selected < offset) offset = selected
        if (selected >= offset + count) offset = selected - count + 1
        val w = minOf(580, (width - 24).coerceAtLeast(1)); val x = (width - w) / 2
        matches.drop(offset).take(count).forEachIndexed { index, value ->
            rows += addRenderableWidget(catalogButton((if (offset + index == selected) "> " else "") + value, x, 58 + index * 24, w) { accept(value) })
        }
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        if (event.isUp || event.isDown) { selected = (selected + if (event.isUp) -1 else 1).coerceIn(0, (matches.size - 1).coerceAtLeast(0)); refresh(); return true }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) && search.isFocused) { matches.getOrNull(selected)?.let(::accept); return true }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }
    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean {
        val amount = vertical
        if (amount == 0.0 || !amount.isFinite()) return false
        selected = (selected + if (amount > 0) -1 else 1).coerceIn(0, (matches.size - 1).coerceAtLeast(0))
        refresh()
        return true
    }
    override fun onClose() { minecraft!!.setScreen(parent) }
    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722)); menuBegin(graphics)
        graphics.themeText(font, catalogText("Choose value · type to search"), 12, 12, SpotlightTheme.color(0xFFF2F5FC))
        super.render(graphics, mouseX, mouseY, delta)
        menuEnd(graphics)
    }
}
