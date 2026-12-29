package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerLocationSync() {
    registerCommand("sync_locations", "Sync map locations", "Conflict-safe registered map adapters", unavailable = ::worldUnavailable) {
        Spotlight.syncLocations()
    }
}
