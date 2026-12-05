package com.cirava.backend.sessions

import com.cirava.contract.v1.RefreshProofs
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The key that binds a session to the install that made it (docs/security/refresh-token-fix-final-audit.md, M1).
 *
 * At sign-in the app creates an EC P-256 key pair in the Android Keystore, where the private half cannot be
 * exported, and sends the public half (X.509 SubjectPublicKeyInfo, base64) in [com.cirava.contract.v1.WireHeaders.DEVICE_KEY].
 * Every refresh of that session then carries an ECDSA-SHA256 signature over [refreshMessage] in
 * [com.cirava.contract.v1.WireHeaders.REFRESH_PROOF]. A copied refresh token without the key is useless and is read
 * as a copy. Headers rather than body fields, so a client and a server of different versions ignore what they
 * don't know (the server's JSON is strict about unknown keys).
 */
object DeviceKeys {
    /** The order of the P-256 group: a key on any other curve is refused. */
    private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

    /** The decoded key, or null when [encoded] is not an EC P-256 SubjectPublicKeyInfo. */
    fun parse(encoded: String?): PublicKey? {
        if (encoded == null || encoded.length !in 64..256) return null
        return try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))
            (key as? ECPublicKey)?.takeIf { it.params.order == P256_ORDER }
        } catch (_: Exception) {
            null
        }
    }

    /** What the device signs for one refresh: a fixed label, the device id and the token presented. */
    fun refreshMessage(deviceId: String, refreshToken: String): ByteArray = RefreshProofs.message(deviceId, refreshToken)

    /** True only for a well-formed DER ECDSA-SHA256 signature over [message] by [encodedKey]. */
    fun verify(encodedKey: String, message: ByteArray, signature: String?): Boolean {
        if (signature == null || signature.length !in 16..256) return false
        val key = parse(encodedKey) ?: return false
        return try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(message)
                verify(Base64.getDecoder().decode(signature))
            }
        } catch (_: Exception) {
            false
        }
    }
}
