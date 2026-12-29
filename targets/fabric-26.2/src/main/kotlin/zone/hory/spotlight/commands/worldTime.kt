package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.reportDebug
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft

internal fun registerWorldTime() {
    registerCommand("world_time", "World time", "Day count, dayTime (overworld clock), gameTime and current dimension weather", unavailable = ::worldUnavailable) {
        val level = requireNotNull(Minecraft.getInstance().level) { "Join a world first" }
        val dayTime = level.overworldClockTime
        reportDebug("World time", "day=${Math.floorDiv(dayTime, 24000L)} (zero-based); dayTime=$dayTime (overworld clock ticks); time of day=${Math.floorMod(dayTime, 24000L)}/24000; gameTime=${level.gameTime}; current dimension bright outside=${level.isBrightOutside}; raining=${level.isRaining}; thundering=${level.isThundering}")
    }
}
