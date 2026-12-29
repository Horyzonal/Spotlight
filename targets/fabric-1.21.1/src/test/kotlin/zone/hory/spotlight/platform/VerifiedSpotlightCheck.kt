package zone.hory.spotlight.platform

import net.minecraft.network.chat.*
import net.minecraft.util.SignatureValidator
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.UUID

internal object VerifiedSpotlightCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val author = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val recipientKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val sender = UUID.randomUUID()
        val recipient = UUID.randomUUID()
        val session = UUID.randomUUID()
        val now = Instant.now()
        val validator = SignatureValidator.from(author.public, "SHA256withRSA")
        fun packet(text: String) = "SPTENC:" + EncryptedChat.encodeSpotlightBytes(
            EncryptedChat.encryptSpotlight(EncryptedChat.packMessage(text), recipientKeys.public, sender, recipient))
        fun signed(text: String, index: Int = 0, time: Instant = now): PlayerChatMessage {
            val link = SignedMessageLink(index, sender, session)
            val body = SignedMessageBody(text, time, 123L, LastSeenMessages.EMPTY)
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(author.private)
            PlayerChatMessage.updateSignature({ bytes -> signer.update(bytes) }, link, body)
            return PlayerChatMessage(link, MessageSignature(signer.sign()), body, null, FilterMask.PASS_THROUGH)
        }
        var decrypts = 0
        val decrypt: (String) -> String? = { text ->
            decrypts++
            runCatching { EncryptedChat.unpackMessage(EncryptedChat.decryptSpotlight(
                EncryptedChat.decodeSpotlightBytes(text.removePrefix("SPTENC:")), recipientKeys.private, sender, recipient)) }.getOrNull()
        }
        val cache = VerifiedSpotlightMessages(2)
        val original = packet("Alice message")
        val message = signed(original)
        val forged = packet("Server forgery") // Recipient public key alone can construct valid GCM packets.
        check(cache.receive(forged, message.withUnsignedContent(Component.literal(forged)), sender, session, validator, decrypt, now) == null)
        check(cache.receive(original, null, sender, session, validator, decrypt, now) == null)
        check(cache.receive(original, message.removeSignature(), sender, session, validator, decrypt, now) == null)
        check(cache.receive(original, message, UUID.randomUUID(), session, validator, decrypt, now) == null)
        check(cache.receive(original, message, sender, UUID.randomUUID(), validator, decrypt, now) == null)
        val impostor = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        check(cache.receive(original, message, sender, session, SignatureValidator.from(impostor.public, "SHA256withRSA"), decrypt, now) == null)
        check(cache.receive(original, signed(original, time = now.minusSeconds(3600)), sender, session, validator, decrypt, now) == null)
        check(decrypts == 0)
        check(cache.receive(original, message, sender, session, validator, decrypt, now) == "Alice message")
        check(cache.receive(original, message, sender, session, validator, decrypt, now) == null)
        check(cache.receive(original, signed(original, 1), sender, session, validator, decrypt, now) == null)
        check(decrypts == 1)
        repeat(2) { i ->
            val next = packet("New $i")
            check(cache.receive(next, signed(next, i + 2), sender, session, validator, decrypt, now) == "New $i")
        }
        cache.clear()
        check(cache.receive(original, message, sender, session, validator, decrypt, now) == "Alice message")
        check(EncryptedChat.receive(original, sender) == null)
        println("Spotlight signed ciphertext binding, forged display rejection, signature/session/expiry checks and bounded session replay checks passed")
    }
}
