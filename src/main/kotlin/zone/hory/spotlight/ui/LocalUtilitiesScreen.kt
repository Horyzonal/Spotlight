package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.NativeImage
import zone.hory.spotlight.core.LocalLocationFormat
import zone.hory.spotlight.core.LocalNote
import zone.hory.spotlight.core.LocalNoteKind
import zone.hory.spotlight.core.NoteMarkdown
import zone.hory.spotlight.core.SavedLocation
import zone.hory.spotlight.platform.LocalUtilities
import zone.hory.spotlight.platform.LocationActions
import zone.hory.spotlight.platform.LookActions
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.notifySpotlight
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.GuiPipeline
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.renderer.texture.ExternalTextureProvider
import net.minecraft.client.renderer.texture.TextureResources
import net.minecraft.resources.Identifier
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

enum class LocalUtilitiesTab(val command: String, val title: String, val description: String) {
    DEATHS("death_history", "Death history", "Client-observed deaths: local position, dimension, cause and time"),
    SCREENSHOTS("screenshots", "Screenshots", "Search, preview, rename and open local PNG screenshots"),
    PLAYERS("player_notes", "Player notes", "Private UUID-keyed notes; labels never resolve identities online"),
    WORLD("world_notes", "World notes", "Per-world notes with explicit coordinate actions"),
    LOCATIONS("copy_location_formats", "Copy location formats", "Coordinates, dimension, Xaero and JourneyMap clipboard exports"),
}

class LocalUtilitiesScreen(parent: Screen?, private var tab: LocalUtilitiesTab = LocalUtilitiesTab.DEATHS) :
    StorageScreen(parent, tab.title) {
    private val scope = if (worldUnavailable() == null) Spotlight.scope() else null
    private var query = ""


    override fun build() {
        row(*LocalUtilitiesTab.entries.map { it.title }.toTypedArray()) {
            tab = LocalUtilitiesTab.entries[it]; query = ""; rebuild()
        }
        row("Search: ${query.ifEmpty { "all" }}", "Refresh", "Back") {
            when (it) {
                0 -> prompt("Search ${tab.title}", query, "Local text, UUID, dimension or filename") { query = it }
                1 -> rebuild()
                2 -> onClose()
            }
        }
        if (tab != LocalUtilitiesTab.SCREENSHOTS) {
            require(scope != null && scope == Spotlight.scope()) { "World changed; close and reopen local utilities" }
        }
        when (tab) {
            LocalUtilitiesTab.SCREENSHOTS -> screenshots()
            LocalUtilitiesTab.DEATHS -> {
                text("Observed deaths only · pending saves: ${LocalUtilities.pendingDeaths()}")
                notes(LocalNoteKind.DEATH)
            }
            LocalUtilitiesTab.WORLD -> {
                row("New note here", "At looked block", "At coordinates") {
                    when (it) {
                        0 -> newWorldNote(LocationActions.current("World note"))
                        1 -> newWorldNote(LocationActions.lookedAt("World note"))
                        2 -> prompt("Coordinates", hint = "X Y Z or X, Y, Z; current dimension") { raw ->
                            val xyz = parseLocationCoordinates(raw)
                            val location = LocationActions.current("World note").copy(x = xyz[0], y = xyz[1], z = xyz[2])
                            minecraft.gui.setScreen(NoteEditorScreen(this, "World note") { text ->
                                LocalUtilities.putWorldNote(requireNotNull(scope), text, location)
                            })
                        }
                    }
                }
                notes(LocalNoteKind.WORLD)
            }
            LocalUtilitiesTab.PLAYERS -> {
                row("Choose known player", "Enter UUID") {
                    if (it == 0) minecraft.gui.setScreen(LocalPlayerPicker(this, requireNotNull(scope)))
                    else prompt("Player UUID", hint = "UUID only; no lookup or external requests") { raw ->
                        val uuid = UUID.fromString(raw)
                        require(uuid.toString() == raw.lowercase(java.util.Locale.ROOT)) { "Enter a complete UUID" }
                        minecraft.gui.setScreen(NoteEditorScreen(this, "Player note: $uuid") { text ->
                            LocalUtilities.putPlayerNote(requireNotNull(scope), uuid, uuid.toString(), text)
                        })
                    }
                }
                text("Labels are descriptive only · notes remain scoped to this world/server")
                notes(LocalNoteKind.PLAYER)
            }
            LocalUtilitiesTab.LOCATIONS -> {
                row("Current location", "Looked-at block") {
                    coordinates(if (it == 0) LocationActions.current() else LocationActions.lookedAt())
                }
                val locations = Spotlight.locations().list(requireNotNull(scope)).filter { matches("${it.name} ${it.dimension}") }
                paginate(locations) { location -> row(location.name) { coordinates(location) } }
            }
        }
    }

    private fun matches(text: String) = text.contains(query, ignoreCase = true)

    private fun <T> paginate(values: List<T>, draw: (T) -> Unit) {
        text("${values.size} results · scroll to browse")
        values.forEach(draw)
    }

    private fun notes(kind: LocalNoteKind) {
        val values = LocalUtilities.notes(requireNotNull(scope)).list(kind).filter {
            matches("${it.text} ${it.label} ${it.player ?: ""} ${it.location?.let(LocalLocationFormat.DIMENSION::format) ?: ""} ${localNoteTime(it.time)}")
        }
        paginate(values) { note ->
            val location = note.location?.let { " · ${LocalLocationFormat.DIMENSION.format(it)}" }.orEmpty()
            row("${note.label.ifEmpty { localNoteTime(note.time) }} · ${note.text.replace('\n', ' ')}$location") {
                minecraft.gui.setScreen(LocalNoteDetails(this, requireNotNull(scope), note))
            }

        }
    }

    private fun newWorldNote(location: SavedLocation) {
        minecraft.gui.setScreen(NoteEditorScreen(this, "World note") {
            LocalUtilities.putWorldNote(requireNotNull(scope), it, location)
        })
    }

    private fun coordinates(location: SavedLocation) { minecraft.gui.setScreen(LocalCoordinateActions(this, location)) }

    private fun screenshots() {
        val library = LocalUtilities.screenshots()
        paginate(library.list(query)) { path ->
            row(path.fileName.toString()) { minecraft.gui.setScreen(LocalScreenshotPreview(this, path)) }
        }
    }
}

internal fun localTeleportCommand(location: SavedLocation, currentDimension: String): String {
    require(location.dimension.matches(Regex("[a-z0-9_.-]+:[a-z0-9/._-]+"))) { "Invalid destination dimension" }
    require(location.x.isFinite() && location.y.isFinite() && location.z.isFinite() &&
        location.x in -30_000_000.0..30_000_000.0 && location.z in -30_000_000.0..30_000_000.0 &&
        location.y in -20_000_000.0..20_000_000.0) { "Location outside teleport bounds" }
    val xyz = LocalLocationFormat.COORDINATES.format(location)
    return if (location.dimension == currentDimension) "/tp @s $xyz"
        else "/execute in ${location.dimension} run tp @s $xyz"
}

private fun noteComponent(text: String): net.minecraft.network.chat.Component = net.minecraft.network.chat.Component.empty().apply {
    NoteMarkdown.parse(text).forEach { run ->
        append(net.minecraft.network.chat.Component.literal(run.text).withStyle { it.withBold(run.bold).withItalic(run.italic) })
    }
}

private fun localNoteTime(time: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    .format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

private class LocalNoteDetails(parent: Screen, private val scope: String, private val note: LocalNote) :
    StorageScreen(parent, "Local note") {
    override fun build() {
        text(localNoteTime(note.time))
        note.player?.let { text("${note.label} · $it") }
        val formatted = noteComponent(note.text)
        val textHeight = font.split(formatted, 350).size * font.lineHeight + 8
        addRenderableWidget(catalogDetails(left, cursorY, 360, minOf(140, textHeight), formatted, font))
        cursorY += minOf(140, textHeight) + 8
        note.location?.let { location ->
            row(LocalLocationFormat.DIMENSION.format(location)) { minecraft.gui.setScreen(LocalCoordinateActions(this, location)) }
        }
        if (note.kind != LocalNoteKind.DEATH) row("Edit note") {
            minecraft.gui.setScreen(NoteEditorScreen(this, "Edit private note", note.text) {
                if (note.kind == LocalNoteKind.PLAYER) LocalUtilities.putPlayerNote(scope, requireNotNull(note.player), note.label, it)
                else LocalUtilities.putWorldNote(scope, it, note.location, note.id)
                onClose()
            })
        }
        row("Back") { onClose() }
    }
}

private class LocalCoordinateActions(parent: Screen, private val location: SavedLocation) :
    StorageScreen(parent, "Location actions") {
    override fun build() {
        text(location.name)
        text(LocalLocationFormat.DIMENSION.format(location))
        row("Teleport… (server permissions required)") {
            minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Teleport to ${location.name}?",
                "Sends a teleport command for this world/server. Server permissions are required; the destination may be unsafe.", "Teleport") {
                attempt {
                    require(location.scope == Spotlight.scope()) { "World changed; reopen location actions" }
                    val player = requireNotNull(minecraft.player) { "Join a world first" }
                    require(!player.isDeadOrDying) { "Respawn before teleporting" }
                    val command = localTeleportCommand(location, Spotlight.dimension())
                    Spotlight.executeSlash(command)
                    notifySpotlight("Teleport requested; server may reject")
                    minecraft.gui.setScreen(null)
                }
            })
        }
        for (format in LocalLocationFormat.entries) row("Copy ${format.title}") { LocalUtilities.copy(location, format) }
        row("Save location…", "Look toward location") {
            if (it == 0) minecraft.gui.setScreen(LocationEditScreen(this, location))
            else { LookActions.location(location); notifySpotlight("Looking toward ${location.name}") }
        }
        text(Spotlight.locationSyncStatus())
        row("Sync saved locations via registered adapters") {
                    minecraft.gui.setScreen(PromptScreen(this, "Confirm map sync", "", "Type SYNC; merges saved locations through registered adapters") {
                        require(it == "SYNC") { "Type SYNC to confirm" }
                        require(location.scope == Spotlight.scope()) { "World changed; reopen location actions" }
                        Spotlight.syncLocations()
                    })
                }
        row("Back") { onClose() }
    }
}

private class LocalPlayerPicker(parent: Screen, private val scope: String) : StorageScreen(parent, "Known players · UUID only") {
    private var query = ""
    override fun build() {
        row("Search", "Back") {
            if (it == 0) prompt("Search known players", query) { query = it } else onClose()
        }
        require(scope == Spotlight.scope()) { "World changed; reopen notes" }
        val known = linkedMapOf<UUID, String>()
        LocalUtilities.notes(scope).list(LocalNoteKind.PLAYER).forEach { known[requireNotNull(it.player)] = it.label }
        minecraft.connection?.onlinePlayers?.forEach { known[it.profile.id] = it.profile.name }
        for ((uuid, label) in known.filter { "${it.key} ${it.value}".contains(query, true) }) {
            row("$label · $uuid") {
                val old = LocalUtilities.notes(scope).list(LocalNoteKind.PLAYER).firstOrNull { it.player == uuid }
                minecraft.gui.setScreen(NoteEditorScreen(this, "Private note: $label", old?.text ?: "") {
                    LocalUtilities.putPlayerNote(scope, uuid, label, it)
                })
            }
        }
    }
}

private class LocalScreenshotPreview(private val parent: Screen, private var path: Path) : Screen(catalogText("Screenshot preview")) {
    private val textureId = Identifier.fromNamespaceAndPath("spotlight", "local_screenshot_${UUID.randomUUID().toString().replace("-", "")}")
    private var registered = false
    private var textureResources: TextureResources? = null
    private var imageWidth = 1
    private var imageHeight = 1
    private var error = ""

    override fun isPauseScreen() = false
    override fun init() {
        release()
        try {
            // Screen init/removed run on the client render thread; no GPU work in IO workers.
            NativeImage.read(LocalUtilities.screenshots().read(path)).use { image ->
                imageWidth = image.width; imageHeight = image.height
                val resources = TextureResources.from2dImage({ "Spotlight local screenshot" }, image)
                try {
                    minecraft.textureManager.registerProvider(textureId, ExternalTextureProvider(resources))
                    textureResources = resources
                    registered = true
                } catch (failure: Throwable) { resources.close(); throw failure }
            }
            error = ""
        } catch (failure: Exception) { error = failure.message ?: "Preview unavailable" }
        val w = minOf(420, (width - 16).coerceAtLeast(4))
        val x = (width - w) / 2
        val y = (height - 28).coerceAtLeast(0)
        addRenderableWidget(catalogButton("Open PNG", x, y, w / 3 - 2) { attempt { LocalUtilities.openScreenshot(path) } })
        addRenderableWidget(catalogButton("Rename…", x + w / 3, y, w / 3 - 2) {
            minecraft.gui.setScreen(PromptScreen(this, "Rename screenshot", path.fileName.toString(), "Safe .png filename; existing files never overwritten") {
                path = LocalUtilities.screenshots().rename(path, it)
            })
        })
        addRenderableWidget(catalogButton("Back", x + w * 2 / 3, y, w / 3 - 2) { onClose() })
    }

    private fun attempt(action: () -> Unit) {
        try { action() } catch (failure: Exception) { error = failure.message ?: "Screenshot action failed"; triggerImmediateNarration(true) }
    }
    private fun release() {
        val resources = textureResources
        textureResources = null
        try {
            if (registered) minecraft.textureManager.release(textureId)
        } finally {
            registered = false
            // MC26.4 ExternalTextureProvider does not own/release these GPU resources.
            resources?.close()
        }
    }
    override fun removed() { release(); super.removed() }
    override fun onClose() { minecraft.gui.setScreen(parent) }
    override fun extractRenderState(g: GuiGraphicsExtractor) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        g.themeText(font, catalogClip(font, path.fileName.toString(), (width - 16).coerceAtLeast(1)), 8, 8, SpotlightTheme.color(0xFFF2F5FC))
        if (registered) {
            val scale = minOf((width - 16).coerceAtLeast(1).toDouble() / imageWidth, (height - 76).coerceAtLeast(1).toDouble() / imageHeight)
            val w = (imageWidth * scale).toInt().coerceAtLeast(1)
            val h = (imageHeight * scale).toInt().coerceAtLeast(1)
            g.blit(GuiPipeline.TEXTURED, textureId, (width - w) / 2, 24, 0f, 0f, w, h, imageWidth, imageHeight, imageWidth, imageHeight)
        }
        g.themeText(font, catalogClip(font, error, (width - 16).coerceAtLeast(1)), 8, (height - 44).coerceAtLeast(20), SpotlightTheme.color(0xFFFFB4A9))
        super.extractRenderState(g)
        menuEnd(g)
    }
}
