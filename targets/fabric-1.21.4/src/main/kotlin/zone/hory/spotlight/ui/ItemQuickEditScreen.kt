package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemUseAnimation
import zone.hory.spotlight.platform.ItemNbtEditor

internal fun openItemQuickEdit(
    parent: Screen?,
    session: ItemNbtEditor.Session,
    kind: String,
    initial: String = session.originalText,
    saveDraft: ((String) -> Unit)? = null,
) {
    Minecraft.getInstance().setScreen(ItemQuickEditScreen(parent, session, kind, initial, saveDraft))
}

internal fun checkedQuickEdibleFields(fields: Map<String, String>, existing: Map<String, String> = emptyMap()): Map<String, String> {
    require(fields.keys.all { it in setOf("nutrition", "saturation", "seconds", "always_eat", "particles", "animation", "sound") }) {
        "Unsupported food or consumption field"
    }
    require(fields["nutrition"]?.toIntOrNull()?.let { it >= 0 } == true) { "Nutrition must be a non-negative integer" }
    require("saturation" in fields && "always_eat" in fields) { "Food fields are missing" }
    for (key in listOf("saturation", "seconds").filter { it in fields }) {
        require(fields.getValue(key).toFloatOrNull()?.let { it.isFinite() && it >= 0 } == true) { "$key must be a finite non-negative number" }
    }
    for (key in listOf("always_eat", "particles").filter { it in fields }) {
        require(fields[key] in listOf("true", "false")) { "$key must be true or false" }
    }
    if ("animation" in fields) require(!fields["animation"].isNullOrBlank()) { "Choose an animation" }
    if ("sound" in fields && fields["sound"] != existing["sound"]) {
        require(!fields.getValue("sound").isBlank()) { "Enter a valid sound ID" }
        require(ResourceLocation.tryParse(fields.getValue("sound")) != null) { "Enter a valid sound ID" }
    }
    return fields.filter { (key, value) -> existing[key] != value }
}

internal fun checkedQuickStackSize(value: String): Int = requireNotNull(value.toIntOrNull()?.takeIf { it in 1..99 }) {
    "Stack size must be an integer from 1 to 99; held count must fit. Damageable items may require 1."
}

internal fun checkedQuickDurability(fields: Map<String, String>): Map<String, Int> {
    require("damage" in fields && fields.keys.all { it in setOf("damage", "max_damage") }) { "Unsupported durability field" }
    return fields.mapValues { (key, value) ->
        requireNotNull(value.toIntOrNull()?.takeIf { if (key == "max_damage") it > 0 else it >= 0 }) {
            if (key == "max_damage") "Maximum durability must be a positive integer" else "Damage must be a non-negative integer"
        }
    }
}

internal fun checkedQuickColor(value: String): Int = requireNotNull(
    zone.hory.spotlight.core.ColorPicker.parseHex(value.trim())
        ?: zone.hory.spotlight.core.ColorPicker.parseRgb(value.split(',').map { it.trim() })
) { "Enter #RRGGBB or red, green, blue (each 0–255)" }

internal fun quickNativeColor(value: String?): Int? {
    if (value == null) return null
    val tag = net.minecraft.nbt.TagParser.parseTag("{value:$value}").get("value")
    val rgb = if (tag is net.minecraft.nbt.CompoundTag) tag.get("rgb") else tag
    return requireNotNull(rgb?.toString()?.toIntOrNull()) { "Native dye color is not an integer; use Advanced" } and 0xFFFFFF
}

internal fun quickEditRows(height: Int): Int = ((height - 104 - if (height < 240) 32 else 70) / 40 + 1).coerceAtLeast(1)

internal class ItemQuickEditScreen(
    private val parent: Screen?,
    private val session: ItemNbtEditor.Session,
    kind: String,
    private val initial: String = session.originalText,
    private val saveDraft: ((String) -> Unit)? = null,
) : Screen(catalogText("Item quick edit")) {
    private val kind = when (kind) {
        "edible", "make_edible", "consumable" -> "edible"
        "model", "item_model" -> "item_model"
        "stack_size", "max_stack_size" -> "stack_size"
        "unbreakable" -> "unbreakable"
        "durability" -> "durability"
        "dyed_color", "glint" -> kind
        else -> throw IllegalArgumentException("Unknown quick edit kind: $kind")
    }
    private val heading = when (this.kind) {
        "edible" -> "Make edible"
        "item_model" -> "Item model"
        "stack_size" -> "Stack size"
        "durability" -> "Durability"
        "dyed_color" -> "Dye color"
        "glint" -> "Enchantment glint"
        else -> "Unbreakable"
    }
    private var draft = initial
    private val values = linkedMapOf<String, String>()
    private val boxes = linkedMapOf<String, EditBox>()
    private val dropdown = NbtSuggestionsDropdown()
    private val animations = ItemUseAnimation.values().map { it.serializedName }
    private var modelIds = emptyList<String>()
    private var soundIds = emptyList<String>()
    private fun refreshResources() {
        modelIds = if (kind == "item_model" && supported) runCatching {
            Minecraft.getInstance().resourceManager.listResources("items") { it.path.endsWith(".json") }.keys
                .map { "${it.namespace}:${it.path.removePrefix("items/").removeSuffix(".json")}" }.sorted()
        }.getOrDefault(emptyList()) else emptyList()
        soundIds = if (kind == "edible" && "sound" in values) runCatching {
            Minecraft.getInstance().soundManager.availableSounds.map { it.toString() }.sorted()
        }.getOrDefault(emptyList()) else emptyList()
        dropdown.update(null, emptyList()) {}
        preview = null
    }
    private val supported = when (this.kind) {
        "edible" -> session.supportsConsumable()
        "item_model" -> session.supportsItemModel()
        "stack_size" -> session.componentEditable("minecraft:max_stack_size")
        "durability" -> session.componentEditable("minecraft:damage") && session.componentEditable("minecraft:max_damage")
        "dyed_color" -> session.componentEditable("minecraft:dyed_color")
        "glint" -> session.componentEditable("minecraft:enchantment_glint_override")
        else -> session.componentEditable("minecraft:unbreakable")
    }
    private val unsupported = "$heading is unavailable on this Minecraft version. View item data in Advanced."
    private val labels = when (this.kind) {
        "edible" -> linkedMapOf("nutrition" to "Nutrition (integer)", "saturation" to "Saturation (number)",
            "always_eat" to "Always eat", "seconds" to "Consume seconds", "animation" to "Animation",
            "sound" to "Sound ID", "particles" to "Consume particles")
        "item_model" -> linkedMapOf("model" to "Item model ID (blank = default)")
        "stack_size" -> linkedMapOf("stack" to "Maximum stack count (1–99)")
        "durability" -> linkedMapOf("damage" to "Damage used (0 = fully repaired)", "max_damage" to "Maximum durability (positive integer)")
        "dyed_color" -> linkedMapOf("color" to "Hex #RRGGBB or RGB: red, green, blue", "picker" to "Choose color", "dye_action" to "Reset or remove dye component")
        "glint" -> linkedMapOf("glint" to "Glint override")
        else -> linkedMapOf("unbreakable" to "Unbreakable")
    }
    private val openingValues: Map<String, String>
    private var submitting = false
    private var completed = false
    private var submission = 0
    private var childRevision = 0
    private var resetModel = false
    private var dyeAction = "keep"
    private var glintTouched = false
    private var fieldTop = 70
    private var page = 0
    private var pages = 1
    private var error: String? = null
    private var left = 0
    private var panelWidth = 0
    private var visibleLabels = emptyList<Pair<String, String>>()
    private var preview: net.minecraft.world.item.ItemStack? = null
    private val newFood = supported && this.kind == "edible" && session.componentValue(initial, "minecraft:food") == null

    init {
        loadValues()
        openingValues = values.toMap()
    }

    private fun loadValues() {
        values.clear()
        preview = null
        if (!supported) return
        when (kind) {
            "edible" -> values.putAll(session.consumableFields(draft))
            "item_model" -> values["model"] = session.itemModel(draft).orEmpty()
            "dyed_color" -> {
                values["color"] = zone.hory.spotlight.core.ColorPicker.hex(quickNativeColor(session.componentValue(draft, "minecraft:dyed_color")) ?: 0xA06540)
                values["picker"] = ""
                values["dye_action"] = ""
            }
            "glint" -> values["glint"] = when (session.componentValue(draft, "minecraft:enchantment_glint_override")) {
                "1b", "true" -> "On"
                "0b", "false" -> "Off"
                else -> "Item default"
            }
            "stack_size" -> values["stack"] = session.componentValue(draft, "minecraft:max_stack_size") ?: "1"
            "durability" -> {
                values["damage"] = session.componentValue(draft, "minecraft:damage") ?: "0"
                values["max_damage"] = session.componentValue(draft, "minecraft:max_damage").orEmpty()
            }
            else -> values["unbreakable"] = (session.componentValue(draft, "minecraft:unbreakable") != null).toString()
        }
    }

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {}

    override fun isPauseScreen() = false

    override fun init() {
        submitting = false
        childRevision++
        refreshResources()
        boxes.clear()
        panelWidth = minOf(600, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        fieldTop = if (height < 240) 32 else 70
        val rows = quickEditRows(height)
        val availableLabels = labels.filterKeys { it in values }.toList()
        pages = ((availableLabels.size + rows - 1) / rows).coerceAtLeast(1)
        page = page.coerceIn(0, pages - 1)
        visibleLabels = availableLabels.drop(page * rows).take(rows)
        visibleLabels.forEachIndexed { index, (key, label) ->
            val y = fieldTop + index * 40
            when (key) {
                "picker" -> addRenderableWidget(catalogButton("Color picker", left, y, panelWidth) { pickColor() })
                    .also { it.active = height >= 180; it.setTooltip(Tooltip.create(catalogText("Requires height 180 or more; hex/RGB entry works in compact windows."))) }
                "dye_action" -> {
                    val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
                    addRenderableWidget(catalogButton("Reset to default", left, y, half) { dyeAction = "default"; error = null; rebuildFocused() })
                    addRenderableWidget(catalogButton("Remove color", left + half + 4, y, half) { dyeAction = "remove"; error = null; rebuildFocused() })
                }
                "glint" -> addRenderableWidget(catalogButton("Glint: ${values.getValue(key)}", left, y, panelWidth) {
                    val states = listOf("Item default", "On", "Off")
                    values[key] = states[(states.indexOf(values[key]) + 1) % states.size]
                    glintTouched = true
                    error = null
                    rebuildFocused()
                })
                "always_eat", "particles", "unbreakable" -> addRenderableWidget(catalogButton(toggleLabel(key), left, y, panelWidth) {
                    values[key] = (values[key] != "true").toString()
                    error = null
                    rebuildFocused()
                })
                "animation" -> addRenderableWidget(catalogButton(values.getValue(key), left, y, panelWidth) {
                    values[key] = animations[(animations.indexOf(values[key]) + 1).mod(animations.size)]
                    error = null
                    rebuildFocused()
                }).setTooltip(Tooltip.create(catalogText("Next animation")))
                else -> {
                    val box = addRenderableWidget(SpotlightEditBox(font, left, y, panelWidth, 20, catalogText(label)))
                    box.setMaxLength(1024)
                    box.value = values.getValue(key)
                    box.setResponder { values[key] = it; error = null; preview = null; if (key == "model") resetModel = false; if (key == "color") dyeAction = "set" }
                    boxes[key] = box
                }
            }
        }
        if (pages > 1) {
            val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
            addRenderableWidget(catalogButton("Previous", left, height - 100, half) { page--; rebuildWidgets() }).active = page > 0
            addRenderableWidget(catalogButton("Next", left + half + 4, height - 100, half) { page++; rebuildWidgets() }).active = page + 1 < pages
        }
        if (kind == "item_model" && supported) {
            addRenderableWidget(catalogButton("Preview draft", left, height - 100, panelWidth) {
                val next = checkedDraft() ?: return@catalogButton
                try { preview = session.validate(next).copy() }
                catch (failure: Exception) { error = failure.message ?: "Preview unavailable; draft preserved" }
            }).setTooltip(Tooltip.create(catalogText("Local item preview only. Does not change your inventory.")))
        }
        val half = ((panelWidth - 4) / 2).coerceAtLeast(1)
        addRenderableWidget(catalogButton("Advanced", left, height - 54, half) { advanced() })
        addRenderableWidget(catalogButton(if (kind == "item_model") "Reset to default" else "Restore form", left + half + 4, height - 54, half) {
            if (kind == "item_model") { values["model"] = ""; resetModel = true }
            else { values.clear(); values.putAll(openingValues); dyeAction = "keep"; glintTouched = false }
            error = null
            preview = null
            rebuildWidgets()
        }).active = supported
        addRenderableWidget(catalogButton(if (saveDraft == null) "Apply to held item" else "Use draft", left, height - 30, half) { submit() })
            .active = supported && (saveDraft != null || minecraft!!.player?.abilities?.instabuild == true)
        addRenderableWidget(catalogButton("Back", left + half + 4, height - 30, half) { onClose() })
        (boxes.values.firstOrNull() ?: children().firstOrNull())?.let { setInitialFocus(it) }
    }

    private fun rebuildFocused() {
        val index = children().indexOf(focused)
        rebuildWidgets()
        children().getOrNull(index)?.let { setInitialFocus(it) }
    }

    private fun pickColor() {
        if (minecraft!!.screen !== this || submitting || completed) return
        try {
            require(height >= 180) { "Enlarge the window to use the picker, or enter hex/RGB directly" }
            val rgb = checkedQuickColor(values.getValue("color"))
            val expected = draft
            val expectedValues = values.toMap()
            val revision = childRevision
            var returned = false
            minecraft!!.setScreen(ColorPickerScreen(this, rgb) { color ->
                check(!returned && !completed && revision == childRevision && draft == expected && values == expectedValues) { "Item draft changed; reopen the color picker" }
                values["color"] = zone.hory.spotlight.core.ColorPicker.hex(color)
                dyeAction = "set"
                returned = true
                error = null
            })
        } catch (failure: Exception) { error = failure.message ?: "Color picker unavailable; draft preserved" }
    }

    private fun dyeDraft(): String {
        if (dyeAction == "keep") return draft
        if (dyeAction == "default") return session.withComponent(draft, "minecraft:dyed_color", null)
        if (dyeAction == "remove") return session.withoutComponent(draft, "minecraft:dyed_color")
        val rgb = checkedQuickColor(values.getValue("color"))
        val effective = session.componentValue(draft, "minecraft:dyed_color")
        if (quickNativeColor(effective) == rgb) return draft
        val root = net.minecraft.nbt.TagParser.parseTag(draft)
        val components = root.get("components") as? net.minecraft.nbt.CompoundTag
        val existing = components?.get("minecraft:dyed_color") ?: components?.get("dyed_color")
            ?: effective?.let { net.minecraft.nbt.TagParser.parseTag("{value:$it}").get("value") }
        val value = if (existing is net.minecraft.nbt.CompoundTag) existing.copy().also { it.putInt("rgb", rgb) }.toString()
            else "{rgb:$rgb}"
        return session.withComponent(draft, "minecraft:dyed_color", value)
    }

    private fun toggleLabel(key: String) = "${labels.getValue(key)}: ${if (values[key] == "true") "On" else "Off"}"

    private fun updatedDraft(): String {
        check(supported) { unsupported }
        return when (kind) {
            "dyed_color" -> dyeDraft()
            "glint" -> if (!glintTouched) draft else when (values.getValue("glint")) {
                "On" -> session.withComponent(draft, "minecraft:enchantment_glint_override", "true")
                "Off" -> session.withComponent(draft, "minecraft:enchantment_glint_override", "false")
                else -> session.withComponent(draft, "minecraft:enchantment_glint_override", null)
            }
            "edible" -> {
                val fields = checkedQuickEdibleFields(values, session.consumableFields(draft))
                if ("animation" in fields) require(fields["animation"] in animations) { "Choose a native item-use animation" }
                session.withConsumable(draft, fields)
            }
            "item_model" -> {
                val model = values.getValue("model").trim()
                if (!resetModel && model == session.itemModel(draft).orEmpty()) draft
                else session.withItemModel(draft, model.ifEmpty { null })
            }
            "durability" -> {
                val fields = checkedQuickDurability(values)
                val root = net.minecraft.nbt.TagParser.parseTag(draft)
                val components = (root.get("components") as? net.minecraft.nbt.CompoundTag) ?: net.minecraft.nbt.CompoundTag()
                for ((key, value) in fields) {
                    if (session.componentValue(draft, "minecraft:$key") == value.toString()) continue
                    for (id in listOf(key, "minecraft:$key")) { components.remove(id); components.remove("!$id") }
                    components.putInt("minecraft:$key", value)
                }
                root.put("components", components)
                root.toString().also { session.validate(it) }
            }
            "stack_size" -> {
                val count = checkedQuickStackSize(values.getValue("stack"))
                session.withComponent(draft, "minecraft:max_stack_size", count.toString())
            }
            else -> if (values["unbreakable"] == "true") {
                if (session.componentValue(draft, "minecraft:unbreakable") != null) draft
                else session.withComponent(draft, "minecraft:unbreakable", "{}")
            } else if (session.componentValue(draft, "minecraft:unbreakable") == null) draft
            else session.withoutComponent(draft, "minecraft:unbreakable")
        }
    }

    private fun checkedDraft(): String? = try {
        updatedDraft().also { session.validate(it); error = null }
    } catch (failure: Exception) {
        error = failure.message ?: "Invalid item data; draft preserved"
        null
    }

    private fun advanced() {
        if (minecraft!!.screen !== this || submitting || completed) return
        val next = if (supported) checkedDraft() ?: return else draft
        draft = next
        val expected = draft
        val expectedValues = values.toMap()
        val revision = childRevision
        var returned = false
        val accept: (String) -> Unit = {
            check(!returned && !completed && revision == childRevision && draft == expected && values == expectedValues) { "Item draft changed; reopen Advanced" }
            session.validate(it)
            draft = it
            returned = true
            resetModel = false
            dyeAction = "keep"
            glintTouched = false
            loadValues()
        }
        val component = when (kind) {
            "edible" -> if (session.componentIds().contains("minecraft:consumable")) "minecraft:consumable" else "minecraft:food"
            "item_model" -> "minecraft:item_model"
            "stack_size" -> "minecraft:max_stack_size"
            "durability" -> "minecraft:max_damage"
            "dyed_color" -> "minecraft:dyed_color"
            "glint" -> "minecraft:enchantment_glint_override"
            else -> "minecraft:unbreakable"
        }
        if (component != null) openItemComponentFields(this, session, expected, component, accept)
        else minecraft!!.setScreen(ItemNbtTreeScreen(this, session, expected, accept))
    }

    private fun submit() {
        if (minecraft!!.screen !== this || submitting || completed) return
        if (saveDraft == null && minecraft!!.player?.abilities?.instabuild != true) {
            error = "Creative mode required to apply. Open this action inside the item editor to keep a local draft."
            return
        }
        val next = checkedDraft() ?: return
        submitting = true
        ++submission
        if (saveDraft != null) {
            try { saveDraft.invoke(next); completed = true; minecraft!!.setScreen(parent) }
            catch (failure: Exception) { submitting = false; error = failure.message ?: "Could not save draft" }
            return
        }
        try {
            session.apply(next)
            completed = true
            minecraft!!.setScreen(parent)
            ToastManager.show("Spotlight", "Item archived; update sent")
        } catch (failure: Exception) {
            submitting = false
            error = failure.message ?: "Could not apply item; draft preserved"
        }
    }

    private fun refreshDropdown() {
        val entry = boxes.entries.firstOrNull { it.value.isFocused }
        val box = entry?.value
        val options = when (entry?.key) { "model" -> modelIds; "sound" -> soundIds; else -> emptyList() }
        dropdown.update(box?.let { Triple(it, it.value, it.cursorPosition) },
            options.filter { box != null && it != box.value && it.contains(box.value, ignoreCase = true) }) { chosen ->
            box?.let { it.value = chosen; it.moveCursorToEnd(false) }
        }
    }

    override fun tick() { refreshDropdown() }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        refreshDropdown()
        // Tab always navigates controls, even while ID suggestions are visible.
        if (event.key() != InputConstants.KEY_TAB && dropdown.key(event)) return true
        if (event.isEscape) { onClose(); return true }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) && !event.hasShiftDown() && !event.hasAltDown() && (primaryModifier(event) || boxes.values.any { it.isFocused } || focused == null)) { submit(); return true }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun mouseClicked(x: Double, y: Double, button: Int): Boolean =
        dropdown.click(MouseButtonEvent(x, y, button)) || super.mouseClicked(x, y, button)

    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean =
        dropdown.scroll(x, y, vertical) || super.mouseScrolled(x, y, horizontal, vertical)

    override fun onClose() {
        if (draft == initial && values == openingValues && !resetModel && dyeAction == "keep" && !glintTouched) minecraft!!.setScreen(parent)
        else minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Discard unsaved item edits?",
            "No item changes have been sent. Cancel keeps the draft.", "Discard") { minecraft!!.setScreen(parent) })
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, "$heading · ${page + 1}/$pages", (panelWidth - 24).coerceAtLeast(1)), left, if (height < 240) 4 else 10, SpotlightTheme.color(0xFFF2F5FC))
        val explanation = when (kind) {
            "edible" -> "Food restores hunger and saturation. Consumption controls how the item is used."
            "item_model" -> "Choose a loaded item definition or type a model ID. Custom models need a resource pack."
            "stack_size" -> "Stack size limits the number of items per stack. It does not change their appearance."
            "durability" -> "Damage is durability already used. Remaining durability is maximum minus damage."
            "dyed_color" -> "Dye data changes appearance only on items and models that support it. Swatch is RGB only."
            "glint" -> "Glint is a visual effect. It does not grant enchantments or change existing enchantments."
            else -> "Unbreakable prevents durability loss. Other item data stays unchanged."
        }
        if (height >= 240) {
            graphics.themeText(font, catalogClip(font, explanation, panelWidth), left, 24, SpotlightTheme.color(0xFF9DADC3))
            graphics.themeText(font, catalogClip(font, if (newFood) "New food component"
                else "Draft · ${if (saveDraft == null) "Apply" else "Use draft"} to save", panelWidth),
                left, 36, SpotlightTheme.color(0xFF9DADC3))
        }
        visibleLabels.forEachIndexed { index, (_, label) ->
            graphics.themeText(font, catalogClip(font, label, panelWidth), left, fieldTop - 12 + index * 40, SpotlightTheme.color(0xFF9DADC3))
        }
        super.render(graphics, mouseX, mouseY, delta)
        val warning = when (kind) {
            "item_model" -> if (values["model"].orEmpty().isNotBlank() && values["model"] !in modelIds)
                "Model definition not found in loaded resources. Check the ID or enable its resource pack."
                else "Reset clears the override. Missing models may not render; preview is local."
            "stack_size" -> "Existing count and native item constraints still apply."
            "durability" -> "Remaining = maximum minus damage. Native stack and durability constraints apply."
            "dyed_color" -> when (dyeAction) {
                "default" -> "Draft: restore the item's native dye default. Other item data stays intact."
                "remove" -> "Draft: explicitly remove dye color. Other item data stays intact."
                else -> "Hex or RGB; picker is local. Only dye-supporting items/models render this color."
            }
            "glint" -> "On / Off override appearance. Item default resets the override; no enchantments are added."
            "edible" -> "Effects stay intact; edit them in Advanced. Enter: save or accept suggestion. Tab: focus."
            else -> "Enter Save · Tab Focus"
        }
        graphics.themeText(font, catalogClip(font, error ?: if (!supported) unsupported else warning, panelWidth), left, height - 76,
            SpotlightTheme.color(if (error == null) 0xFF9DADC3 else 0xFFFFB4A9))
        if (kind == "dyed_color") runCatching { checkedQuickColor(values.getValue("color")) }.getOrNull()?.let { rgb ->
            graphics.fill(left + panelWidth - 20, 4, left + panelWidth - 4, 20, 0xFF000000.toInt() or rgb)
        }
        preview?.let { stack ->
            try { graphics.renderFakeItem(stack, left + panelWidth - 20, 4) }
            catch (_: Exception) { preview = null; error = "Preview unavailable; check loaded resources. Draft preserved." }
        }
        boxes.values.firstOrNull { it.isFocused }?.let { dropdown.render(graphics, font, it.x, it.y + 20, width, height) }
        menuEnd(graphics)
    }
}
