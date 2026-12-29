package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.reportDebug
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft
import net.minecraft.world.DifficultyInstance
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.status.ChunkStatus

private val moonPhases = listOf("Full moon", "Waning gibbous", "Third quarter", "Waning crescent", "New moon", "Waxing crescent", "First quarter", "Waxing gibbous")

internal fun registerMoonPhase() {
    registerCommand("moon_phase", "Moon phase", "Current moon phase and Minecraft days until next full moon", unavailable = ::worldUnavailable) {
        val level = requireNotNull(Minecraft.getInstance().level) { "Join a world first" }
        val day = Math.floorDiv(level.overworldClockTime, 24000L)
        val phase = Math.floorMod(day, 8L).toInt()
        reportDebug("Moon phase", "${moonPhases[phase]}; ${Math.floorMod(-day, 8L)} Minecraft days until next full moon")
    }
}

internal fun registerLocalDifficulty() {
    registerCommand("local_difficulty", "Local difficulty", "Client-known local difficulty and inhabited time for current loaded chunk", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val pos = requireNotNull(client.player) { "Join a world first" }.blockPosition()
        val chunk = requireNotNull(level.getChunkSource().getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)) { "Current chunk is not loaded" }
        val difficulty = DifficultyInstance(level.difficulty, level.overworldClockTime, chunk.inhabitedTime, 0f)
        val inhabitedTicks = chunk.inhabitedTime
        reportDebug("Local difficulty", "${difficulty.effectiveDifficulty}; inhabited time=$inhabitedTicks ticks (${inhabitedTicks / 72000.0} days)")
    }
}
