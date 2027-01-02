package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.ServerPlugins
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerPlugins() {
    registerCommand("server_plugins", "Get server plugins", "Estimate plugin names from server commands and a completion request; results are unverified.", unavailable = ::worldUnavailable) {
        ServerPlugins.query()
    }
}
