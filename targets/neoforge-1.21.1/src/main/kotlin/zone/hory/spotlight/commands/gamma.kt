package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.ExtendedOptions

internal fun registerGamma() {
    registerCommand("gamma", "Gamma", "Decimal -2147483648–2147483647; no vanilla limits", CommandInput.NUMBER) { context ->
        ExtendedOptions.setGamma(context.text)
    }
}
