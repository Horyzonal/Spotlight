package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.platform.BundleInfo
import zone.hory.spotlight.platform.CustomCommands
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen

/** Manage custom command bundles: enable/disable, reload, remove. */
class CustomCommandsScreen(private val parent: Screen?) : Screen(catalogText("Custom Commands")) {
    private var query = ""
    private var bundles = emptyList<BundleInfo>()
    private var results = emptyList<BundleInfo>()
    private var selected = 0
    private var offset = 0
    private val rowStep get() = SpotlightTheme.metric("compactRowHeight", 24, 22, 80) + 2
    private var count = 1
    private var left = 0
    private var panelWidth = 1
    private var error: String? = null
    private lateinit var search: EditBox
    private lateinit var toggleButton: Button
    private val rows = mutableListOf<Button>()

    override fun isPauseScreen() = false

    override fun init() {
        rows.clear()
        panelWidth = minOf(SpotlightTheme.metric("paletteWidth", 560, 160, 4096), (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        count = ((height - 180) / rowStep).coerceIn(1, 12)
        search = addRenderableWidget(SpotlightEditBox(font, left, 44, panelWidth, 20, catalogText("Search bundles")))
        search.setMaxLength(128)
        search.value = query
        search.setResponder { query = it; selected = 0; offset = 0; refresh() }
        load()
        val cell = (panelWidth - 12) / 4
        toggleButton = catalogButton("Enable/Disable", left, height - 94, cell) { toggle() }
        addRenderableWidget(toggleButton)
        addRenderableWidget(catalogButton("Reload · $primaryModifierLabel+R", left + (cell + 4), height - 94, cell) { reload() })
        addRenderableWidget(catalogButton("Remove… · $primaryModifierLabel+Shift+D", left + 2 * (cell + 4), height - 94, cell) { remove() })
        addRenderableWidget(catalogButton("Back · Esc", left + 3 * (cell + 4), height - 94, cell) { onClose() })
        refresh()
        setInitialFocus(search)
    }

    private fun load() {
        bundles = try {
            CustomCommands.bundles()
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
            emptyList()
        }
    }

    private fun refresh() {
        results = bundles.filter { query.isBlank() || it.name.contains(query, true) || it.source.contains(query, true) }
        selected = selected.coerceIn(0, (results.size - 1).coerceAtLeast(0))
        offset = offset.coerceIn((selected - count + 1).coerceAtLeast(0), selected)
        rows.forEach(::removeWidget)
        rows.clear()
        results.drop(offset).take(count).forEachIndexed { index, bundle ->
            val status = if (bundle.enabled) "Enabled" else "Disabled"
            val label = "${if (offset + index == selected) "• " else ""}${bundle.name} · ${bundle.commands.size} commands · $status"
            rows += addRenderableWidget(catalogButton(label, left, 72 + index * rowStep, panelWidth) {
                selected = offset + index
                refresh()
            })
        }
        toggleButton.message = catalogText(
            if (chosen()?.enabled == true) "Disable · $primaryModifierLabel+T" else "Enable · $primaryModifierLabel+T"
        )
        markSelected(rows, offset, selected)
        search.message = catalogText("Search bundles. ${results.getOrNull(selected)?.name ?: "No matches"}. ${if (results.isEmpty()) 0 else selected + 1} of ${results.size}. ${error.orEmpty()}")
    }

    private fun chosen(): BundleInfo? =
        results.getOrNull(rows.indexOfFirst { it.isFocused }.takeIf { it >= 0 }?.plus(offset) ?: selected)

    private fun toggle() {
        val bundle = chosen() ?: return
        CustomCommands.setEnabled(bundle.source, !bundle.enabled)
        notifySpotlight("${if (bundle.enabled) "Disabled" else "Enabled"} ${bundle.name}")
        load()
        refresh()
    }

    private fun reload() {
        CustomCommands.reload()
        load()
        refresh()
        notifySpotlight("Reloaded custom commands")
    }

    private fun remove() {
        val bundle = chosen() ?: return
        minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Remove ${bundle.name}?", "Deletes ${bundle.source}.json from config/spotlight/commands. This cannot be undone.") {
            CustomCommands.remove(bundle.source)
            notifySpotlight("Removed ${bundle.name}")
            load()
            refresh()
        })
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        if (primaryModifier(event) && !event.hasAltDown()) {
            when (event.key()) {
                InputConstants.KEY_T -> { toggle(); return true }
                InputConstants.KEY_R -> { reload(); return true }
                InputConstants.KEY_D -> if (event.hasShiftDown()) { remove(); return true }
                InputConstants.KEY_W -> { onClose(); return true }
            }
        }
        if (!primaryModifier(event) && !event.hasAltDown() && (search.isFocused || rows.any { it.isFocused })) {
            if (event.isDown || event.isUp) {
                selected = (rows.indexOfFirst { it.isFocused }.takeIf { it >= 0 }?.plus(offset) ?: selected) + if (event.isDown) 1 else -1
                refresh(); setFocused(search); return true
            }
            if (event.isConfirmation) { toggle(); return true }
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (vertical != 0.0) { selected += if (vertical > 0) -1 else 1; refresh(); return true }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    }

    override fun tick() {
        super.tick()
        rows.indexOfFirst { it.isFocused }.takeIf { it >= 0 }?.let { selected = offset + it }
        markSelected(rows, offset, selected)
        toggleButton.active = chosen() != null
        toggleButton.message = catalogText(if (chosen()?.enabled == true) "Disable · $primaryModifierLabel+T" else "Enable · $primaryModifierLabel+T")
    }

    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogText("Custom Commands · config/spotlight/commands"), left, 20, SpotlightTheme.color(0xFFF2F5FC))
        if (results.isEmpty()) graphics.themeText(font, catalogText("No bundles. Drop .json files in config/spotlight/commands/ — they hot-reload."), left, 76, SpotlightTheme.color(0xFF9DADC3))
        chosen()?.let { bundle ->
            val status = if (bundle.enabled) "Enabled" else "Disabled"
            graphics.themeText(font, catalogText("Target: ${bundle.name} · $status"), left, height - 128, SpotlightTheme.color(0xFF81B8FF))
            val commands = bundle.commands.joinToString(", ") { it.name }.ifBlank { "No commands" }
            val detail = if (bundle.error != null) "Error: ${bundle.error} · $commands" else commands
            val detailColor = SpotlightTheme.color(if (bundle.error != null) 0xFFFFB4A9 else 0xFF9DADC3)
            graphics.themeText(font, catalogClip(font, detail, panelWidth), left, height - 112, detailColor)
        }
        error?.let { graphics.themeText(font, catalogClip(font, it, panelWidth), left, height - 144, SpotlightTheme.color(0xFFFFB4A9)) }
        catalogHints(graphics, font, width, height, "↑↓ Navigate · Enter Toggle · ${primaryModifierLabel}+R Reload · Esc Back")
        menuEnd(graphics)
    }
}
