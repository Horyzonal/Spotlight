package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import net.minecraft.client.Minecraft
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.InventorySearchScreen
import zone.hory.spotlight.ui.PaletteInventoryScreen

internal fun registerInventory() {
    registerCommand("inventory_search", "Search inventory and storage", "Search live inventory and open containers, plus optional locally remembered container history", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(InventorySearchScreen(client.gui.screen()))
    }
    registerCommand("find_inventory", "Find item in inventory", "Visibly highlights matching slots in your inventory", CommandInput.ITEM, ::worldUnavailable) { context ->
        val client = Minecraft.getInstance()
        val id = requireNotNull(context.itemId) { "Choose an item" }
        Spotlight.stack(id)
        client.gui.setScreen(PaletteInventoryScreen(client.gui.screen() ?: InventorySearchScreen(null), id))
    }
}
