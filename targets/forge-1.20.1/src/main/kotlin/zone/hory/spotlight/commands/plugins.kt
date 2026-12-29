package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.ServerPlugins
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerPlugins() {
    registerCommand("server_plugins", "Get server plugins", "Infer possible plugin namespaces from visible commands and at most one server completion request (3-second timeout); not a verified plugin list", unavailable = ::worldUnavailable) {
        ServerPlugins.query()
    }
}
