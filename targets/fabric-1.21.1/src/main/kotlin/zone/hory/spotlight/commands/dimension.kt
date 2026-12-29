package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.reportDebug
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft

internal fun registerDimension() {
    registerCommand("dimension_info", "Dimension info", "Dimension registry ID, build height and sea level", unavailable = ::worldUnavailable) {
        val level = requireNotNull(Minecraft.getInstance().level) { "Join a world first" }
        reportDebug("Dimension info", "${level.dimension().location()}; min Y=${level.minBuildHeight}; max Y=${level.maxBuildHeight} (exclusive); height=${level.height}; sea level=${level.seaLevel}")
    }
}
