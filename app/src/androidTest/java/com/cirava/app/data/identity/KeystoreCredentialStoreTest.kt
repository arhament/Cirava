package com.cirava.app.data.identity

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant

/**
 * The store against the real Android Keystore on the real device. These cannot run on
 * the JVM, and the behaviours that matter — hardware-bound keys, tamper detection,
 * OEM Keystore quirks — only exist on hardware.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreCredentialStoreTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = KeystoreCredentialStore(context)
    private val file = File(File(context.filesDir, "identity"), "session.bin")

    private val stored = StoredSession(
        session = Session(
            accountId = AccountId("acct_device_test"),
            deviceId = DeviceId("dev_device_test"),
            method = AuthenticationMethod.Passkey,
            issuedAt = Instant.parse("2026-09-15T10:00:00Z"),
            expiresAt = Instant.parse("2026-10-15T10:00:00Z")
        ),
        sessionId = "sess_device_test",
        refreshToken = Secret("tok_keystore_round_trip_7f3a"),
        accessToken = Secret("access_keystore_round_trip_7f3a"),
        accessExpiresAt = Instant.parse("2026-09-15T10:15:00Z")
    )

    @Before
    fun clean(): Unit = runBlocking { store.clear() }

    @After
    fun tearDown(): Unit = runBlocking { store.clear() }

    @Test
    fun emptyStore_readsNull(): Unit = runBlocking {
        assertNull(store.read())
    }

    @Test
    fun writeThenRead_roundTrips(): Unit = runBlocking {
        store.write(stored)
        assertEquals(stored, store.read())
        assertEquals("tok_keystore_round_trip_7f3a", store.read()!!.refreshToken.expose())
    }

    @Test
    fun fileOnDisk_isNotPlaintext(): Unit = runBlocking {
        store.write(stored)
        val bytes = file.readBytes()
        val asText = String(bytes, Charsets.ISO_8859_1)
        assertFalse("token must not appear in the file", asText.contains("tok_keystore_round_trip_7f3a"))
        assertFalse("account id must not appear in the file", asText.contains("acct_device_test"))
        assertTrue("file must be larger than plaintext (IV + tag)", bytes.size > 16)
    }

    @Test
    fun tamperedCiphertext_isReportedAsCorrupt(): Unit = runBlocking {
        store.write(stored)
        val bytes = file.readBytes()
        // Flip one bit in the ciphertext body (past the IV length byte and IV).
        val target = bytes.size - 4
        bytes[target] = (bytes[target].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        assertThrows(CredentialStoreException.Corrupt::class.java) {
            runBlocking { store.read() }
        }
    }

    @Test
    fun truncatedFile_isReportedAsCorrupt(): Unit = runBlocking {
        store.write(stored)
        file.writeBytes(file.readBytes().copyOf(8))
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            runBlocking { store.read() }
        }
    }

    @Test
    fun clear_removesFileAndSubsequentReadIsNull(): Unit = runBlocking {
        store.write(stored)
        assertTrue(file.exists())
        store.clear()
        assertFalse(file.exists())
        assertNull(store.read())
    }

    @Test
    fun overwrite_replacesPreviousRecordAtomically(): Unit = runBlocking {
        store.write(stored)
        val rotated = stored.copy(refreshToken = Secret("tok_rotated_b2c1"), accessToken = Secret("access_rotated_b2c1"))
        store.write(rotated)
        assertEquals(rotated, store.read())
        assertFalse(File(file.parentFile, "session.bin.tmp").exists())
    }

    @Test
    fun clear_whenTheUnlinkIsRefused_leavesNothingReadable(): Unit = runBlocking {
        // Unlinking needs write permission on the directory; withdrawing it from our own uid makes
        // File.delete() return false, which is the branch a wedged filesystem takes on sign-out.
        store.write(stored)
        val directory = file.parentFile!!
        assertTrue(directory.setWritable(false, true))
        try {
            store.clear()
        } finally {
            directory.setWritable(true, true)
        }
        try {
            // Either the platform still let the unlink through, or the file was emptied: never a readable session.
            if (file.exists()) {
                assertEquals(0L, file.length())
                val thrown = runCatching { store.read() }.exceptionOrNull()
                assertTrue("expected CredentialStoreException, got $thrown", thrown is CredentialStoreException.Corrupt)
                println("CIRAVA-KEYSTORE clear-refused branch=emptied")
            } else {
                println("CIRAVA-KEYSTORE clear-refused branch=unlinked (directory permission not enforced here)")
            }
        } finally {
            store.clear()
        }
    }

    @Test
    fun recordWrittenBeforeClear_isUnreadableAfterClear(): Unit = runBlocking {
        // clear() drops the key. A recovered copy of the old file must not decrypt.
        store.write(stored)
        val oldBytes = file.readBytes()
        store.clear()
        file.parentFile!!.mkdirs()
        file.writeBytes(oldBytes)

        val thrown = runCatching { store.read() }.exceptionOrNull()
        assertTrue(
            "expected CredentialStoreException, got $thrown",
            thrown is CredentialStoreException
        )
    }
}
