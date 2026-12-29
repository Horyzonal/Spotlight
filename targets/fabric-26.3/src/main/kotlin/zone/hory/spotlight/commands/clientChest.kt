package zone.hory.spotlight.commands


import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.ClientChestScreen
import net.minecraft.client.Minecraft


fun registerClientChest() {
    registerCommand("client_chest", "Client chest", "Searchable item templates and named collections; save copies in any mode, obtain in Creative", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ClientChestScreen(client.gui.screen()))
    }
}
