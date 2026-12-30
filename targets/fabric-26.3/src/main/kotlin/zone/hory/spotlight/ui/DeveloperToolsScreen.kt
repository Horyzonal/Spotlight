package zone.hory.spotlight.ui

import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.mixin.ClientLanguageAccessor
import zone.hory.spotlight.platform.FeatureCapabilities
import zone.hory.spotlight.platform.SoundControls
import zone.hory.spotlight.platform.developerListTarget
import zone.hory.spotlight.platform.developerComponentChanges
import zone.hory.spotlight.platform.developerConflicts
import zone.hory.spotlight.platform.developerMatches
import zone.hory.spotlight.platform.developerProviderLines
import zone.hory.spotlight.platform.developerResourceId
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.Hud
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput

import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.renderer.block.BlockModelResolver
import net.minecraft.client.renderer.block.model.BlockDisplayContext
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState
import com.mojang.math.Transformation
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import net.minecraft.client.resources.language.ClientLanguage
import net.minecraft.core.Registry
import net.minecraft.core.component.DataComponentMap
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.locale.Language
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.NbtUtils
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.world.item.ItemStack
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.HitResult
import org.lwjgl.sdl.SDLKeycode

internal data class DeveloperRow(
    val label: String,
    val search: String = label,
    val icon: ((GuiGraphicsExtractor, Int, Int) -> Unit)? = null,
    val open: (Screen) -> Unit,
)

private fun developerAction(action: () -> Unit) {
    try { action() } catch (failure: Exception) {
        ToastManager.show("Developer tools", "Unavailable: ${failure.message ?: failure.javaClass.simpleName}")
    }
}

/** Searchable snapshots, refreshed on return/reload; never sends packets or loads chunks. */
internal class DeveloperToolsScreen(
    private val parent: Screen,
    heading: String,
    private val load: () -> List<DeveloperRow>,
    private val extraLabel: String = "",
    private val onLeave: () -> Unit = {},
    private val extra: ((Screen) -> Unit)? = null,
) : Screen(catalogText(heading)) {
    private var entries = emptyList<DeveloperRow>()
    private lateinit var list: RowList
    private lateinit var search: EditBox
    private var query = ""
    private var total = 0
    private var left = 0
    private var panelWidth = 1
    private var status = ""
    private val rowStep get() = SpotlightTheme.metric("compactRowHeight", 24, 22, 80)

    override fun isPauseScreen() = false
    override fun onClose() { minecraft.gui.setScreen(parent) }
    override fun removed() { developerAction(onLeave); super.removed() }

    override fun init() {
        panelWidth = minOf(SpotlightTheme.metric("selectorWidth", 560, 160, 4096), (width - 16).coerceAtLeast(1))
        left = (width - panelWidth) / 2

        search = addRenderableWidget(SpotlightEditBox(font, left, 28, panelWidth, 20, catalogText("Search ${title.string}")))
        search.setMaxLength(256)
        search.setHint(catalogText("Search IDs, names and values"))
        search.value = query
        search.setResponder { query = it; refresh(reset = true) }
        val controlsY = maxOf(80, height - 64)
        list = addRenderableWidget(RowList((controlsY - 60).coerceAtLeast(1)))
        addRenderableWidget(catalogButton("Back", left, controlsY, panelWidth) { onClose() })
        val half = panelWidth / 2
        addRenderableWidget(catalogButton("Refresh snapshot", left, controlsY + 24, if (extra == null) panelWidth else (half - 2).coerceAtLeast(1)) { reload() })
        if (extra != null) addRenderableWidget(catalogButton(extraLabel, left + half, controlsY + 24, (panelWidth - half).coerceAtLeast(1)) { developerAction { extra.invoke(this) } })
        reload()
        setInitialFocus(search)
    }

    private fun reload() {
        try { entries = load(); status = "" } catch (failure: Exception) {
            entries = emptyList()
            status = "Unavailable: ${failure.message ?: failure.javaClass.simpleName}"
            ToastManager.show("Developer tools", status)
        }
        refresh()
    }

    private fun refresh(reset: Boolean = false) {
        val filtered = entries.filter { developerMatches(query, it.label, it.search) }
        total = filtered.size
        list.show(filtered, reset)
        search.message = catalogText("Search ${title.string}. $total matches. $status")
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.isEscape) { onClose(); return true }
        if ((search.isFocused || focused === list) && !primaryModifier(event) && !event.hasAltDown()) {
            if (!search.isFocused && event.key() in listOf(SDLKeycode.SDLK_HOME, SDLKeycode.SDLK_END)) {
                list.edge(event.key() == SDLKeycode.SDLK_END)
                return true
            }
            val step = when {
                event.isDown -> 1
                event.isUp -> -1
                event.key() == SDLKeycode.SDLK_PAGEDOWN -> (list.height / rowStep).coerceAtLeast(1)
                event.key() == SDLKeycode.SDLK_PAGEUP -> -(list.height / rowStep).coerceAtLeast(1)

                else -> 0
            }
            if (step != 0) { setFocused(list); list.move(step); return true }
            if (event.isConfirmation) { list.activate(); return true }
        }
        return super.keyPressed(event)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, title.string, panelWidth), left, 10, SpotlightTheme.color(0xFFF2F5FC))
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        catalogHints(graphics, font, width, height, status.ifEmpty {
            "$total matches · ↑↓ / PgUp PgDn Select · Home End · Enter Open / Play-stop · Esc Back"
        })
        menuEnd(graphics)
    }

    private inner class RowList(height: Int) : AbstractContainerWidget(
        left, 56, panelWidth, height, catalogText("Developer results; arrows navigate; Enter opens"), defaultSettings(6)) {
        private val cards = mutableListOf<Row>()
        private var selected: Row? = null
        override fun children(): List<AbstractWidget> = cards
        override fun contentHeight() = cards.size * rowStep
        override fun scrollRate() = rowStep.toDouble()

        fun show(entries: List<DeveloperRow>, reset: Boolean) {
            val previous = if (reset) null else selected?.entry
            val scroll = if (reset) 0.0 else scrollAmount()
            val hadFocus = focused != null
            super.setFocused(null as GuiEventListener?)
            cards.clear()
            cards += entries.map { Row(it) }
            selected = cards.firstOrNull { previous != null && it.entry.label == previous.label && it.entry.search == previous.search }
            setScrollAmount(scroll)
            if (hadFocus) setFocused(selected)
        }

        private fun layoutRows() {
            cards.forEachIndexed { index, row ->
                row.setRectangle((width - 8).coerceAtLeast(1), rowStep - 2, x, y + index * rowStep - scrollAmount().toInt())
            }
        }

        override fun setScrollAmount(amount: Double) { super.setScrollAmount(amount); layoutRows() }
        override fun setFocused(listener: GuiEventListener?) {
            super.setFocused(listener)
            val index = cards.indexOf(listener)
            if (index < 0) return
            selected = cards[index]
            val top = index * rowStep
            if (top < scrollAmount()) setScrollAmount(top.toDouble())
            else if (top + rowStep > scrollAmount() + height) setScrollAmount((top + rowStep - height).toDouble())
        }

        fun move(delta: Int) {
            cards.getOrNull(developerListTarget(cards.indexOf(selected), cards.size, delta))?.let { setFocused(it) }
        }

        fun edge(last: Boolean) { (if (last) cards.lastOrNull() else cards.firstOrNull())?.let { setFocused(it) } }
        fun activate() { (selected ?: cards.firstOrNull())?.activate() }
        override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
            layoutRows()
            return isMouseOver(event.x(), event.y()) && super.mouseClicked(event, doubleClick)
        }
        override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseScrolled(mouseX, mouseY, horizontal, vertical)

        override fun extractWidgetRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
            layoutRows()
            g.enableScissor(x, y, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            cards.filter { it.bottom > y && it.y < bottom }.forEach {
                it.extractRenderState(g, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            g.disableScissor()
            extractScrollbar(g, mouseX, mouseY)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) { selected?.updateNarration(output) }

        private inner class Row(val entry: DeveloperRow) : AbstractWidget(0, 0, 1, rowStep - 2, catalogText(entry.label)) {
            private var iconFailed = false
            init { setTooltip(Tooltip.create(message)) }
            fun activate() { selected = this; developerAction { entry.open(this@DeveloperToolsScreen) } }
            override fun onClick(event: MouseButtonEvent, doubleClick: Boolean) { activate() }
            override fun keyPressed(event: KeyEvent): Boolean {
                if (!event.isConfirmation) return false
                activate()
                return true
            }
            override fun extractWidgetRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
                g.fill(x, y, right, bottom, SpotlightTheme.color(when {
                    isHoveredOrFocused -> 0xFF293F5B
                    selected === this -> 0xFF22334B
                    else -> 0xFF161D29
                }))
                g.outline(x, y, width, height, SpotlightTheme.color(if (selected === this || isFocused) 0xFF81B8FF else 0xFF415877))
                if (!iconFailed && entry.icon != null) {
                    try { entry.icon.invoke(g, x + 4, y + (height - 16) / 2) }
                    catch (_: Exception) { iconFailed = true }
                }
                val inset = if (entry.icon == null) 6 else 26
                g.themeText(font, catalogClip(font, message.string, (width - inset - 4).coerceAtLeast(0)), x + inset,
                    y + (height - font.lineHeight) / 2, SpotlightTheme.color(0xFFF2F5FC))
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        }
    }

    companion object {
        fun open(tool: String, parent: Screen) = developerAction {
            val screen = when (tool) {
                "inspector" -> inspector(parent)
                "registry" -> registryMenu(parent)
                "components" -> components(parent)
                "keybinds" -> DeveloperToolsScreen(parent, "Keybinds", ::keybindings, "Vanilla controls") {
                    Minecraft.getInstance().gui.setScreen(KeyBindsScreen(it, Minecraft.getInstance().options))
                }
                "translations" -> DeveloperToolsScreen(parent, "Translations · current client language", ::translations)
                "resources" -> resourcePrompt(parent)
                else -> error("Unknown developer tool: $tool")
            }
            Minecraft.getInstance().gui.setScreen(screen)
        }
    }
}

private class DeveloperDetailsScreen(
    private val parent: Screen,
    heading: String,
    private val details: Component,
    private val actionLabel: String = "",
    private val action: ((Screen) -> Unit)? = null,
) : Screen(catalogText(heading)) {
    private lateinit var body: FittingMultiLineTextWidget
    override fun isPauseScreen() = false
    override fun onClose() { minecraft.gui.setScreen(parent) }
    override fun init() {
        val panelWidth = minOf(SpotlightTheme.metric("selectorWidth", 560, 160, 4096), (width - 16).coerceAtLeast(1))
        val left = (width - panelWidth) / 2
        body = addRenderableWidget(catalogDetails(left, 28, panelWidth, (height - if (action == null) 60 else 84).coerceAtLeast(1), details, font))
        if (action != null) addRenderableWidget(catalogButton(actionLabel, left, height - 50, panelWidth) { developerAction { action.invoke(this) } })
        addRenderableWidget(catalogButton("Back · Esc", left, height - 26, panelWidth) { onClose() })
        setInitialFocus(body)
    }
    override fun keyPressed(event: KeyEvent): Boolean {
        when (event.key()) {
            SDLKeycode.SDLK_PAGEUP -> body.setScrollAmount(body.scrollAmount() - body.height)
            SDLKeycode.SDLK_PAGEDOWN -> body.setScrollAmount(body.scrollAmount() + body.height)
            else -> return super.keyPressed(event)
        }
        return true
    }
    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogClip(font, title.string, body.width), body.x, 10, SpotlightTheme.color(0xFFF2F5FC))
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        menuEnd(graphics)
    }
}

private fun showDetails(parent: Screen, heading: String, text: String) {
    Minecraft.getInstance().gui.setScreen(DeveloperDetailsScreen(parent, heading, Component.literal(text)))
}

private fun inspector(parent: Screen): Screen {
    val client = Minecraft.getInstance()
    val stack = client.player?.mainHandItem?.copy()?.takeUnless { it.isEmpty }
    val block = (client.hitResult as? BlockHitResult)?.takeIf { it.type == HitResult.Type.BLOCK }?.let { hit ->
        client.level?.takeIf { it.hasChunk(hit.blockPos.x shr 4, hit.blockPos.z shr 4) }?.let { level ->
            val state = level.getBlockState(hit.blockPos)
            buildString {
                appendLine("Read-only client snapshot · not server NBT")
                appendLine("Dimension: ${level.dimension().identifier()}")
                appendLine("Block: ${BuiltInRegistries.BLOCK.getKey(state.block)}")
                appendLine("Position: ${hit.blockPos.x}, ${hit.blockPos.y}, ${hit.blockPos.z} · face ${hit.direction}")
                appendLine("State: $state")
                appendLine("Light emission: ${state.lightEmission}")
                appendLine("Hardness: ${state.getDestroySpeed(level, hit.blockPos)}")
                level.getBlockEntity(hit.blockPos)?.let {
                    appendLine("Known block entity type: ${BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(it.type)}")
                }
                append("Container contents and server-only data are not queried.")
            }
        }
    }
    val entity = (client.hitResult as? EntityHitResult)?.entity?.let { entity ->
        buildString {
            appendLine("Read-only client snapshot · not server NBT")
            appendLine("Type: ${BuiltInRegistries.ENTITY_TYPE.getKey(entity.type)}")
            appendLine("Name: ${entity.name.string}")
            appendLine("Client entity ID: ${entity.id} · UUID: ${entity.uuid}")
            appendLine("Position: ${entity.position()} · velocity: ${entity.deltaMovement}")
            appendLine("Rotation: ${entity.yRot}, ${entity.xRot}")
            appendLine("On ground: ${entity.onGround()} · alive: ${entity.isAlive}")
            append("Only fields already known to this client are shown.")
        }
    }
    return CommandMenuScreen(parent, listOf(
        PaletteMenuAction(if (stack == null) "Held item · empty / unavailable" else "Held item · ${stack.hoverName.string}", enabled = stack != null) {
            if (stack != null) {
                val id = BuiltInRegistries.ITEM.getKey(stack.item).toString()
                client.gui.setScreen(PaletteDetails(parent, Entry("item:$id", stack.hoverName.string, itemId = id), stack, "Held main-hand item · read-only snapshot"))
            }
        },
        PaletteMenuAction("Looked block · ${if (block == null) "unavailable" else "client state"}", enabled = block != null) {
            showDetails(parent, "Block inspector", requireNotNull(block))
        },
        PaletteMenuAction("Looked entity · ${if (entity == null) "unavailable" else "client state"}", enabled = entity != null) {
            showDetails(parent, "Entity inspector", requireNotNull(entity))
        },
    ), "Inspector · main hand / crosshair snapshot")
}

private fun registryMenu(parent: Screen): Screen = CommandMenuScreen(parent,
    listOf("blocks", "items", "sounds", "effects", "components").filter(FeatureCapabilities::supportsRegistry).map { kind ->
        PaletteMenuAction("Browse $kind") {
            developerAction { Minecraft.getInstance().gui.setScreen(registryScreen(parent, kind)) }
        }
    }, "Registry · choose searchable list")

private fun developerBlockModel(state: BlockState): (GuiGraphicsExtractor, Int, Int) -> Unit {
    val resolver = BlockModelResolver(Minecraft.getInstance().modelManager)
    return { graphics, x, y ->
        val preview = BlockDisplayEntityRenderState().apply {
            entityType = EntityTypes.BLOCK_DISPLAY
            boundingBoxWidth = 1f
            boundingBoxHeight = 1f
            lightCoords = 0xF000F0
            renderState = Display.RenderState(
                Display.GenericInterpolator.constant(Transformation(Matrix4f().translation(-0.5f, 0f, -0.5f))),
                Display.BillboardConstraints.FIXED, 0xF000F0,
                Display.FloatInterpolator.constant(0f), Display.FloatInterpolator.constant(0f), -1,
            )
        }
        resolver.update(preview.blockModel, state, BlockDisplayContext.create())
        graphics.entity(preview, 10f, Vector3f(), Quaternionf().rotateZ(Math.PI.toFloat()), null, x, y, x + 16, y + 16)
    }
}

private fun registryIcon(kind: String, id: Identifier): ((GuiGraphicsExtractor, Int, Int) -> Unit)? = when (kind) {
    "items" -> {
        val stack = ItemStack(BuiltInRegistries.ITEM.getValue(id))
        ({ graphics: GuiGraphicsExtractor, x: Int, y: Int -> graphics.item(stack, x, y) })
    }
    "blocks" -> {
        val block = BuiltInRegistries.BLOCK.getValue(id)
        val stack = ItemStack(block.asItem())
        if (stack.isEmpty) developerBlockModel(block.defaultBlockState())
        else { graphics, x, y -> graphics.item(stack, x, y) }
    }
    "effects" -> {
        val sprite = Hud.getMobEffectSprite(BuiltInRegistries.MOB_EFFECT.get(id).orElseThrow())
        ({ graphics: GuiGraphicsExtractor, x: Int, y: Int -> graphics.blitSprite(RenderPipelines.GUI_TEXTURED, sprite, x, y, 16, 16) })
    }
    else -> null
}

private fun registryScreen(parent: Screen, kind: String): Screen {
    require(FeatureCapabilities.supportsRegistry(kind)) { "Unsupported registry kind: $kind" }
    val registry: Registry<*> = when (kind) {
        "blocks" -> BuiltInRegistries.BLOCK
        "items" -> BuiltInRegistries.ITEM
        "sounds" -> BuiltInRegistries.SOUND_EVENT
        "effects" -> BuiltInRegistries.MOB_EFFECT
        "components" -> BuiltInRegistries.DATA_COMPONENT_TYPE
        else -> error("Unsupported registry kind: $kind")
    }
    var preview: String? = null
    var previewSound: String? = null
    fun stopPreview() {
        preview?.let { SoundControls.stop(it) }
        preview = null
        previewSound = null
    }
    return DeveloperToolsScreen(parent, "Registry · $kind", {
        registry.keySet().sortedBy { it.toString() }.map { id ->
            val name = when (kind) {
                "blocks" -> BuiltInRegistries.BLOCK.getValue(id).name.string
                "items" -> ItemStack(BuiltInRegistries.ITEM.getValue(id)).hoverName.string
                "effects" -> BuiltInRegistries.MOB_EFFECT.getValue(id)?.displayName?.string
                else -> null
            }.orEmpty()
            DeveloperRow(listOf(id.toString(), name).filter { it.isNotEmpty() }.joinToString(" · "), icon = registryIcon(kind, id)) { screen ->
                if (kind == "sounds") {
                    val wasPlaying = previewSound == id.toString() && SoundControls.playing().any { it.id == preview }
                    stopPreview()
                    if (!wasPlaying) {
                        preview = requireNotNull(SoundControls.play(id.toString())) { "Sound could not start: $id" }
                        previewSound = id.toString()
                    }
                } else showDetails(screen, "Registry · $kind", "$id\n$name\nLoaded client registry · read-only")
            }
        }
    }, extraLabel = "Stop preview", onLeave = { stopPreview() }, extra = if (kind == "sounds") ({ stopPreview() }) else null)
}

private fun componentValues(map: DataComponentMap): Map<String, net.minecraft.core.component.TypedDataComponent<*>> =
    map.associate { BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(it.type()).toString() to it }

private fun components(parent: Screen): Screen {
    val client = Minecraft.getInstance()
    val stack = client.player?.mainHandItem?.copy()?.takeUnless { it.isEmpty }
        ?: return DeveloperDetailsScreen(parent, "Components", Component.literal("Hold an item in your main hand. Read-only; no item changes."))
    val defaults = componentValues(stack.prototype)
    val current = componentValues(stack.components)
    val changes = developerComponentChanges(defaults.mapValues { it.value.value() }, current.mapValues { it.value.value() })
    val ops = client.connection?.registryAccess()?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
    val text = Component.literal("${stack.hoverName.string} · ${BuiltInRegistries.ITEM.getKey(stack.item)}\nDefault prototype vs held stack · read-only snapshot\n")
    changes.forEach { (id, status) ->
        val color = when (status) { "Added" -> ChatFormatting.GREEN; "Removed" -> ChatFormatting.RED; "Modified" -> ChatFormatting.GOLD; else -> ChatFormatting.GRAY }
        text.append(Component.literal("\n$id · $status\n").withStyle(color))
        listOf("Default" to defaults[id], "Held" to current[id]).forEach { (label, value) ->
            text.append("$label: ")
            if (value == null) text.append("<absent>") else {
                try {
                    val encoded = value.encodeValue(ops)
                    val tag = encoded.result().orElse(null)
                    if (tag != null) text.append(NbtUtils.toPrettyComponent(tag)) else
                        text.append(Component.literal("${value.value()} [not serializable]").withStyle(ChatFormatting.GRAY))
                } catch (failure: Exception) {
                    text.append(Component.literal("<unavailable: ${failure.javaClass.simpleName}>").withStyle(ChatFormatting.RED))
                }
            }
            text.append("\n")
        }
    }
    if (changes.isEmpty()) text.append("No components")
    return DeveloperDetailsScreen(parent, "Components · default vs held", text)
}

private fun keybindings(): List<DeveloperRow> {
    val bindings = Minecraft.getInstance().options.keyMappings.toList()
    val conflicts = developerConflicts(bindings.map { if (it.isUnbound) null else it.saveString() })
    return bindings.mapIndexed { index, key ->
        val name = Component.translatable(key.name).string
        val binding = if (key.isUnbound) "Unbound" else key.translatedKeyMessage.string
        val others = conflicts[index].orEmpty().map { bindings[it].name }
        val status = if (key.isUnbound) "Unbound" else if (others.isNotEmpty()) "Conflict" else "Bound"
        val label = "$name · $binding · $status"
        DeveloperRow(label, "$label ${key.name} ${key.category.label().string} ${key.saveString()} ${others.joinToString(" ")}") { parent ->
            showDetails(parent, "Keybinding", "$label\nID: ${key.name}\nCategory: ${key.category.label().string}\nEffective: ${key.saveString()}\nDefault: ${key.defaultKey.name}\nConflicts: ${others.joinToString().ifEmpty { "None" }}\nSame effective binding only; mod contexts may differ.")
        }
    }.sortedBy { it.label }
}

private fun languageData(): Map<String, String> {
    val language = Language.getInstance()
    require(language is ClientLanguage) { "Current language is not ClientLanguage; join/reload the client first" }
    return (language as ClientLanguageAccessor).`spotlight$storage`().toMap()
}

private fun translations(): List<DeveloperRow> = languageData().entries.sortedBy { it.key }.map { (key, value) ->
    DeveloperRow("$key · $value") { parent ->
        Minecraft.getInstance().gui.setScreen(DeveloperDetailsScreen(parent, "Translation", Component.literal("$key\n\n$value\n\nCurrent client Language snapshot"), "Resource pack provenance") { screen ->
            showDetails(screen, "Translation providers", translationProviders(key))
        })
    }
}

private fun translationProviders(key: String): String {
    val client = Minecraft.getInstance()
    val manager = client.resourceManager
    val codes = listOf("en_us", client.languageManager.selected).distinct()
    return buildString {
        appendLine("$key\nCurrent value: ${Language.getInstance().getOrDefault(key)}")
        appendLine("Definitions in actual language resource stacks · low to high file priority")
        appendLine("Language loading may apply namespace rules/mod transformations; definitions are not proof of the final winner.")
        codes.forEach { code -> manager.namespaces.sorted().forEach namespaceLoop@ { namespace ->
            val id = Identifier.tryParse(developerResourceId("$namespace:lang/$code.json")) ?: return@namespaceLoop
            manager.getResourceStack(id).forEach { resource ->
                try {
                    var found: String? = null
                    resource.open().use { Language.loadFromJson(it) { candidate, value -> if (candidate == key) found = value } }
                    if (found != null) appendLine("$id · ${resource.sourcePackId()}\n  $found")
                } catch (failure: Exception) {
                    appendLine("$id · ${resource.sourcePackId()} · unavailable: ${failure.javaClass.simpleName}")
                }
            }
        } }
        append("No files extracted. Runtime-only translations may have no resource provider.")
    }
}

private fun resourcePrompt(parent: Screen): Screen = PromptScreen(parent, "Resource provider · resource ID", "", "minecraft:textures/block/stone.png or minecraft:lang/en_us.json", { input ->
    val id = requireNotNull(Identifier.tryParse(developerResourceId(input))) { "Invalid resource ID" }
    val manager = Minecraft.getInstance().resourceManager
    val providers = manager.getResourceStack(id).map { it.sourcePackId() }
    showDetails(parent, "Resource providers", developerProviderLines(id.toString(), providers, manager.getResource(id).orElse(null)?.sourcePackId()))
})
