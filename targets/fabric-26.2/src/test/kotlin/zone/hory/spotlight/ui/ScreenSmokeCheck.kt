package zone.hory.spotlight.ui

import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.screens.TitleScreen

/** Real screen/widget initialization, no window, textures, or GPU rendering. */
object ScreenSmokeCheck {
    fun fixture(checks: () -> Unit) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        HeadlessInputClient().use {
            val client = net.minecraft.client.Minecraft.getInstance()
            net.minecraft.client.Minecraft::class.java.getDeclaredField("gameThread").apply { isAccessible = true }
                .set(client, Thread.currentThread())
            net.minecraft.client.Minecraft::class.java.getDeclaredField("textInputManager").apply { isAccessible = true }
                .set(client, HeadlessTextInput())
            val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = unsafeField.get(null) as sun.misc.Unsafe
            net.minecraft.client.Minecraft::class.java.getDeclaredField("gui").apply { isAccessible = true }
                .set(client, unsafe.allocateInstance(net.minecraft.client.gui.Gui::class.java))
            val narrator = net.minecraft.client.GameNarrator(client)
            net.minecraft.client.GameNarrator::class.java.getDeclaredField("narrator").apply { isAccessible = true }
                .set(narrator, com.mojang.text2speech.Narrator.EMPTY)
            net.minecraft.client.Minecraft::class.java.getDeclaredField("narrator").apply { isAccessible = true }.set(client, narrator)
            val glyph = object : net.minecraft.client.gui.font.glyphs.BakedGlyph {
                override fun info(): com.mojang.blaze3d.font.GlyphInfo = com.mojang.blaze3d.font.GlyphInfo.simple(6f)
                override fun createGlyph(x: Float, y: Float, color: Int, shadowColor: Int, style: net.minecraft.network.chat.Style, boldOffset: Float, shadowOffset: Float): net.minecraft.client.gui.font.TextRenderable.Styled = error("Unexpected rendering")
            }
            val source = object : net.minecraft.client.gui.GlyphSource {
                override fun getGlyph(codePoint: Int) = glyph
                override fun getRandomGlyph(random: net.minecraft.util.RandomSource, width: Int) = glyph
            }
            val font = net.minecraft.client.gui.Font(object : net.minecraft.client.gui.Font.Provider {
                override fun glyphs(description: net.minecraft.network.chat.FontDescription): net.minecraft.client.gui.GlyphSource = source
                override fun effect(): net.minecraft.client.gui.font.glyphs.EffectGlyph = error("Unexpected glyph access")
            })
            net.minecraft.client.Minecraft::class.java.getDeclaredField("font").apply { isAccessible = true }.set(client, font)
            checks()
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        fixture {
            // Parent identity only: native TitleScreen construction can start GPU panorama state.
            val access = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val title = (access.get(null) as sun.misc.Unsafe).allocateInstance(TitleScreen::class.java) as TitleScreen
            val screens = listOf(
                SpotlightSettingsScreen(title),
                CatalogScreen(title),
                CommandMenuScreen(SpotlightScreen(title), listOf(PaletteMenuAction("Smoke action") {})),
            )
            for (screen in screens) {
                for ((width, height) in listOf(320 to 240, 800 to 480, 320 to 240)) {
                    RenderCompat.init(screen, width, height)
                    check(screen.width == width && screen.height == height)
                    val widgets = screen.children().filterIsInstance<AbstractWidget>()
                    check(widgets.isNotEmpty()) { screen.javaClass.simpleName }
                    check(widgets.toSet().size == widgets.size)
                    check(widgets.all { it.width > 0 && it.height > 0 })
                    check(screen.focused == null || screen.focused in screen.children())
                }
            }
        }
        println("Screen smoke checks passed (native initialization; no GPU rendering)")
    }
}
