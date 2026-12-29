package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.Container
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import java.util.Locale

internal data class PaletteInventoryMatch(val slot: Int, val stack: ItemStack) {
    val label: String get() = when {
        slot < Inventory.getSelectionSize() -> "Hotbar ${slot + 1}"
        slot < Inventory.INVENTORY_SIZE -> "Inventory ${slot - Inventory.getSelectionSize() + 1}"
        else -> listOf(net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST, net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET)[slot].serializedName ?: "Equipment"
    }
    val id: String get() = BuiltInRegistries.ITEM.getKey(stack.item).toString()
    val description: String get() = "$label (slot $slot) · ${stack.hoverName.string} ×${stack.count} · $id"
}

internal fun paletteInventoryMatches(inventory: Container?, query: String): List<PaletteInventoryMatch> {
    if (inventory == null) return emptyList()
    val text = query.trim().removePrefix("item:").lowercase(Locale.ROOT)
    val key = ResourceLocation.tryParse(text)
    val exact = key?.takeIf { BuiltInRegistries.ITEM.containsKey(it) }?.let { BuiltInRegistries.ITEM.get(it) }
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
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun containerTick() {
        // Keep the real player inventory visible in Creative instead of switching to its catalog.
        if (minecraft!!.player?.hasInfiniteMaterials() != true) super.containerTick()
    }

    override fun renderLabels(graphics: GuiGraphics, mouseX: Int, mouseY: Int) {
        super.renderLabels(graphics, mouseX, mouseY)
        graphics.pose().pushPose()
        graphics.pose().translate(-leftPos.toFloat(), -topPos.toFloat(), 0f)
        val inventory = minecraft!!.player?.inventory ?: return
        val matches = paletteInventoryMatches(inventory, id)
        val indices = matches.mapTo(mutableSetOf()) { it.slot }
        menu.slots.forEach { slot ->
            if (slot.container !== inventory || !slot.isActive) return@forEach
            val x = leftPos + slot.x
            val y = topPos + slot.y
            if (paletteInventorySlotMatches(slot, inventory, indices)) {
                graphics.renderOutline(x, y, 16, 16, SpotlightTheme.color(0xFF81B8FF))
                graphics.renderOutline(x - 1, y - 1, 18, 18, SpotlightTheme.color(0xFF81B8FF))
            } else {
                val dim = SpotlightTheme.color(0xFF101722) and 0x00FFFFFF or 0x88000000.toInt()
                graphics.fill(x + 1, y + 1, x + 15, y + 15, dim)
            }
        }
        val name = matches.firstOrNull()?.stack?.hoverName?.string ?: id
        val status = if (matches.isEmpty()) "No matches: $id" else "$name · ${matches.sumOf { it.stack.count }} in ${matches.size} slots"
        val y = (topPos - 24).coerceAtLeast(2)
        val text = catalogClip(font, "$status · Esc Back", (width - 16).coerceAtLeast(1))
        val x = (width - font.width(text)) / 2
        graphics.fill(x - 4, y - 3, x + font.width(text) + 4, y + font.lineHeight + 3, SpotlightTheme.color(0xFF101722))
        graphics.themeText(font, text, x, y, SpotlightTheme.color(0xFFF2F5FC))
        graphics.pose().popPose()
    }
}
