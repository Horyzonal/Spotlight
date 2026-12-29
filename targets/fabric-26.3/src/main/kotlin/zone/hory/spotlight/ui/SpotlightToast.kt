package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component

internal fun notificationAge(createdMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val seconds = ((nowMs - createdMs).coerceAtLeast(0) / 1000)
    return "[$seconds ${if (seconds == 1L) "second" else "seconds"} ago]"
}

internal data class SpotlightToast(
    val title: String,
    val message: String,
    val createdMs: Long = System.currentTimeMillis(),
    val durationMs: Long = 4000L,
) {
    val age get() = System.currentTimeMillis() - createdMs
    val remaining get() = (1f - age.toFloat() / durationMs).coerceIn(0f, 1f)
    val expired get() = age >= durationMs
    val entranceT get() = (age * animationSpeed / 250f).coerceIn(0f, 1f)
    val exitT get() = (1f - (durationMs - age) * animationSpeed / 300f).coerceIn(0f, 1f)
    val alpha get() = if (!animationsEnabled) 1f else Anim.easeOutCubic(entranceT) * (1f - Anim.easeInCubic(exitT))
    val slideX get() = if (!animationsEnabled) 0f else Anim.lerp(20f, 0f, Anim.easeOutBack(entranceT)) + Anim.lerp(0f, 20f, Anim.easeInCubic(exitT))
}

internal object ToastManager {
    private val toasts = mutableListOf<SpotlightToast>()
    private val history = ArrayDeque<SpotlightToast>()
    private const val MAX_HISTORY = 200
    fun history(): List<SpotlightToast> = history.reversed().toList()
    private const val MAX_VISIBLE = 4
    private const val WIDTH = 200
    private const val HEIGHT = 36
    private const val GAP = 4
    private const val MARGIN = 8
    var shown = 0L; private set

    fun show(title: String, message: String) {
        shown++
        toasts.removeAll { it.expired }
        val toast = SpotlightToast(title, message)
        toasts.add(toast)
        history.addLast(toast)
        if (history.size > MAX_HISTORY) history.removeFirst()
        while (toasts.size > MAX_VISIBLE) toasts.removeAt(0)
    }

    fun render(g: GuiGraphicsExtractor, font: Font, screenWidth: Int, screenHeight: Int) {
        toasts.removeAll { it.expired }
        val x = screenWidth - WIDTH - MARGIN
        var y = MARGIN
        for (toast in toasts) {
            val lines = font.split(Component.literal(toast.message), WIDTH - 10)
            val height = maxOf(HEIGHT, 18 + lines.size * font.lineHeight + 4)
            val top = y
            y += height + GAP
            val dx = toast.slideX.toInt()
            val a = toast.alpha
            if (a <= 0f) continue
            fun fade(c: Int) = Anim.lerpColor(c and 0x00FFFFFF, c, a)
            val bg = fade(SpotlightTheme.color(0xF0101722))
            val border = fade(SpotlightTheme.color(0xFF415877))
            val accent = fade(SpotlightTheme.color(0xFF81B8FF))
            val titleColor = fade(SpotlightTheme.color(0xFFF2F5FC))
            val msgColor = fade(SpotlightTheme.color(0xFF9DADC3))
            g.fill(x + dx, top, x + dx + WIDTH, top + height, bg)
            g.outline(x + dx, top, WIDTH, height, border)
            g.fill(x + dx, top, x + dx + 2, top + height, accent)
            val progress = toast.remaining
            g.fill(x + dx + 2, top + height - 2, x + dx + 2 + ((WIDTH - 4) * progress).toInt(), top + height, accent)
            g.enableScissor(x + dx + 6, top, x + dx + WIDTH - 4, top + height)
            val age = notificationAge(toast.createdMs)
            val ageWidth = font.width(age)
            g.themeText(font, Component.literal(age), x + dx + WIDTH - 5 - ageWidth, top + 4, msgColor)
            g.themeText(font, catalogClip(font, toast.title, (WIDTH - ageWidth - 16).coerceAtLeast(0)), x + dx + 6, top + 4, titleColor)
            lines.forEachIndexed { i, line -> g.themeText(font, line, x + dx + 6, top + 18 + i * font.lineHeight, msgColor) }
            g.disableScissor()
        }
    }
}
