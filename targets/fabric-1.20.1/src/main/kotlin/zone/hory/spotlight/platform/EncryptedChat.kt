// ClientCommands C2C protocol implementation, adapted for Spotlight.
// Original copyright (c) 2021 Earthcomputer; LGPL-3.0-or-later.
// Source: https://github.com/Earthcomputer/clientcommands/tree/fabric/src/main/java/net/earthcomputer/clientcommands/c2c
package zone.hory.spotlight.platform

import zone.hory.spotlight.core.requirePlayerName
import net.minecraft.SharedConstants
import net.minecraft.network.chat.PlayerChatMessage
import net.minecraft.util.SignatureValidator
import net.minecraft.world.entity.player.ProfilePublicKey
import java.security.MessageDigest
import java.time.Instant
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.AccountProfileKeyPairManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec

import java.util.UUID
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

enum class ChatMode { CC, SPOTLIGHT }

internal class VerifiedSpotlightMessages(private val capacity: Int = 2048) {
    private val accepted = linkedSetOf<String>()

    fun clear() = accepted.clear()

    fun receive(
        displayed: String, signed: PlayerChatMessage?, sender: UUID, session: UUID,
        validator: SignatureValidator, decrypt: (String) -> String?, now: Instant = Instant.now(),
    ): String? {
        val message = signed ?: return null
        if (!EncryptedChat.isSpotlightPacket(displayed) || message.signedContent() != displayed ||
            !message.hasSignatureFrom(sender) || message.link().sessionId() != session ||
            message.hasExpiredClient(now) || message.timeStamp().isAfter(now.plusSeconds(30)) || !message.verify(validator)) return null
        val signature = java.util.Base64.getEncoder().encodeToString(message.signature()!!.bytes())
        val digest = java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(displayed.toByteArray(Charsets.UTF_8)))
        val identity = "signature:$sender:$session:$signature"
        val packet = "packet:$sender:$digest"
        if (identity in accepted || packet in accepted) return null
        val plaintext = decrypt(message.signedContent()) ?: return null
        accepted += identity
        accepted += packet
        while (accepted.size > capacity * 2) accepted.remove(accepted.first())
        return plaintext
    }
}

internal object EncryptedChat {
    private const val PACKET_HEADER = "CCΕNC:"
    private const val SPOTLIGHT_HEADER = "SPTENC:"
    internal const val TEST_PACKET_HEADER = PACKET_HEADER + "TEST:"
    private const val MAX_DECOMPRESSED = 65536
    private val selfKeys by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
    private val devEnvironment get() = runCatching { FabricLoader.getInstance().isDevelopmentEnvironment }.getOrDefault(false)
    private val testingAllowed get() = devEnvironment && System.getProperty("spotlight.visualPing") != null

    fun isSpotlightPacket(text: String): Boolean = text.startsWith(SPOTLIGHT_HEADER)

    private val spotlightMessages = VerifiedSpotlightMessages()

    fun clearSpotlightSession() = spotlightMessages.clear()

    fun receiveVerifiedSpotlight(text: String, signed: PlayerChatMessage?, sender: UUID): String? = runCatching {
        val client = Minecraft.getInstance()
        val session = client.connection?.getPlayerInfo(sender)?.chatSession ?: return null
        val certificate = session.profilePublicKey().data()
        require(!certificate.hasExpired())
        val certified = ProfilePublicKey.createValidated(requireNotNull(client.profileKeySignatureValidator), sender, certificate, java.time.Duration.ZERO)
        spotlightMessages.receive(text, signed, sender, session.sessionId(), certified.createSignatureValidator(), decrypt = { packet ->
            val recipient = client.player?.uuid ?: return@receive null
            val privateKey = ownKeys()?.privateKey() ?: selfKeys.private
            runCatching {
                unpackMessage(decryptSpotlight(decodeSpotlightBytes(packet.removePrefix(SPOTLIGHT_HEADER)), privateKey, sender, recipient))
            }.getOrNull()
        })
    }.getOrNull()

    fun startsWithPacket(text: String): Boolean = text.startsWith(PACKET_HEADER) || text.startsWith(SPOTLIGHT_HEADER)

    fun unavailable(player: UUID): String? {
        val client = Minecraft.getInstance()
        if (client.player?.uuid == player) return null
        val info = client.connection?.onlinePlayers?.firstOrNull { it.profile.id == player }
            ?: return "Recipient is offline"
        if (testingAllowed) return null
        return if (info.chatSession?.profilePublicKey()?.data()?.key() == null)
            "Recipient has no Minecraft chat public key" else null
    }

    fun send(player: String, text: String, mode: ChatMode) {
        val client = Minecraft.getInstance()
        val connection = requireNotNull(client.connection) { "Join a world first" }
        val recipient = connection.onlinePlayers.firstOrNull { it.profile.name.equals(player, ignoreCase = true) }
            ?: error("Player is no longer online")
        val name = requirePlayerName(recipient.profile.name)
        val selfChat = recipient.profile.id == client.player?.uuid
        val testing = testingAllowed
        val header = when {
            testing -> TEST_PACKET_HEADER
            mode == ChatMode.SPOTLIGHT -> SPOTLIGHT_HEADER
            else -> PACKET_HEADER
        }
        val encoded = if (testing) Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8)) else {
            val publicKey = recipient.chatSession?.profilePublicKey()?.data()?.key()
                ?: (if (selfChat) ownKeys()?.publicKey()?.data()?.key() ?: selfKeys.public else null)
                ?: error("Recipient has no Minecraft chat public key")
            val payload = packMessage(text)
            if (mode == ChatMode.SPOTLIGHT) {
                val senderId = requireNotNull(client.player) { "Join a world first" }.uuid
                encodeSpotlightBytes(encryptSpotlight(payload, publicKey, senderId, recipient.profile.id))
            } else encodeBytes(encryptPayload(payload, publicKey))
        }
        val command = "msg $name $header$encoded"
        require(command.length < SharedConstants.MAX_CHAT_LENGTH) {
            "Encrypted message is too long for Minecraft chat (${command.length}/${SharedConstants.MAX_CHAT_LENGTH - 1} characters)"
        }
        connection.sendCommand(command)
        ChatHistory.addOutgoing(recipient.profile.id, if (testing) "[TEST / plaintext] $text" else text, encrypted = !testing)
    }

    fun receive(text: String, sender: UUID? = null): String? {
        if (devEnvironment && text.startsWith(TEST_PACKET_HEADER))
            return runCatching {
                val bytes = Base64.getDecoder().decode(text.removePrefix(TEST_PACKET_HEADER))
                require(bytes.size <= 32767)
                String(bytes, Charsets.UTF_8)
            }.getOrNull()
        if (isSpotlightPacket(text)) return null // Spotlight requires the signed-message path.
        if (!text.startsWith(PACKET_HEADER)) return null
        val packet = text.removePrefix(PACKET_HEADER)
        val privateKey = ownKeys()?.privateKey() ?: selfKeys.private
        return runCatching { unpackMessage(decryptPayload(decodeBytes(packet), privateKey)) }.getOrNull()
    }

    private fun ownKeys() = (Minecraft.getInstance()?.profileKeyPairManager as? AccountProfileKeyPairManager)
        ?.prepareKeyPair()?.join()?.orElse(null)

    internal fun packMessage(message: String): ByteArray {
        val text = message.toByteArray(Charsets.UTF_8)
        require(text.size <= 32767) { "Message exceeds C2C protocol limit" }
        val out = ByteArrayOutputStream()
        out.write(0)
        out.writeVarInt(text.size)
        out.write(text)
        return out.toByteArray()
    }

    internal fun unpackMessage(bytes: ByteArray): String {
        var offset = 0
        fun readVarInt(): Int {
            var value = 0
            for (shift in 0..28 step 7) {
                require(offset < bytes.size) { "Truncated VarInt" }
                val next = bytes[offset++].toInt()
                value = value or ((next and 127) shl shift)
                if (next and 128 == 0) return value
            }
            error("VarInt too long")
        }
        require(readVarInt() == 0) { "Not a ClientCommands message packet" }
        val length = readVarInt()
        require(length in 0..32767 && length == bytes.size - offset) { "Invalid message length" }
        return String(bytes, offset, length, Charsets.UTF_8)
    }

    internal fun encryptPayload(payload: ByteArray, key: PublicKey): ByteArray {
        val compressed = gzip(payload)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val out = ByteArrayOutputStream()
        compressed.asList().chunked(245).forEach { chunk ->
            out.write(cipher.doFinal(chunk.toByteArray()))
        }
        return out.toByteArray()
    }

    internal fun decryptPayload(payload: ByteArray, key: PrivateKey): ByteArray {
        val blocks = payload.copyOf(payload.size / 256 * 256)
        require(blocks.isNotEmpty()) { "Invalid encrypted payload size" }
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, key)
        val decrypted = ByteArrayOutputStream()
        blocks.asList().chunked(256).forEach { chunk ->
            decrypted.write(cipher.doFinal(chunk.toByteArray()))
        }
        return ungzip(decrypted.toByteArray())
    }

    private val secureRandom = SecureRandom()

    private fun uuidBytes(id: UUID): ByteArray =
        ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

    private fun spotlightAad(sender: UUID, recipient: UUID): ByteArray =
        byteArrayOf(1) + uuidBytes(sender) + uuidBytes(recipient)

    private fun oaepSpec() = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

    internal fun encryptSpotlight(payload: ByteArray, key: PublicKey, sender: UUID, recipient: UUID): ByteArray {
        val compressed = gzip(payload)
        val aesKey = ByteArray(32).also(secureRandom::nextBytes)
        val iv = ByteArray(12).also(secureRandom::nextBytes)
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        gcm.updateAAD(spotlightAad(sender, recipient))
        val ciphertext = gcm.doFinal(compressed)
        val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, key, oaepSpec())
        val wrapped = rsa.doFinal(aesKey)
        require(wrapped.size in 1..512) { "Unsupported RSA key size" }
        val packet = ByteArrayOutputStream()
        packet.write(1)
        packet.write(wrapped.size shr 8)
        packet.write(wrapped.size and 255)
        packet.write(wrapped)
        packet.write(iv)
        packet.write(ciphertext)
        val body = packet.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(body.size shr 16)
        out.write((body.size shr 8) and 255)
        out.write(body.size and 255)
        out.write(body)
        return out.toByteArray()
    }

    internal fun decryptSpotlight(bytes: ByteArray, key: PrivateKey, sender: UUID, recipient: UUID): ByteArray {
        require(bytes.size >= 6) { "Truncated Spotlight packet" }
        val bodyLength = ((bytes[0].toInt() and 255) shl 16) or ((bytes[1].toInt() and 255) shl 8) or (bytes[2].toInt() and 255)
        require(bodyLength >= 32 && bytes.size >= 3 + bodyLength) { "Invalid Spotlight packet length" }
        val body = bytes.copyOfRange(3, 3 + bodyLength)
        require(body[0].toInt() == 1) { "Unsupported Spotlight packet version" }
        val keyLength = ((body[1].toInt() and 255) shl 8) or (body[2].toInt() and 255)
        require(keyLength in 1..512 && body.size >= 3 + keyLength + 12 + 16) { "Invalid Spotlight key length" }
        val wrapped = body.copyOfRange(3, 3 + keyLength)
        val iv = body.copyOfRange(3 + keyLength, 3 + keyLength + 12)
        val ciphertext = body.copyOfRange(3 + keyLength + 12, body.size)
        val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        rsa.init(Cipher.DECRYPT_MODE, key, oaepSpec())
        val aesKey = rsa.doFinal(wrapped)
        require(aesKey.size == 32) { "Invalid Spotlight session key" }
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        gcm.updateAAD(spotlightAad(sender, recipient))
        return ungzip(gcm.doFinal(ciphertext))
    }

    internal fun encodeBytes(bytes: ByteArray): String = encodeWith(bytes, ::mapCodepoint)

    internal fun encodeSpotlightBytes(bytes: ByteArray): String = encodeWith(bytes, ::spotlightMapCodepoint)

    private fun encodeWith(bytes: ByteArray, map: (Int) -> Int): String {
        val result = StringBuilder()
        var data = 0
        var bits = 0
        bytes.forEach { byte ->
            data = data or (byte.toInt().and(255) shl bits)
            bits += 8
            if (bits > 19) {
                result.appendCodePoint(map((data and 0xFFFFF) + 34))
                data = data ushr 20
                bits %= 20
            }
        }
        if (bits != 0) result.appendCodePoint(map((data and 0xFFFFF) + 34))
        return result.toString()
    }

    internal fun decodeBytes(text: String): ByteArray = decodeWith(text, ::unmapCodepoint)

    internal fun decodeSpotlightBytes(text: String): ByteArray = decodeWith(text, ::spotlightUnmapCodepoint)

    private fun decodeWith(text: String, unmap: (Int) -> Int): ByteArray {
        val result = ByteArray((text.codePointCount(0, text.length) * 20 + 7) / 8)
        var bit = 0
        var index = 0
        while (index < text.length) {
            var point = text.codePointAt(index)
            index += Character.charCount(point)
            require(point < 0x10FFFF - 0x800) { "Invalid C2C code point" }
            point = unmap(point) - 34
            val byte = bit / 8
            result[byte] = (result[byte].toInt() or (point shl (bit % 8))).toByte()
            result[byte + 1] = (result[byte + 1].toInt() or (point shr (8 - bit % 8))).toByte()
            result[byte + 2] = (result[byte + 2].toInt() or (point shr (16 - bit % 8))).toByte()
            bit += 20
        }
        return result
    }

    // ClientCommands BaseUTF8 wire alphabet
    private fun mapCodepoint(point: Int): Int = when {
        point < 0xD800 -> when (point) { 167 -> 32; 127 -> 33; else -> point }
        else -> point + 0x800
    }

    private fun unmapCodepoint(point: Int): Int = when {
        point < 0xD800 -> when (point) { 32 -> 167; 33 -> 127; else -> point }
        else -> point - 0x800
    }

    private fun spotlightMapCodepoint(point: Int): Int {
        var p = point + 1
        if (p >= 127) p++
        if (p >= 167) p++
        if (p >= 0xD800) p += 0x800
        return p
    }

    private fun spotlightUnmapCodepoint(point: Int): Int {
        var p = point
        if (p >= 0xE000) p -= 0x800
        if (p >= 168) p--
        if (p >= 128) p--
        return p - 1
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()

    private fun ungzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                require(out.size() + read <= MAX_DECOMPRESSED) { "Decompressed C2C packet too large" }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeVarInt(value: Int) {
        var remaining = value
        do {
            var byte = remaining and 127
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 128
            write(byte)
        } while (remaining != 0)
    }
}
