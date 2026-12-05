package com.cirava.backend.auth

import com.cirava.backend.sessions.DeviceKeys
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** The device-key checks on their own, without a database (audit M1). */
class DeviceKeysTest {
    private fun ec(curve: String): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()
    private fun KeyPair.text() = Base64.getEncoder().encodeToString(public.encoded)
    private fun KeyPair.sign(message: ByteArray, algorithm: String = "SHA256withECDSA") =
        Base64.getEncoder().encodeToString(Signature.getInstance(algorithm).run { initSign(private); update(message); sign() })

    @Test
    fun `only an EC P-256 public key parses`() {
        assertNotNull(DeviceKeys.parse(ec("secp256r1").text()))
        assertNull(DeviceKeys.parse(ec("secp384r1").text()), "another curve")
        assertNull(DeviceKeys.parse(null))
        assertNull(DeviceKeys.parse(""))
        assertNull(DeviceKeys.parse("not base64 at all, and long enough to pass the length check of sixty-four characters"))
        assertNull(DeviceKeys.parse("A".repeat(300)), "too long")
    }

    @Test
    fun `a signature verifies only for its key, its device and its token`() {
        val key = ec("secp256r1")
        val message = DeviceKeys.refreshMessage("device-a", "token-1")
        val proof = key.sign(message)
        assertTrue(DeviceKeys.verify(key.text(), message, proof))
        assertFalse(DeviceKeys.verify(ec("secp256r1").text(), message, proof), "another key")
        assertFalse(DeviceKeys.verify(key.text(), DeviceKeys.refreshMessage("device-b", "token-1"), proof), "another device")
        assertFalse(DeviceKeys.verify(key.text(), DeviceKeys.refreshMessage("device-a", "token-2"), proof), "another token")
        assertFalse(DeviceKeys.verify(key.text(), message, null))
        assertFalse(DeviceKeys.verify(key.text(), message, "%%%%%%%%%%%%%%%%%%%%"), "not base64")
        assertFalse(DeviceKeys.verify(key.text(), message, key.sign(message, "SHA1withECDSA")), "another hash")
        assertFalse(DeviceKeys.verify("garbage", message, proof))
    }

    @Test
    fun `the signed message separates its fields`() {
        // A device id may not run into the token: "ab" + "c" and "a" + "bc" sign different bytes.
        assertFalse(DeviceKeys.refreshMessage("ab", "c").contentEquals(DeviceKeys.refreshMessage("a", "bc")))
    }
}
