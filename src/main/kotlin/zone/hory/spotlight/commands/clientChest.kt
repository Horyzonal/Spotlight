package zone.hory.spotlight.commands


import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.ClientChestScreen
import net.minecraft.client.Minecraft


fun registerClientChest() {
    registerCommand("client_chest", "Client chest", "Save item copies in collections and add them to inventory.", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ClientChestScreen(client.gui.screen()))
    }
}
