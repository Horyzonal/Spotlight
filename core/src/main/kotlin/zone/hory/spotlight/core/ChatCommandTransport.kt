package zone.hory.spotlight.core

/** Commands and ordinary chat have different protocol limits on newer Minecraft versions. */
internal fun checkedChatCommand(command: String, maximum: Int): String {
    require(command.length <= maximum) {
        "Encrypted /msg command exceeds this Minecraft version's command limit (${command.length}/$maximum characters)"
    }
    return command
}
