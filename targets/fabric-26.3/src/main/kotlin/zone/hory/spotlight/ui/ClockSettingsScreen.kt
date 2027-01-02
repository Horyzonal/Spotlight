package zone.hory.spotlight.ui

import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.core.TimingTools
import zone.hory.spotlight.platform.ClockTools

class ClockSettingsScreen(parent: Screen?) : StorageScreen(parent, "Clock settings") {
    private val anchors = listOf("top_left", "top_right", "bottom_right", "bottom_left")
    private var selected = 0

    override fun build() {
        val settings = ClockTools.settings()
        control("Overlay visible: ${if (settings.visible) "ON" else "OFF"}") {
            ClockTools.configure { it.visible = !it.visible }
            refresh()
        }
        control("Anchor: ${settings.anchor}") {
            ClockTools.configure { it.anchor = anchors[(anchors.indexOf(it.anchor) + 1) % anchors.size] }
            refresh()
        }
        number("X offset", settings.x) { value -> ClockTools.configure { it.x = value } }
        number("Y offset", settings.y) { value -> ClockTools.configure { it.y = value } }
        number("Scale (%)", settings.scale, 50..200) { value -> ClockTools.configure { it.scale = value } }
        text("Stopwatch")
        for (action in listOf("pause", "resume", "reset", "restart", "cancel", "copy")) {
            control(action.replaceFirstChar { it.uppercase() }) {
                zone.hory.spotlight.platform.ClockTools.control(TimingTools.Mode.STOPWATCH, action)
                refresh()
            }
        }
        control("Back · Esc") { onClose() }
        setInitialFocus(children()[selected.coerceIn(0, children().lastIndex)])
        revealFocusedControl()
    }

    private fun control(label: String, action: () -> Unit) {
        val index = children().size
        row(label) { selected = index; action() }
    }

    private fun refresh() {
        notice = ""
        rebuild()
    }

    private fun number(label: String, value: Int, range: IntRange? = null, save: (Int) -> Unit) {
        control("$label: $value") {
            prompt(label, value.toString(), if (range == null) "Whole number" else "${range.first}..${range.last}") { input ->
                val parsed = requireNotNull(input.trim().toIntOrNull()) { "Enter a whole number within the Int range" }
                require(range == null || parsed in range) { "Enter ${range?.first}..${range?.last}" }
                save(parsed)
                notice = ""
            }
        }
    }
}
