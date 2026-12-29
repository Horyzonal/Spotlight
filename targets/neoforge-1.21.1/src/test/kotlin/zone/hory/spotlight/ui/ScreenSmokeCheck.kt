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
            val narrator = net.minecraft.client.GameNarrator(client)
            net.minecraft.client.GameNarrator::class.java.getDeclaredField("narrator").apply { isAccessible = true }
                .set(narrator, com.mojang.text2speech.Narrator.EMPTY)
            net.minecraft.client.Minecraft::class.java.getDeclaredField("narrator").apply { isAccessible = true }.set(client, narrator)
            val glyph = object : com.mojang.blaze3d.font.GlyphInfo {
                override fun getAdvance() = 6f
                override fun bake(factory: java.util.function.Function<com.mojang.blaze3d.font.SheetGlyphInfo, net.minecraft.client.gui.font.glyphs.BakedGlyph>): net.minecraft.client.gui.font.glyphs.BakedGlyph = error("Unexpected rendering")
            }
            val source = object : net.minecraft.client.gui.font.FontSet(null, net.minecraft.resources.ResourceLocation.withDefaultNamespace("test")) {
                override fun getGlyphInfo(codepoint: Int, filterFishyGlyphs: Boolean) = glyph
            }
            val font = net.minecraft.client.gui.Font({ source }, false)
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
