package com.cirava.backend.infrastructure

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Secret material for sessions and challenges (docs/adr/0033). Tokens are 256 random
 * bits, base64url without padding, and are stored only as their SHA-256 hex. Email
 * codes are short and therefore guessable from a copied table, so they are stored as
 * an HMAC under the server pepper instead.
 */
object Tokens {
    private val random = SecureRandom()

    fun opaque(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    /** A zero-padded numeric code of [length] digits from a uniform draw. */
    fun numericCode(length: Int): String {
        require(length in 4..10)
        var bound = 1L
        repeat(length) { bound *= 10 }
        return random.nextLong(bound).toString().padStart(length, '0')
    }

    fun hash(token: String): String = sha256Hex(token)

    fun hmacHex(pepper: String, vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pepper.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        parts.forEachIndexed { i, p -> if (i > 0) mac.update(0x1f); mac.update(p.toByteArray(Charsets.UTF_8)) }
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
