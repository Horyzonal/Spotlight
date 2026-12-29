package zone.hory.spotlight.ui

import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
import net.minecraft.world.level.GameType

object InventoryStorageButtons {
    /** Attach after Creative inventory initialization; never add survival inventory controls. */
    fun attach(screen: Screen) {
        if (screen !is CreativeModeInventoryScreen || Minecraft.getInstance().gameMode?.playerMode != GameType.CREATIVE) return
        val buttons = Screens.getWidgets(screen)
        val labels = listOf("Client chest", "Saved kits", "Item archive")
        if (buttons.any { it.message.string == labels.first() }) return
        labels.forEachIndexed { index, label ->
            buttons.add(catalogButton(label, 4, 4 + index * 24, 104) {
                val next = when (index) { 0 -> ClientChestScreen(screen); 1 -> KitScreen(screen); else -> ArchiveScreen(screen) }
                Minecraft.getInstance().gui.setScreen(next)
            })
        }
    }
}

internal class StorageConfirmationScreen(parent: Screen, private val confirm: () -> Unit) : StorageScreen(parent, "Restore saved vault revision?") {
    override fun build() {
        text("Current vault remains in revision history. Real items never change.")
        row("Cancel", "Restore revision") { if (it == 0) onClose() else { onClose(); confirm() } }
    }
}
