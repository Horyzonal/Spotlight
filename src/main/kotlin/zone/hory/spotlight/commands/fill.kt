package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.FillScreen
import zone.hory.spotlight.platform.commandDispatcher
import net.minecraft.client.Minecraft

internal fun registerFill() {
    registerCommand("fill", "fill", "fill {block} {type filling}; choose block and mode, then select two corners",
        unavailable = { regionCommandUnavailable("fill") }, access = CommandAccess(minPermission = 2)) {
        regionCommandUnavailable("fill")?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(FillScreen(client.gui.screen()))
    }
}

internal fun regionCommandUnavailable(command: String): String? = worldUnavailable() ?:
    if (Minecraft.getInstance().connection?.commandDispatcher()?.root?.getChild(command) == null) {
        "/$command unavailable: server command not advertised (permission required or command absent)"
    } else null
