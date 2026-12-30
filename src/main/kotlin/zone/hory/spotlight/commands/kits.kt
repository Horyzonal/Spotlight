package zone.hory.spotlight.commands


import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.KitScreen
import net.minecraft.client.Minecraft


fun registerKits() {
    registerCommand("kits", "Saved kits", "Compare with player inventory; save, replace, delete or restore in Creative", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(KitScreen(client.gui.screen()))
    }
}
