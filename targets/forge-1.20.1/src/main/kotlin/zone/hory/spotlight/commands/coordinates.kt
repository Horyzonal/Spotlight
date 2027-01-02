package zone.hory.spotlight.commands

import net.minecraft.client.Minecraft
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.platform.SpotlightClipboard
import java.util.Locale

internal fun registerCoordinates() {
    registerCommand("copy_coordinates", "Copy coordinates", "Copy your current coordinates.", unavailable = ::worldUnavailable) {
        SpotlightClipboard.copy(coordinates())
    }
}

internal fun coordinates(): String {
    val player = requireNotNull(Minecraft.getInstance().player) { "Join a world first" }
    return String.format(Locale.ROOT, "%.2f %.2f %.2f", player.x, player.y, player.z)
}
