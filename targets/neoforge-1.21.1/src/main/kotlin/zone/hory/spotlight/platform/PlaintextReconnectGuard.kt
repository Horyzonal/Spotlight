package zone.hory.spotlight.platform

import java.util.UUID

internal class PlaintextReconnectGuard {
    private var disconnected = false
    private val confirmed = mutableSetOf<UUID>()

    fun disconnect() {
        disconnected = true
        confirmed.clear()
    }

    fun requiresConfirmation(player: UUID): Boolean = disconnected && player !in confirmed

    fun confirm(player: UUID) {
        if (disconnected && confirmed.size < 200) confirmed.add(player)
    }
}
