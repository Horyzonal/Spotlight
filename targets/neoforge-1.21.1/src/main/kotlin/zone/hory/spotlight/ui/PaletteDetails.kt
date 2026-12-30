package zone.hory.spotlight.ui

import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.platform.ItemFacts
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.SpotlightClipboard
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.HolderLookup
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.world.Container
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.ItemStack
import org.lwjgl.glfw.GLFW

internal fun itemRecipes(parent: Screen, id: String): Screen = RecipeScreen(parent, Spotlight.stack(id))
internal fun itemEnchantments(parent: Screen, id: String): Screen = EnchantmentCompatibilityScreen(parent, Spotlight.stack(id))

internal fun paletteDetailsText(entry: Entry, stack: ItemStack?, detail: String, inventory: Container?, registries: HolderLookup.Provider?) = buildString {
    val item = stack?.takeUnless { it.isEmpty }
    val blockId = if (entry.id.startsWith("block:")) entry.id.removePrefix("block:") else
        (item?.item as? BlockItem)?.let { BuiltInRegistries.BLOCK.getKey(it.block).toString() }
    val block = blockId?.let(ItemFacts::block)
    if (item == null) {
        appendLine("${entry.title} · ${entry.id}")
        listOf(detail, entry.detail).distinct().filter { it.isNotBlank() }.forEach { appendLine(it) }
        if (entry.searchMetadata.isNotEmpty()) appendLine(entry.searchMetadata.joinToString(" · "))
        if (block != null) append("\nBlock facts · default state\n${itemFactsText(ItemStack.EMPTY, block, null).string}")
        return@buildString
    }

    val id = BuiltInRegistries.ITEM.getKey(item.item).toString()
    appendLine("${item.hoverName.string} ×${item.count} · $id")
    if (detail.isNotBlank() && detail != id) appendLine(detail)
    appendLine(if (block == null) "\nFacts" else "\nFacts · default block state")
    appendLine(itemFactsText(item, block, null).string)

    appendLine("\nInventory · same item ID")
    if (inventory == null) appendLine("Join a world to check inventory") else {
        var total = 0
        for (slot in 0 until inventory.containerSize) {
            val found = inventory.getItem(slot)
            if (found.isEmpty || found.item != item.item) continue
            val label = when {
                slot < Inventory.getSelectionSize() -> "Hotbar ${slot + 1}"
                slot < Inventory.INVENTORY_SIZE -> "Inventory ${slot - Inventory.getSelectionSize() + 1}"
                else -> listOf(net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST, net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET)[slot].serializedName ?: "Equipment"
            }
            appendLine("$label (slot $slot) ×${found.count}")
            total += found.count
        }
        appendLine(if (total == 0) "No matches" else "Total: $total")
    }

    appendLine("\nComponents")
    val ops = registries?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
    val components = item.components.map { component ->
        val key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type())
        val value = try {
            component.encodeValue(ops).result().orElse(null)?.toString() ?: component.value().toString()
        } catch (_: Exception) { "<unavailable>" }
        "$key = $value"
    }
    append(components.sorted().joinToString("\n").ifEmpty { "None" })
}

internal class PaletteDetails(
    private val parent: Screen, private val entry: Entry, stack: ItemStack?, private val detail: String,
) : Screen(catalogText("Quick Look · ${entry.title}")) {
    private val stack = stack?.takeUnless { it.isEmpty }?.copy()
    private val blockId = entry.id.takeIf { it.startsWith("block:") }?.removePrefix("block:")
    private var textMode = false
    private var facts: ItemFactsPanel? = null
    private lateinit var body: FittingMultiLineTextWidget

    override fun isPauseScreen() = false
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun init() {
        val panelWidth = minOf(560, (width - 16).coerceAtLeast(1))
        val left = (width - panelWidth) / 2
        val visual = stack != null || blockId != null
        val availableHeight = (height - if (visual) 84 else 60).coerceAtLeast(1)
        val value = stack ?: ItemStack.EMPTY
        facts = if (visual) addRenderableWidget(ItemFactsPanel(font, left, 28, panelWidth,
            minOf(availableHeight, itemFactsPreferredHeight(value, panelWidth, blockId)))).also {
            it.select(value, blockId)
            it.visible = !textMode
            it.active = !textMode
        } else null
        val text = if (!visual || textMode) paletteDetailsText(entry, stack, detail, minecraft!!.player?.inventory, minecraft!!.connection?.registryAccess()) else ""
        body = addRenderableWidget(catalogDetails(left, 28, panelWidth, availableHeight, catalogText(text), font)).also {
            it.visible = !visual || textMode
            it.active = it.visible
        }
        if (visual) {
            val toggleWidth = (panelWidth * 2 / 3).coerceAtLeast(1)
            lateinit var toggle: net.minecraft.client.gui.components.Button
            toggle = addRenderableWidget(catalogButton(if (textMode) "Fact cards" else "Components / inventory", left, height - 50, toggleWidth) {
                textMode = !textMode
                if (textMode) body.message = catalogText(paletteDetailsText(entry, stack, detail, minecraft!!.player?.inventory, minecraft!!.connection?.registryAccess()))
                body.visible = textMode
                body.active = textMode
                facts?.let { it.visible = !textMode; it.active = !textMode }
                toggle.message = catalogText(if (textMode) "Fact cards" else "Components / inventory")
                setFocused(if (textMode) body else facts ?: body)
            })
            val copyId = blockId ?: BuiltInRegistries.ITEM.getKey(value.item).toString()
            addRenderableWidget(catalogButton("Copy ID", left + toggleWidth + 4, height - 50,
                (panelWidth - toggleWidth - 4).coerceAtLeast(1)) { SpotlightClipboard.copy(copyId) })
        }
        addRenderableWidget(catalogButton("Back (Space / Esc)", left, height - 26, panelWidth) { onClose() })
        setInitialFocus(if (body.visible) body else facts ?: body)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        when (event.key()) {
            GLFW.GLFW_KEY_SPACE -> onClose()
            GLFW.GLFW_KEY_PAGE_UP -> scrollPage(-1)
            GLFW.GLFW_KEY_PAGE_DOWN -> scrollPage(1)
            else -> return super.keyPressed(event.key(), event.scancode(), event.modifiers())
        }
        return true
    }

    private fun scrollPage(direction: Int) {
        val panel = facts?.takeIf { it.visible }
        if (panel != null) {
            setFocused(panel)
            panel.setScrollAmount(panel.scrollAmount() + direction * panel.height.toDouble())
        } else {
            setFocused(body)
            body.mouseScrolled(body.x + 1.0, body.y + 1.0, 0.0, -direction * body.height / 4.5)
        }
    }

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        val inset = if (stack == null) 0 else 22
        if (stack != null) g.renderItem(stack, body.x, 6)
        g.themeText(font, catalogClip(font, title.string, body.width - inset), body.x + inset, 10, SpotlightTheme.color(0xFFF2F5FC))
        super.render(g, mouseX, mouseY, delta)
        menuEnd(g)
    }
}
