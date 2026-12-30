package zone.hory.spotlight.ui

import zone.hory.spotlight.core.BlockPaletteColor
import zone.hory.spotlight.core.BlockPaletteMath
import zone.hory.spotlight.platform.BlockPalette
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractTextAreaWidget
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.item.ItemStack

class BlockPaletteScreen(private val parent: Screen, private val blockId: String, initialMode: String = "family") :
    Screen(catalogText("Block palette")) {
    private var mode = initialMode.takeIf { it in listOf("family", "similar", "gradient") } ?: "family"
    private var from = "#202020"
    private var to = "#EEEEEE"
    private var steps = "8"
    private var similarColor: Int? = null
    private var fullBlocksOnly = false
    private var fullBlockColors: List<BlockPaletteColor>? = null
    private lateinit var fullBlocksToggle: net.minecraft.client.gui.components.Button
    private var result: BlockPalette.Result? = null
    private var status = "Loading loaded-pack textures…"
    private var rows = emptyList<BlockPaletteColor>()
    private var targets = emptyList<Int>()
    private var generation = -1L
    private var requestSerial = 0
    private var pending = false
    private var retryTicks = 0

    override fun isPauseScreen() = false
    override fun onClose() { requestSerial++; minecraft.gui.setScreen(parent) }
    override fun removed() { requestSerial++; pending = false; super.removed() }

    override fun init() {
        val panel = minOf(760, (width - 16).coerceAtLeast(1))
        val left = (width - panel) / 2
        val cell = (panel / 3).coerceAtLeast(1)
        listOf("family", "similar", "gradient").forEachIndexed { i, name ->
            addRenderableWidget(catalogButton(name.replaceFirstChar { it.uppercase() }, left + i * cell, 28, cell) {
                mode = name
                fullBlocksToggle.active = mode == "gradient"
                updateRows()
            })
        }
        fun field(x: Int, w: Int, label: String, value: String, change: (String) -> Unit) {
            addRenderableWidget(SpotlightEditBox(font, x, 54, w.coerceAtLeast(1), 20, catalogText(label))).apply {
                setMaxLength(7)
                this.value = value
                setResponder { change(it); updateRows() }
            }
        }
        fun pick(label: String, x: Int, value: String, update: (String) -> Unit) {
            addRenderableWidget(catalogButton("$label $value", x, 54, (cell - 4).coerceAtLeast(1)) {
                minecraft.gui.setScreen(ColorPickerScreen(this, BlockPaletteMath.parseHex(value) ?: 0) { rgb ->
                    update(BlockPaletteMath.hex(rgb))
                    updateRows()
                })
            })
        }
        pick("Start", left, from) { from = it }
        pick("End", left + cell, to) { to = it }
        field(left + 2 * cell, cell, "Gradient steps 2–16", steps) { steps = it }
        fullBlocksToggle = addRenderableWidget(catalogButton(fullBlocksLabel(), left, 78, panel) {
            fullBlocksOnly = !fullBlocksOnly
            fullBlocksToggle.message = catalogText(fullBlocksLabel())
            updateRows()
        })
        fullBlocksToggle.active = mode == "gradient"
        val body = addRenderableWidget(object : AbstractTextAreaWidget(left, 134, panel,
            (height - 166).coerceAtLeast(1), catalogText("Block palette results"), defaultSettings(6)) {
            override fun getInnerHeight() = rows.size * 24
            override fun extractContents(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
                rows.forEachIndexed { i, row ->
                    val y = innerTop + i * 24
                    if (y + 24 < this.y || y > this.y + this.height) return@forEachIndexed
                    val id = Identifier.tryParse(row.id)
                    val stack = id?.takeIf { BuiltInRegistries.BLOCK.containsKey(it) }?.let {
                        ItemStack(BuiltInRegistries.BLOCK.getValue(it)!!.asItem())
                    } ?: ItemStack.EMPTY
                    if (!stack.isEmpty) g.item(stack, innerLeft, y + 2)
                    val supported = result?.colors?.any { it.id == row.id } == true
                    if (supported) g.fill(innerLeft + 20, y + 3, innerLeft + 34, y + 17, row.rgb or 0xFF000000.toInt())
                    val target = targets.getOrNull(i)?.let { " · target ${BlockPaletteMath.hex(it)}" } ?: ""
                    val label = "${row.id} · ${if (supported) BlockPaletteMath.hex(row.rgb) else "texture unavailable"}$target"
                    g.themeText(font, catalogClip(font, label, (panel - 56).coerceAtLeast(1)), innerLeft + 40, y + 6, SpotlightTheme.color(0xFFF2F5FC))
                    if (mouseY in y..y + 23 && mouseX in innerLeft..innerLeft + panel)
                        g.setTooltipForNextFrame(font, catalogText(label), mouseX, mouseY)
                }
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) {
                message = catalogText("$status. " + rows.joinToString(". ") { row ->
                                    "${row.id} ${if (result?.colors?.any { it.id == row.id } == true) BlockPaletteMath.hex(row.rgb) else "texture unavailable"}"
                                })
                defaultButtonNarrationText(output)
            }
        })
        addRenderableWidget(catalogButton("Pick similar color", left + minOf(114, panel / 3), (height - 26).coerceAtLeast(0),
            (panel - minOf(114, panel / 3)).coerceAtLeast(1)) {
            val initial = similarColor ?: result?.colors?.firstOrNull { it.id == BlockPalette.validId(blockId)?.toString() }?.rgb ?: 0x808080
            minecraft.gui.setScreen(ColorPickerScreen(this, initial) { rgb ->
                similarColor = rgb
                mode = "similar"
                fullBlocksToggle.active = false
                updateRows()
            })
        })
        addRenderableWidget(catalogButton("Back (Esc)", left, (height - 26).coerceAtLeast(0), minOf(110, panel)) { onClose() })
        setInitialFocus(body)
        load()
    }

    override fun tick() {
        super.tick()
        if (BlockPalette.generation() != generation) {
            requestSerial++
            pending = false
            result = null
            rows = emptyList()
            load()
        } else if (!pending && result == null && ++retryTicks >= 20) load()
    }

    private fun load() {
        if (pending) return
        generation = BlockPalette.generation()
        retryTicks = 0
        val serial = ++requestSerial
        pending = true
        status = "Loading loaded-pack textures…"
        val accepted = BlockPalette.request(blockId) {
            if (serial == requestSerial) {
                pending = false
                result = it
                fullBlockColors = null
                updateRows()
            }
        }
        if (!accepted) { pending = false; status = "Texture worker busy; retrying…" }
    }

    private fun fullBlocksLabel() = "Full blocks only: ${if (fullBlocksOnly) "On" else "Off"} · gradient · default collision shape"

    private fun updateRows() {
        targets = emptyList()
        val data = result ?: return
        val byId = data.colors.associateBy { it.id }
        val canonical = BlockPalette.validId(blockId)?.toString()
        rows = when (mode) {
            "similar" -> {
                val selected = byId[canonical]
                val target = similarColor ?: selected?.rgb
                if (target == null) {
                    status = "Selected block has no supported representative texture"
                    emptyList()
                } else {
                    status = "Nearest Oklab colors · ${BlockPaletteMath.hex(target)} · ${data.unavailable} unsupported"
                    BlockPaletteMath.similar(data.colors.filter { similarColor != null || it.id != canonical }, target)
                }
            }
            "gradient" -> {
                val a = BlockPaletteMath.parseHex(from)
                val b = BlockPaletteMath.parseHex(to)
                val count = steps.toIntOrNull()
                if (a == null || b == null || count == null || count !in 2..16) {
                    status = "Choose Start and End colors; steps 2–16"
                    emptyList()
                } else {
                    val colors = if (fullBlocksOnly) fullBlockColors ?: data.colors.filter { BlockPalette.isFullBlock(it.id) }
                        .also { fullBlockColors = it } else data.colors
                    if (colors.isEmpty()) {
                        status = "No supported ${if (fullBlocksOnly) "full blocks" else "blocks"} available for this gradient"
                        emptyList()
                    } else {
                        status = "Oklab nearest · ${if (fullBlocksOnly) "full blocks only" else "all shapes"} · repeats allowed · ${data.unavailable} unsupported"
                        targets = BlockPaletteMath.targets(a, b, count)
                        BlockPaletteMath.gradient(colors, a, b, count)
                    }
                }
            }
            else -> {
                val supported = data.family.mapNotNull { byId[it] }
                status = "${data.familySource} · ${supported.size}/${data.family.size} supported textures"
                data.family.map { byId[it] ?: BlockPaletteColor(it, 0) }
            }
        }
        if (data.message != null && data.colors.isEmpty()) status = data.message
    }

    override fun extractRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xFF101722))
        menuBegin(g)
        val available = (width - 16).coerceAtLeast(1)
        g.themeText(font, catalogClip(font, "Block palette · $mode · ${blockId.take(256)}", available), 8, 10, SpotlightTheme.color(0xFFF2F5FC))
        g.themeText(font, catalogClip(font, status, available), 8, 104, SpotlightTheme.color(0xFFF2F5FC))
        g.themeText(font, catalogClip(font, "Representative texture mean (sRGB); not exact appearance. No tint, animation, shaders or special renderers.", available), 8, 118, SpotlightTheme.color(0xFFB3BCD0))
        super.extractRenderState(g, mouseX, mouseY, delta)
        menuEnd(g)
    }
}
