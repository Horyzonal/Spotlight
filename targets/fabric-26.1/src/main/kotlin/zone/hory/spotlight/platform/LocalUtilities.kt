package zone.hory.spotlight.platform

import zone.hory.spotlight.core.LocalDeathTransition
import zone.hory.spotlight.core.LocalLocationFormat
import zone.hory.spotlight.core.LocalNote
import zone.hory.spotlight.core.LocalNoteKind
import zone.hory.spotlight.core.LocalNotes
import zone.hory.spotlight.core.SavedLocation
import zone.hory.spotlight.core.ScreenshotLibrary
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.util.Util
import java.nio.file.Path
import java.util.UUID

object LocalUtilities {
    private val stores = mutableMapOf<String, LocalNotes>()
    private val transition = LocalDeathTransition()
    private val pending = linkedMapOf<UUID, LocalNote>()
    private var ticks = 0
    private var lastFailure: String? = null

    fun notes(scope: String = Spotlight.scope()): LocalNotes = stores.getOrPut(scope) {
        LocalNotes(FabricLoader.getInstance().configDir.resolve("spotlight"), scope)
    }

    fun screenshots(): ScreenshotLibrary = ScreenshotLibrary(Minecraft.getInstance().gameDirectory.toPath().resolve("screenshots"))

    fun openScreenshot(path: Path) {
        Util.getPlatform().openFile(screenshots().checked(path).toFile())
    }

    fun copy(location: SavedLocation, format: LocalLocationFormat) {
        SpotlightClipboard.copy(format.format(location))
        notifySpotlight("${format.title} copied; waypoint import is manual")
    }

    fun putWorldNote(scope: String, text: String, location: SavedLocation?, id: UUID = UUID.randomUUID()) {
        require(scope == Spotlight.scope()) { "World changed; reopen notes" }
        notes(scope).put(LocalNote(id, LocalNoteKind.WORLD, text, System.currentTimeMillis(), location))
    }

    fun putPlayerNote(scope: String, uuid: UUID, label: String, text: String) {
        require(scope == Spotlight.scope()) { "World changed; reopen player notes" }
        notes(scope).put(LocalNote(uuid, LocalNoteKind.PLAYER, text, System.currentTimeMillis(), player = uuid, label = label))
    }

    /** Main client end-tick hook. No event registration or initialize call required. */
    fun tick() {
        val client = Minecraft.getInstance()
        val player = client.player
        val session = player?.takeIf { client.level != null && it.level() === client.level && client.connection != null && !it.isRemoved }
        if (transition.observe(session, session != null && !session.isDeadOrDying)) {
            try {
                val location = LocationActions.current("Death location")
                // Client damage source is often absent. Never infer it from chat or earlier hits.
                val cause = player?.lastDamageSource?.type()?.msgId()?.takeIf {
                    it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl)
                } ?: "Unknown"
                val note = LocalNote(UUID.randomUUID(), LocalNoteKind.DEATH, cause, System.currentTimeMillis(), location)
                pending[note.id] = note
            } catch (failure: Exception) {
                notifySpotlight("Cannot capture client death location: ${failure.message}")
            }
        }
        if (pending.isEmpty() || ++ticks % 100 != 1) return
        val iterator = pending.values.iterator()
        while (iterator.hasNext()) {
            val note = iterator.next()
            try {
                notes(requireNotNull(note.location).scope).put(note)
                iterator.remove()
                lastFailure = null
                notifySpotlight("Death recorded locally: ${note.text}")
            } catch (failure: Exception) {
                val message = "Death save not confirmed; retained for retry: ${failure.message}"
                if (lastFailure != message) notifySpotlight(message)
                lastFailure = message
            }
        }
    }

    fun pendingDeaths(): Int = pending.size
}
