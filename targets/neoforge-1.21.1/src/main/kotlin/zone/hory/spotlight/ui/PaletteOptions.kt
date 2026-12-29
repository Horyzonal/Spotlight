package zone.hory.spotlight.ui

import zone.hory.spotlight.core.ThemeEntry
import zone.hory.spotlight.core.ThemeLibrary
import zone.hory.spotlight.platform.ChatHistory
import zone.hory.spotlight.platform.ExtendedOptions
import zone.hory.spotlight.platform.ExtendedOptionsStore
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.SpotlightClipboard
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft

private const val GAMMA = "spotlight:gamma"
private const val FOV = "spotlight:fov"
private const val THEMES = "spotlight:themes"

internal class PaletteOptions(
    private val extended: ExtendedOptionsStore? = ExtendedOptions.store,
    private val library: () -> ThemeLibrary = SpotlightTheme::library,
) {
    private var active: String? = null
    val previewId: String? get() = active
    private var themes = emptyList<ThemeEntry>()
    private val gamma get() = extended?.effectiveGamma ?: Minecraft.getInstance()?.options?.gamma()?.get()
    private val fov get() = extended?.effectiveFov ?: Minecraft.getInstance()?.options?.fov()?.get()
    private var selectedTheme: ThemeEntry? = null

    fun label(id: String): String? = when (id) {
        GAMMA -> gamma?.toString()
        FOV -> fov?.let { "$it°" }
        THEMES -> selectedTheme?.name ?: themes.firstOrNull { it.config == SpotlightTheme.config }?.name
            ?: if (SpotlightTheme.isDefault()) "Spotlight Default" else "Current"
        "setting:hotkey" -> zone.hory.spotlight.platform.SpotlightClient.openKeyMapping?.translatedKeyMessage?.string
        else -> setting(id, 0)
    }

    private fun setting(id: String, direction: Int): String? {
        if (!id.startsWith("setting:")) return null
        val settings = Spotlight.spotlightSettings ?: return null
        fun toggle(value: Boolean, save: (Boolean) -> Unit): String {
            val next = if (direction == 0) value else !value
            if (next != value) save(next)
            return if (next) "ON" else "OFF"
        }
        fun step(value: Int, save: (Int) -> Unit): String {
            val next = (value + direction * 5).coerceIn(50, 200)
            if (next != value) save(next)
            return "$next%"
        }
        return with(settings) {
            when (id) {
                "setting:replace_key" -> toggle(replaceCommandKey, ::setReplaceCommandKey)
                "setting:animations" -> toggle(animations, ::setAnimations)
                "setting:close_key" -> toggle(closeOnOpenKey, ::setCloseOnOpenKey)
                "setting:grid" -> toggle(gridMode, ::setGridMode)
                "setting:side_preview" -> toggle(sidePreview, ::setSidePreview)
                "setting:macros" -> toggle(autoRunArgumentFreeMacros, ::setAutoRunArgumentFreeMacros)
                "setting:recommendations" -> toggle(recommendations, ::setRecommendations)
                "setting:chat_history" -> toggle(retainChatHistory) {
                    setRetainChatHistory(it)
                    if (!it) ChatHistory.clearRetained()
                }
                "setting:clipboard_history" -> toggle(retainClipboardHistory) {
                    setRetainClipboardHistory(it)
                    if (!it) SpotlightClipboard.history().clear()
                }
                "setting:palette_size" -> step(paletteSize, ::setPaletteSize)
                "setting:animation_speed" -> step(animationSpeed, ::setAnimationSpeed)
                else -> null
            }
        }
    }

    fun adjust(id: String, direction: Int): Boolean {
        if (direction != -1 && direction != 1) return false
        if (id != active) cancel()
        try {
            if (id != GAMMA && id != FOV && id != THEMES) return setting(id, direction) != null
            active = id
            when (id) {
                GAMMA -> checkNotNull(extended) { "Extended options unavailable" }
                    .previewGamma(checkNotNull(gamma), direction)
                FOV -> checkNotNull(extended) { "Extended options unavailable" }
                    .previewFov(checkNotNull(fov), direction)
                THEMES -> {
                    if (selectedTheme == null) {
                        // Prefer a named theme over its identical current snapshot.
                        themes = library().orderedThemes(currentLast = true).distinctBy { it.config }
                    }
                    val index = themes.indexOfFirst { it.config == SpotlightTheme.config }.coerceAtLeast(0)
                    val next = themes[(index + direction).mod(themes.size)]
                    SpotlightTheme.preview(next)
                    selectedTheme = next
                }
            }
        } catch (failure: Exception) {
            cancel()
            notifySpotlight("Cannot adjust option: ${failure.message}")
        }
        return true
    }

    fun confirm() {
        try {
            when (active) {
                GAMMA, FOV -> extended?.confirmPreview()
                THEMES -> {
                    val entry = checkNotNull(selectedTheme)
                    val source = library()
                    check(source.load(entry.id) == entry) { "Theme changed during preview" }
                    val report = SpotlightTheme.apply(entry.id, source)
                    check(report.warnings.isEmpty()) { report.warnings.joinToString("; ") }
                }
            }
        } catch (failure: Exception) {
            notifySpotlight("Cannot save option: ${failure.message}")
        } finally {
            cancel()
        }
    }

    fun cancel() {
        when (active) {
            GAMMA, FOV -> extended?.cancelPreview()
            THEMES -> SpotlightTheme.cancelPreview()
        }
        selectedTheme = null
        active = null
    }
}
