package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.FindTargets
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerEntities() {
    registerCommand("find_entities", "Find entities", "Keep searching loaded entities across render distance; highlights nearest 64; stop in Tasks", CommandInput.ENTITY, ::worldUnavailable) {
        FindTargets.entities(it.text)
    }
}
