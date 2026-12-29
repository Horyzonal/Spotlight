package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.CommandContext
import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.SpotlightCommand

internal fun registerCommand(
    id: String,
    title: String,
    description: String = "",
    input: CommandInput = CommandInput.NONE,
    unavailable: () -> String? = { null },
    access: CommandAccess = CommandAccess(),
    action: (CommandContext) -> Unit,
) {
    if (zone.hory.spotlight.platform.FeatureCapabilities.supportsCommand("spotlight:$id"))
        Spotlight.register(SpotlightCommand("spotlight:$id", title, description, input, unavailable, access, action))
}
