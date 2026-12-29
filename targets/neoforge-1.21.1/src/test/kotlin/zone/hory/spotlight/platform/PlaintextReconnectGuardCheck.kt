package zone.hory.spotlight.platform

import java.util.UUID

fun main() {
    val guard = PlaintextReconnectGuard()
    val first = UUID.randomUUID()
    val second = UUID.randomUUID()
    check(!guard.requiresConfirmation(first))
    guard.confirm(first)
    guard.disconnect()
    check(guard.requiresConfirmation(first))
    check(guard.requiresConfirmation(second))
    guard.confirm(first)
    check(!guard.requiresConfirmation(first))
    check(guard.requiresConfirmation(second))
    guard.disconnect()
    check(guard.requiresConfirmation(first))
}
