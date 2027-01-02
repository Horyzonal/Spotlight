package zone.hory.spotlight.platform

import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID

internal object EncryptedChatCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val message = "Encrypted hello § world 123"
        val encrypted = EncryptedChat.encryptPayload(EncryptedChat.packMessage(message), keys.public)
        val encoded = EncryptedChat.encodeBytes(encrypted)
        check(EncryptedChat.decodeBytes(encoded).copyOf(encrypted.size).contentEquals(encrypted))
        check(EncryptedChat.unpackMessage(EncryptedChat.decryptPayload(encrypted, keys.private)) == message)
        check(EncryptedChat.unpackMessage(EncryptedChat.decryptPayload(EncryptedChat.decodeBytes(encoded), keys.private)) == message)
        val testPacket = EncryptedChat.TEST_PACKET_HEADER + Base64.getEncoder().encodeToString(message.toByteArray())
        check(EncryptedChat.receive(testPacket) == null)
        check(EncryptedChat.receive(EncryptedChat.TEST_PACKET_HEADER + "!") == null)
        check(EncryptedChat.startsWithPacket("SPTENC:x") && EncryptedChat.startsWithPacket("CCΕNC:x"))
        check(!EncryptedChat.startsWithPacket("hello CCΕNC:x") && !EncryptedChat.startsWithPacket("hello"))
        check(EncryptedChat.receive("hello CCΕNC:x") == null)
        val sender = UUID.randomUUID()
        val recipient = UUID.randomUUID()
        val spotlight = EncryptedChat.encryptSpotlight(EncryptedChat.packMessage(message), keys.public, sender, recipient)
        check(EncryptedChat.unpackMessage(EncryptedChat.decryptSpotlight(spotlight, keys.private, sender, recipient)) == message)
        val wire = EncryptedChat.decodeSpotlightBytes(EncryptedChat.encodeSpotlightBytes(spotlight))
        check(EncryptedChat.unpackMessage(EncryptedChat.decryptSpotlight(wire, keys.private, sender, recipient)) == message)
        val tampered = spotlight.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        check(runCatching { EncryptedChat.decryptSpotlight(tampered, keys.private, sender, recipient) }.isFailure)
        val reordered = spotlight.copyOf().also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte()
            val last = it[it.size - 1]; it[it.size - 1] = it[it.size - 2]; it[it.size - 2] = last
        }
        check(runCatching { EncryptedChat.decryptSpotlight(reordered, keys.private, sender, recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight.copyOf(spotlight.size - 1), keys.private, sender, recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight, keys.private, recipient, sender) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight, keys.private, UUID.randomUUID(), recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(ByteArray(0), keys.private, sender, recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight.copyOf().also { it[3] = 2 }, keys.private, sender, recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight.copyOf().also { it[4] = 0; it[5] = 0 }, keys.private, sender, recipient) }.isFailure)
        check(runCatching { EncryptedChat.decryptSpotlight(spotlight.copyOf().also { it[2] = (it[2].toInt() + 1).toByte() }, keys.private, sender, recipient) }.isFailure)
        fun ccMap(point: Int): Int = if (point < 0xD800) when (point) { 167 -> 32; 127 -> 33; else -> point } else point + 0x800
        val seen = java.util.BitSet(0x110000)
        val banned = setOf(32, 33, 34, 127, 167)
        for (v in 0..0xFFFFF) {
            val bytes = byteArrayOf((v and 255).toByte(), ((v shr 8) and 255).toByte(), ((v shr 16) and 255).toByte())
            val expected = String(Character.toChars(ccMap(v + 34))) + String(Character.toChars(ccMap(34)))
            check(EncryptedChat.encodeBytes(bytes) == expected) { "CC alphabet diverged at $v" }
            check(EncryptedChat.decodeBytes(expected).copyOf(3).contentEquals(bytes)) { "CC decode diverged at $v" }
            val spot = EncryptedChat.encodeSpotlightBytes(bytes)
            val point = spot.codePointAt(0)
            check(spot.codePointCount(0, spot.length) == 2)
            check(point !in banned && !(point in 0xD800..0xDFFF)) { "Spotlight emitted banned $point" }
            check(!seen.get(point)) { "Spotlight alphabet collision at $v" }
            seen.set(point)
            check(EncryptedChat.decodeSpotlightBytes(spot).copyOf(3).contentEquals(bytes)) { "Spotlight decode diverged at $v" }
        }
        val random = java.util.Random(1234)
        repeat(200) {
            val data = ByteArray(random.nextInt(600)).also(random::nextBytes)
            check(EncryptedChat.decodeBytes(EncryptedChat.encodeBytes(data)).copyOf(data.size).contentEquals(data))
            check(EncryptedChat.decodeSpotlightBytes(EncryptedChat.encodeSpotlightBytes(data)).copyOf(data.size).contentEquals(data))
        }
        for (size in listOf(224, 225, 226, 244, 245, 246, 470, 471, 489, 490, 491, 1000)) {
            val data = ByteArray(size).also(random::nextBytes)
            check(EncryptedChat.decryptPayload(EncryptedChat.encryptPayload(data, keys.public), keys.private).contentEquals(data)) { "CC chunk boundary $size" }
        }
        val maxCommand = "msg Steve CCΕNC:" + EncryptedChat.encodeBytes(EncryptedChat.encryptPayload(EncryptedChat.packMessage("x".repeat(256)), keys.public))
        check(zone.hory.spotlight.core.checkedChatCommand(maxCommand, net.minecraft.SharedConstants.MAX_CHAT_LENGTH) == maxCommand)
        println("Encrypted chat checks passed: CC roundtrip, fail-closed TEST, Spotlight hybrid roundtrip, tamper/reorder/truncate/AAD/strict-parse rejection, exhaustive CC alphabet parity, Spotlight alphabet safety, chunk boundaries, chat capacity.")
    }
}
