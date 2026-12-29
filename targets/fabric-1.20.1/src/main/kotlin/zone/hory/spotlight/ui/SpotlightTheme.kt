package zone.hory.spotlight.ui

import zone.hory.spotlight.core.Theme
import zone.hory.spotlight.core.ThemeConfig
import zone.hory.spotlight.core.ThemeEntry
import zone.hory.spotlight.core.ThemeLibrary
import zone.hory.spotlight.core.ThemeReport
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.resources.ResourceLocation
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence
import org.slf4j.LoggerFactory


internal fun ThemeLibrary.orderedThemes(currentLast: Boolean = false) = list().sortedBy {
    when {
        it.id == "default" -> 0
        it.id == "current" -> if (currentLast) 4 else 1
        it.builtin -> 2
        else -> 3
    }
}

object SpotlightTheme {
    private val logger = LoggerFactory.getLogger("spotlight-theme")
    @Volatile internal var config: ThemeConfig = Theme.defaults
        private set
    private var original: ThemeConfig? = null
    @Volatile private var fontId: ResourceLocation? = null
    @Volatile private var shadow: Boolean = Theme.defaults.textShadow()

    private val themeLibrary by lazy { ThemeLibrary(FabricLoader.getInstance().configDir) }

    fun library(): ThemeLibrary = themeLibrary

    private fun display(theme: ThemeConfig) {
        config = theme
        shadow = theme.textShadow()
        fontId = theme.font?.let(ResourceLocation::tryParse)
    }

    @Synchronized
    internal fun preview(entry: ThemeEntry) {
        if (original == null) original = config
        display(entry.config)
    }

    @Synchronized
    internal fun cancelPreview() {
        original?.let(::display)
        original = null
    }

    fun apply(id: String): ThemeReport = apply(id, library())

    @Synchronized
    internal fun apply(id: String, library: ThemeLibrary): ThemeReport {
        val report = library.apply(id)
        if (report.warnings.isNotEmpty()) {
            cancelPreview()
            return report.copy(config = config)
        }
        original = null
        display(report.config)
        return report
    }

    fun isDefault(): Boolean = zone.hory.spotlight.platform.SafeMode.active || config == Theme.defaults

    @Volatile private var entranceAlpha = 1f

    internal fun setEntranceAlpha(alpha: Float) { entranceAlpha = alpha }

    fun color(defaultArgb: Long): Int {
        val argb = if (zone.hory.spotlight.platform.SafeMode.active) defaultArgb.toInt() else config.color(defaultArgb)
        val a = entranceAlpha
        return if (a >= 1f) argb else Anim.lerpColor(argb and 0x00FFFFFF, argb, a)
    }

    fun textShadow(): Boolean = if (zone.hory.spotlight.platform.SafeMode.active) Theme.defaults.textShadow() else shadow

    fun metric(name: String, default: Int, min: Int = 1, max: Int = 4096): Int =
        if (zone.hory.spotlight.platform.SafeMode.active) default.coerceIn(min, max) else config.metric(name, default, min, max)


    fun font(): ResourceLocation? = if (zone.hory.spotlight.platform.SafeMode.active) null else fontId

    fun open(): ThemeReport = reload()

    @Synchronized
    fun reload(): ThemeReport {
        if (zone.hory.spotlight.platform.SafeMode.active) return ThemeReport(Theme.defaults)
        // SpotlightScreen.init also runs when a preview changes layout.
        if (original != null) return ThemeReport(config)
        val report = try {
            Theme.load(FabricLoader.getInstance().configDir.resolve("spotlight-theme.properties"))
        } catch (failure: Exception) {
            ThemeReport(Theme.defaults, listOf("Cannot resolve theme config: ${failure.message ?: failure.javaClass.simpleName}"))
        }
        display(report.config)
        report.warnings.forEach { logger.warn("Spotlight theme: {}", it) }
        return report
    }
}

internal fun catalogFont(font: Font): Font = object : Font({ error("Font operations must delegate to native font") }, false) {
    override fun width(text: String) = font.width(text)
    override fun width(text: net.minecraft.network.chat.FormattedText) = font.width(text)
    override fun width(text: FormattedCharSequence) = font.width(text)
    override fun plainSubstrByWidth(text: String, width: Int, reverse: Boolean) = font.plainSubstrByWidth(text, width, reverse)
    override fun plainSubstrByWidth(text: String, width: Int) = font.plainSubstrByWidth(text, width)
    override fun substrByWidth(text: net.minecraft.network.chat.FormattedText, width: Int) = font.substrByWidth(text, width)
    override fun wordWrapHeight(text: String, width: Int) = font.wordWrapHeight(text, width)
    override fun wordWrapHeight(text: net.minecraft.network.chat.FormattedText, width: Int) = font.wordWrapHeight(text, width)
    override fun split(text: net.minecraft.network.chat.FormattedText, width: Int) = font.split(text, width)
    override fun getSplitter() = font.splitter
    override fun isBidirectional() = font.isBidirectional
    override fun bidirectionalShaping(text: String) = font.bidirectionalShaping(text)
    override fun drawInBatch8xOutline(text: FormattedCharSequence, x: Float, y: Float, color: Int, outline: Int,
        matrix: org.joml.Matrix4f, buffers: net.minecraft.client.renderer.MultiBufferSource, light: Int) =
        font.drawInBatch8xOutline(text, x, y, color, outline, matrix, buffers, light)
    override fun drawInBatch(text: String, x: Float, y: Float, color: Int, shadow: Boolean,
        matrix: org.joml.Matrix4f, buffers: net.minecraft.client.renderer.MultiBufferSource,
        mode: Font.DisplayMode, background: Int, light: Int): Int =
        font.drawInBatch(text, x, y, color, shadow && SpotlightTheme.textShadow(), matrix, buffers, mode, background, light)

    override fun drawInBatch(text: String, x: Float, y: Float, color: Int, shadow: Boolean,
        matrix: org.joml.Matrix4f, buffers: net.minecraft.client.renderer.MultiBufferSource,
        mode: Font.DisplayMode, background: Int, light: Int, bidi: Boolean): Int =
        font.drawInBatch(text, x, y, color, shadow && SpotlightTheme.textShadow(), matrix, buffers, mode, background, light, bidi)

    override fun drawInBatch(text: Component, x: Float, y: Float, color: Int, shadow: Boolean,
        matrix: org.joml.Matrix4f, buffers: net.minecraft.client.renderer.MultiBufferSource,
        mode: Font.DisplayMode, background: Int, light: Int): Int =
        font.drawInBatch(text, x, y, color, shadow && SpotlightTheme.textShadow(), matrix, buffers, mode, background, light)

    override fun drawInBatch(text: FormattedCharSequence, x: Float, y: Float, color: Int, shadow: Boolean,
        matrix: org.joml.Matrix4f, buffers: net.minecraft.client.renderer.MultiBufferSource,
        mode: Font.DisplayMode, background: Int, light: Int): Int =
        font.drawInBatch(text, x, y, color, shadow && SpotlightTheme.textShadow(), matrix, buffers, mode, background, light)
}

internal fun GuiGraphics.themeText(font: Font, text: String, x: Int, y: Int, color: Int) =
    drawString(font, text, x, y, color, SpotlightTheme.textShadow())

internal fun GuiGraphics.themeText(font: Font, text: Component, x: Int, y: Int, color: Int) =
    drawString(font, text, x, y, color, SpotlightTheme.textShadow())

internal fun GuiGraphics.themeText(font: Font, text: FormattedCharSequence, x: Int, y: Int, color: Int) =
    drawString(font, text, x, y, color, SpotlightTheme.textShadow())

internal fun GuiGraphics.themeCenteredText(font: Font, text: Component, x: Int, y: Int, color: Int) =
    themeText(font, text, x - font.width(text) / 2, y, color)

internal fun GuiGraphics.themeCenteredText(font: Font, text: FormattedCharSequence, x: Int, y: Int, color: Int) =
    themeText(font, text, x - font.width(text) / 2, y, color)
