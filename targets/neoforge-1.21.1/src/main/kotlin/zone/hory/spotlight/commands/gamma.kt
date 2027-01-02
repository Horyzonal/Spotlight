package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.ExtendedOptions

internal fun registerGamma() {
    registerCommand("gamma", "Gamma", "Set brightness beyond vanilla limits.", CommandInput.NUMBER) { context ->
        ExtendedOptions.setGamma(context.text)
    }
}
