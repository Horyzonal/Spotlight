package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.platform.CommandContext
import dev.spotlight.platform.CommandInput
import dev.spotlight.platform.Spotlight
import dev.spotlight.platform.SpotlightCommand

internal fun registerCommand(
    id: String,
    title: String,
    description: String = "",
    input: CommandInput = CommandInput.NONE,
    unavailable: () -> String? = { null },
    access: CommandAccess = CommandAccess(),
    action: (CommandContext) -> Unit,
) {
    if (dev.spotlight.platform.FeatureCapabilities.supportsCommand("spotlight:$id"))
        Spotlight.register(SpotlightCommand("spotlight:$id", title, description, input, unavailable, access, action))
}
