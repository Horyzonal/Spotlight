package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.reportDebug
import net.minecraft.client.Minecraft

internal fun registerFps() {
    registerCommand("fps", "FPS frame rate", "Show frames per second.") {
        reportDebug("FPS", "${Minecraft.getInstance().fps} frames/s")
    }
}
