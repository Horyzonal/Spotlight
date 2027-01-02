package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.ExtendedOptions

internal fun registerFov() {

    registerCommand("fov", "Change FOV", "Set field of view beyond vanilla limits.", CommandInput.NUMBER) { context ->
        ExtendedOptions.setFov(context.text)
    }
}
