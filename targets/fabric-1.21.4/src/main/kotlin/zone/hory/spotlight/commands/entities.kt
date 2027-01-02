package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.FindTargets
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerEntities() {
    registerCommand("find_entities", "Find entities", "Highlight up to 64 nearest loaded matches; stop through Tasks.", CommandInput.ENTITY, ::worldUnavailable) {
        FindTargets.entities(it.text)
    }
}
