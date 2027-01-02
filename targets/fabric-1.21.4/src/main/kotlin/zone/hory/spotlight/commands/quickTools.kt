package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.QuickTools
import zone.hory.spotlight.platform.quickMarkerDirection
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.platform.notifySpotlight

internal fun registerQuickTools() {
    registerCommand("quick_clear", "Clear inspection", "Hide inspection details; keep the return marker.") {
        QuickTools.clear()
        notifySpotlight("Inspection cleared")
    }
    registerCommand("quick_marker_clear", "Clear return marker", "Remove the temporary return marker.") {
        QuickTools.clearMarker()
        notifySpotlight("Return marker cleared")
    }
    for ((id, title) in QuickTools.actions) {
        val description = when (id) {
            "inspect" -> "Show details for the targeted block or held item."
            "find_held" -> "Highlight remembered containers containing the held item."
            "find_dropped" -> "Highlight the nearest loaded match within 32 blocks."
            "copy_coords" -> "Copy the targeted block’s coordinates, or your position."
            "copy_block_id" -> "Copy the block ID under the crosshair."
            "return_marker" -> "Mark your position, or highlight the existing marker."
            "hotbar_tool" -> "Select a suitable hotbar tool without mining or moving items."
            else -> title
        }
        registerCommand("quick_$id", title, description, unavailable = ::worldUnavailable) {
            QuickTools.execute(id)
        }
    }
}

object QuickToolsCommandCheck {
    @JvmStatic fun main(args: Array<String>) {
        val actions = listOf("inspect", "find_held", "find_dropped", "copy_coords", "copy_block_id", "return_marker", "hotbar_tool")
        check(QuickTools.actions.keys.toList() == actions)
        registerQuickTools()
        val commands = zone.hory.spotlight.platform.Spotlight.commands
        check(commands.map { it.id } == listOf("spotlight:quick_clear", "spotlight:quick_marker_clear") +
            actions.map { "spotlight:quick_$it" })
        check(commands.all { it.input == zone.hory.spotlight.platform.CommandInput.NONE })
        check(commands.take(2).all { it.unavailable() == null })
        check(commands.none { it.title.contains("Ready") })
        check(commands.none { it.id == "spotlight:quick_screenshot" })
        check(quickMarkerDirection(0.0, 2.0, -10.0) == "N · ΔY 2")
        check(quickMarkerDirection(10.0, -2.0, 0.0) == "E · ΔY -2")
        check(quickMarkerDirection(0.0, 0.0, 10.0) == "S · ΔY 0")
        check(quickMarkerDirection(-10.0, 0.0, 0.0) == "W · ΔY 0")
        check(quickMarkerDirection(0.0, 0.0, 0.0) == "here · ΔY 0")
        println("QuickTools registration/context checks passed")
    }
}
