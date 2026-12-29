package zone.hory.spotlight.platform

import com.mojang.authlib.GameProfile
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.network.chat.ChatType
import net.minecraft.network.chat.Component
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.UUID

internal data class ChatMessage(
    val profile: GameProfile?,
    val sender: Component?,
    val text: Component,
    val encrypted: Boolean = false,
    val timestamp: Long = System.currentTimeMillis(),
)

internal class ChatLog {
    private val entries = mutableListOf<ChatMessage>()
    fun add(message: ChatMessage) {
        entries += message
        if (entries.size > 200) entries.subList(0, entries.size - 200).clear()
    }
    fun messages(): List<ChatMessage> = entries.toList()
    fun clear() = entries.clear()
    fun replace(messages: List<ChatMessage>) { entries.clear(); entries.addAll(messages.takeLast(200)) }
}

internal data class DirectChat(
    val id: UUID,
    var name: String,
    val log: ChatLog = ChatLog(),
    var connection: ClientPacketListener? = null,
    var server: String = "",
    var lastActive: Long = 0,
)

internal object ChatHistory {
    private val public = ChatLog()
    private val direct = linkedMapOf<UUID, DirectChat>()
    private val encryption = mutableMapOf<UUID, ChatMode>()
    private val plaintextReconnectGuard = PlaintextReconnectGuard()
    private data class SavedChat(val publicMessages: List<ChatMessage>, val conversations: List<Triple<UUID, String, List<ChatMessage>>>)
    private val retained = linkedMapOf<String, SavedChat>()
    private var scope: String? = null

    private fun serverScope(): String? {
        val client = Minecraft.getInstance()
        val account = client.gameProfile.id()
        val server = client.currentServer?.ip?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        return "$account@$server"
    }

    fun clearRetained() { retained.clear() }

    private fun saveRetained() {
        val key = scope ?: return
        retained.remove(key)
        retained[key] = SavedChat(public.messages(), direct.values.toList().takeLast(200).map { Triple(it.id, it.name, it.log.messages()) })
        while (retained.size > 10) retained.remove(retained.keys.first())
    }
    private var lastOpen: UUID? = null
    var revision = 0
        private set

    fun initialize() {
        ClientReceiveMessageEvents.CHAT.register { message, signedMessage, profile, type, _ ->
            if (EncryptedChat.isSpotlightPacket(message.string) ||
                signedMessage?.signedContent()?.let(EncryptedChat::isSpotlightPacket) == true) {
                if (type.chatType().`is`(ChatType.MSG_COMMAND_OUTGOING)) return@register
                val sender = profile
                val decrypted = sender?.let { EncryptedChat.receiveVerifiedSpotlight(message.string, signedMessage, it.id()) }
                if (sender != null && decrypted != null) {
                    addDirect(sender.id(), sender.name(), ChatMessage(sender, Component.literal(sender.name()),
                        Component.literal(decrypted), encrypted = true))
                } else add(public, ChatMessage(null, null, Component.literal("Rejected unverified, invalid, or replayed Spotlight encrypted message")))
                return@register
            }
            val entry = ChatMessage(profile, type.name(), message)
            when {
                type.chatType().`is`(ChatType.MSG_COMMAND_INCOMING) -> {
                    val sender = profile ?: return@register
                    if (EncryptedChat.startsWithPacket(message.string)) {
                        val decrypted = EncryptedChat.receive(message.string, sender.id())
                        addDirect(sender.id(), sender.name(), if (decrypted == null) ChatMessage(null, null,
                            Component.literal("Unable to decrypt or unsupported C2C packet"))
                        else ChatMessage(sender, type.name(), Component.literal(if (message.string.startsWith(EncryptedChat.TEST_PACKET_HEADER)) "[TEST / plaintext] $decrypted" else decrypted), encrypted = !message.string.startsWith(EncryptedChat.TEST_PACKET_HEADER)))
                    } else addDirect(sender.id(), sender.name(), entry)
                }
                type.chatType().`is`(ChatType.MSG_COMMAND_OUTGOING) -> {
                    if (EncryptedChat.startsWithPacket(message.string)) return@register
                    val target = type.targetName().map(Component::getString).orElse(null) ?: return@register
                    val info = Minecraft.getInstance().connection?.onlinePlayers
                        ?.firstOrNull { it.profile.name.equals(target, ignoreCase = true) } ?: return@register
                    addDirect(info.profile.id(), info.profile.name, entry)
                }
                profile != null && EncryptedChat.startsWithPacket(message.string) -> {
                    val decrypted = EncryptedChat.receive(message.string, profile.id())
                    addDirect(profile.id(), profile.name(), if (decrypted == null) ChatMessage(null, null,
                        Component.literal("Unable to decrypt or unsupported C2C packet"))
                    else ChatMessage(profile, type.name(), Component.literal(if (message.string.startsWith(EncryptedChat.TEST_PACKET_HEADER)) "[TEST / plaintext] $decrypted" else decrypted), encrypted = !message.string.startsWith(EncryptedChat.TEST_PACKET_HEADER)))
                }
                else -> add(public, entry)
            }
        }
        ClientReceiveMessageEvents.GAME.register { message, overlay ->
            if (overlay) return@register
            // System lines are relay-controlled: never DMs, never trusted 🔒 entries.
            // Name-match attribution below is a display-only heuristic for team-decorated player chat.
            val plain = stripChatFormatting(message.string)
            if (EncryptedChat.isSpotlightPacket(plain)) {
                add(public, ChatMessage(null, null, Component.literal("Rejected unsigned Spotlight encrypted message")))
                return@register
            }
            if (EncryptedChat.startsWithPacket(plain)) {
                val decrypted = EncryptedChat.receive(plain, null)
                add(public, if (decrypted != null) ChatMessage(null, null, Component.literal("[Unverified system relay] $decrypted"))
                    else ChatMessage(null, null, message))
                return@register
            }
            val colon = plain.indexOf(':')
            if (colon > 0) {
                val info = matchOnlinePlayer(plain.substring(0, colon))
                if (info != null) {
                    add(public, ChatMessage(info.profile, Component.literal(info.profile.name), message))
                    return@register
                }
            }
            add(public, ChatMessage(null, null, message))
        }
        ClientPlayConnectionEvents.JOIN.register { _, _, _ ->
            scope = serverScope()
            if (Spotlight.spotlightSettings?.retainChatHistory == true) {
                retained[scope]?.let { saved ->
                    public.replace(saved.publicMessages)
                    saved.conversations.forEach { (id, name, messages) ->
                        direct[id] = DirectChat(id, name).also { it.log.replace(messages) }
                    }
                    revision++
                }
            } else clearRetained()
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            if (Spotlight.spotlightSettings?.retainChatHistory == true) saveRetained() else clearRetained()
            scope = null
            plaintextReconnectGuard.disconnect()
            EncryptedChat.clearSpotlightSession()
            public.clear()
            direct.clear()
            encryption.clear()
            lastOpen = null
            revision++
        }
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            clearRetained()
            scope = null
            EncryptedChat.clearSpotlightSession()
            public.clear()
            direct.clear()
            encryption.clear()
            revision++
        }
    }

    private var namePatternKey: List<String> = emptyList()
    private var namePattern: Regex? = null

    private fun matchOnlinePlayer(head: String): net.minecraft.client.multiplayer.PlayerInfo? {
        val players = Minecraft.getInstance()?.connection?.onlinePlayers ?: return null
        val names = players.map { it.profile.name }
        if (names != namePatternKey) {
            namePatternKey = names
            namePattern = chatNamePattern(names)
        }
        val matched = namePattern?.find(head)?.value ?: return null
        return players.firstOrNull { it.profile.name.equals(matched, ignoreCase = true) }
    }

    private fun add(log: ChatLog, message: ChatMessage) {
        log.add(message)
        revision++
    }

    private fun addDirect(id: UUID, name: String, message: ChatMessage) {
        val chat = direct.getOrPut(id) { DirectChat(id, name) }
        chat.name = name
        startSession(chat)
        add(chat.log, message)
    }

    private fun startSession(chat: DirectChat) {
        val client = Minecraft.getInstance()
        val connection = requireNotNull(client.connection) { "Join a world first" }
        if (chat.connection !== connection) {
            if (chat.lastActive > 0) chat.log.add(ChatMessage(null, null, Component.literal(
                "Previous session: ${chat.server} · ${formatChatSessionTime(chat.lastActive)}")))
            chat.connection = connection
            chat.server = client.currentServer?.name?.takeIf { it.isNotBlank() }
                ?: if (client.isLocalServer) "Singleplayer" else "Unknown server"
        }
        chat.lastActive = System.currentTimeMillis()
    }

    fun addOutgoing(player: UUID, text: String, encrypted: Boolean = false) {
        val profile = requireNotNull(Minecraft.getInstance().player) { "Join a world first" }.gameProfile
        val name = direct[player]?.name ?: requireNotNull(Minecraft.getInstance().connection).onlinePlayers
            .firstOrNull { it.profile.id == player }?.profile?.name ?: return
        addDirect(player, name, ChatMessage(profile, Component.literal(profile.name), Component.literal(text), encrypted))
    }

    fun open(player: String): UUID {
        val info = requireNotNull(Minecraft.getInstance().connection) { "Join a world first" }.onlinePlayers
            .firstOrNull { it.profile.name.equals(player, ignoreCase = true) } ?: error("Player is no longer online")
        val chat = direct.getOrPut(info.profile.id) { DirectChat(info.profile.id, info.profile.name) }
        chat.name = info.profile.name
        startSession(chat)
        revision++
        return chat.id
    }

    fun lastChat(): UUID? = lastOpen
    fun rememberChat(id: UUID?) { lastOpen = id }
    fun conversation(id: UUID): DirectChat? = direct[id]
    fun conversations(): List<DirectChat> = direct.values.toList()
    fun messages(player: UUID?): List<ChatMessage> =
        if (player == null) public.messages() else direct[player]?.log?.messages().orEmpty()

    fun requiresPlaintextConfirmation(player: UUID): Boolean = plaintextReconnectGuard.requiresConfirmation(player)
    fun confirmPlaintext(player: UUID) = plaintextReconnectGuard.confirm(player)

    fun isEncrypted(player: UUID): Boolean = player in encryption
    fun encryptionMode(player: UUID): ChatMode? = encryption[player]
    fun cycleEncryption(player: UUID): ChatMode? {
        val next = when (encryption[player]) {
            null -> ChatMode.CC
            ChatMode.CC -> ChatMode.SPOTLIGHT
            ChatMode.SPOTLIGHT -> null
        }
        if (next == null) encryption.remove(player) else encryption[player] = next
        return next
    }
}

internal fun chatPlayerKey(name: String): String = name.trim().lowercase(Locale.ROOT)

private val CHAT_FORMATTING_CODE = Regex("§[0-9A-FK-ORa-fk-or]")
internal fun stripChatFormatting(text: String): String = CHAT_FORMATTING_CODE.replace(text, "")

internal fun chatNamePattern(names: Collection<String>): Regex? {
    val sorted = names.filter { it.isNotEmpty() }.sortedByDescending { it.length }
    if (sorted.isEmpty()) return null
    return Regex("(?<![A-Za-z0-9_])(" + sorted.joinToString("|") { Regex.escape(it) } + ")\\s*$", RegexOption.IGNORE_CASE)
}

internal fun matchChatPlayer(head: String, names: Collection<String>): String? = chatNamePattern(names)?.find(head)?.value
internal fun chatTimestampNeeded(previous: Long?, current: Long): Boolean =
    previous == null || current - previous >= 300_000

internal fun formatChatTime(timestamp: Long, now: Instant = Instant.now()): String {
    val time = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())
    val current = now.atZone(ZoneId.systemDefault())
    val pattern = when {
        time.toLocalDate() == current.toLocalDate() -> "HH:mm"
        !time.toLocalDate().isBefore(current.toLocalDate().minusDays(6)) -> "EEE HH:mm"
        time.year == current.year -> "MMM d, HH:mm"
        else -> "MMM d, yyyy, HH:mm"
    }
    return DateTimeFormatter.ofPattern(pattern).format(time)
}

internal fun formatChatSessionTime(timestamp: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()))
