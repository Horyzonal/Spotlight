package zone.hory.spotlight.ui

import zone.hory.spotlight.platform.SpotlightClipboard
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.Component

internal class TargetBlockScreen(
    parent: Screen?,
    private val id: String,
    private val x: Int,
    private val y: Int,
    private val z: Int,
    private val distance: String,
    private val properties: String,
    private val biome: String,
    private val light: Int,
) : StorageScreen(parent, "Targeted block · inspector") {
    override fun build() {
        text("Targeted block · $id")
        text("Position: $x, $y, $z · Distance: $distance blocks")
        text("Light: $light · Biome: $biome")
        text("State properties: $properties")
        row("Copy block ID", "Copy coordinates", "Copy state") { index ->
            val value = when (index) { 0 -> id; 1 -> "$x $y $z"; else -> "$id[${properties.takeUnless { it == "none" }.orEmpty()}]" }
            SpotlightClipboard.copy(value)
            notice = "Copied $value"
        }
        val clickable = Component.literal("[Copy block state]")
            .withStyle(Style.EMPTY.withColor(0x55AAFF).withUnderlined(true)
                .withClickEvent(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, "$id[${properties.takeUnless { it == "none" }.orEmpty()}]"))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Copy registry ID and state properties"))))
        addRenderableWidget(net.minecraft.client.gui.components.StringWidget(left, cursorY, 360, 14, clickable, font))
        cursorY += 16

        row("Refresh", "Close") { index ->
            if (index == 0) zone.hory.spotlight.platform.Spotlight.openCommand("spotlight:targeted_block") else onClose()
        }
        text("Data reflects target captured when inspector opened")
    }
}
