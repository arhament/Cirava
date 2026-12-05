package com.cirava.app.data.identity

import com.cirava.contract.v1.RefreshProofs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The device key on a real Android Keystore (docs/security/refresh-token-fix-final-audit.md, M1): a P-256 key per
 * device id whose signatures the server's check accepts, and which goes when the session goes.
 */
class KeystoreDeviceKeyStoreTest {
    private val keys = KeystoreDeviceKeyStore()

    @After
    fun cleanUp() = runBlocking { keys.retainOnly(null) }

    private fun aliases(): List<String> = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList().filter { it.startsWith("cirava.identity.device.") }

    @Test
    fun a_key_is_made_once_per_device_id_and_its_signature_verifies_as_the_server_checks_it() = runBlocking {
        val first = keys.publicKey("device-test-a")
        assertNotNull(first)
        assertEquals("the same key on the second ask", first, keys.publicKey("device-test-a"))
        val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(first))) as ECPublicKey
        assertEquals(256, public.params.order.bitLength())

        val proof = keys.prove("device-test-a", "refresh-token-value")!!
        assertEquals(first, proof.publicKey)
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(public); update(RefreshProofs.message("device-test-a", "refresh-token-value")); verify(Base64.getDecoder().decode(proof.signature))
        }
        assertTrue(ok)
        assertNotEquals("another device id, another key", first, keys.publicKey("device-test-b"))
    }

    @Test
    fun keys_for_other_device_ids_are_deleted_and_none_are_left_after_sign_out() = runBlocking {
        keys.publicKey("device-test-a"); keys.publicKey("device-test-b")
        keys.retainOnly("device-test-b")
        assertEquals(listOf("cirava.identity.device.device-test-b"), aliases())
        keys.retainOnly(null)
        assertTrue(aliases().isEmpty())
    }
}
