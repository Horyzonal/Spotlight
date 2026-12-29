package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.inventory.SlotGroup
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.Container
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import java.util.Locale

internal data class PaletteInventoryMatch(val slot: Int, val stack: ItemStack) {
    val label: String get() = when {
        slot < Inventory.SELECTION_SIZE -> "Hotbar ${slot + 1}"
        slot < Inventory.INVENTORY_SIZE -> "Inventory ${slot - Inventory.SELECTION_SIZE + 1}"
        else -> Inventory.EQUIPMENT_SLOT_MAPPING[slot]?.serializedName ?: "Equipment"
    }
    val id: String get() = BuiltInRegistries.ITEM.getKey(stack.item).toString()
    val description: String get() = "$label (slot $slot) · ${stack.hoverName.string} ×${stack.count} · $id"
}

internal fun paletteInventoryMatches(inventory: Container?, query: String): List<PaletteInventoryMatch> {
    if (inventory == null) return emptyList()
    val text = query.trim().removePrefix("item:").lowercase(Locale.ROOT)
    val key = Identifier.tryParse(text)
    val exact = key?.takeIf { BuiltInRegistries.ITEM.containsKey(it) }?.let { BuiltInRegistries.ITEM.getValue(it) }
    val words = text.split(Regex("\\s+"))
    return buildList {
        for (slot in 0 until inventory.containerSize) {
            val stack = inventory.getItem(slot)
            if (stack.isEmpty) continue
            val matches = if (exact != null) stack.item == exact else {
                val searchable = "${BuiltInRegistries.ITEM.getKey(stack.item)} ${stack.hoverName.string} ${ItemStack(stack.item).hoverName.string}"
                    .lowercase(Locale.ROOT)
                words.all { it in searchable }
            }
            if (matches) add(PaletteInventoryMatch(slot, stack.copy()))
        }
    }
}

internal fun paletteInventorySlotMatches(slot: net.minecraft.world.inventory.Slot, inventory: Container, matches: Set<Int>): Boolean =
    slot.container === inventory && slot.containerSlot in matches && slot.isActive

internal class PaletteInventoryScreen(private val parent: Screen, private val id: String) :
    InventoryScreen(requireNotNull(Minecraft.getInstance().player) { "Join a world to find items" }) {
    override fun isPauseScreen() = false
    override fun onClose() { minecraft.gui.setScreen(parent) }

    override fun containerTick() {
        // Keep the real player inventory visible in Creative instead of switching to its catalog.
        if (minecraft.player?.hasInfiniteMaterials() != true) super.containerTick()
    }

    override fun extractSlots(graphics: GuiGraphicsExtractor) {
        super.extractSlots(graphics)
        val inventory = minecraft.player?.inventory ?: return
        val matches = paletteInventoryMatches(inventory, id)
        val indices = matches.mapTo(mutableSetOf()) { it.slot }
        children().filterIsInstance<SlotGroup>().flatMap { it.children() }.forEach { widget ->
            val slot = widget.slot()
            if (slot.container !== inventory || !slot.isActive || !widget.isVisible) return@forEach
            if (paletteInventorySlotMatches(slot, inventory, indices)) {
                graphics.outline(widget.x, widget.y, widget.width, widget.height, SpotlightTheme.color(0xFF81B8FF))
                graphics.outline(widget.x - 1, widget.y - 1, widget.width + 2, widget.height + 2, SpotlightTheme.color(0xFF81B8FF))
            } else {
                val dim = SpotlightTheme.color(0xFF101722) and 0x00FFFFFF or 0x88000000.toInt()
                graphics.fill(widget.x + 1, widget.y + 1, widget.right - 1, widget.bottom - 1, dim)
            }
        }
        val name = matches.firstOrNull()?.stack?.hoverName?.string ?: id
        val status = if (matches.isEmpty()) "No matches: $id" else "$name · ${matches.sumOf { it.stack.count }} in ${matches.size} slots"
        val y = (topPos - 24).coerceAtLeast(2)
        val text = catalogClip(font, "$status · Esc Back", (width - 16).coerceAtLeast(1))
        val x = (width - font.width(text)) / 2
        graphics.fill(x - 4, y - 3, x + font.width(text) + 4, y + font.lineHeight + 3, SpotlightTheme.color(0xFF101722))
        graphics.themeText(font, text, x, y, SpotlightTheme.color(0xFFF2F5FC))
    }
}
