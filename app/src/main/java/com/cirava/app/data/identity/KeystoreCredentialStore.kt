package com.cirava.app.data.identity

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Session credential storage on the Android Keystore.
 *
 * Design (docs/adr/0005-credential-storage.md):
 * - A non-exportable AES-256 key lives in the Keystore, StrongBox-backed where the
 *   device offers it. The key material never enters app memory.
 * - The record is encrypted with AES-GCM, so tampering with the file is detected as an
 *   authentication failure rather than decoded as garbage.
 * - Ciphertext is bound to a fixed associated-data label, so a blob copied from another
 *   purpose or version cannot be presented as a session.
 * - The blob is an app-private file written atomically (temp + rename), so a crash
 *   mid-write leaves the previous record intact rather than a torn one.
 *
 * `androidx.security:security-crypto` (EncryptedSharedPreferences) is not used: it was
 * deprecated in 2025. DataStore is not used: one small record does not justify a
 * dependency.
 */
@Singleton
class KeystoreCredentialStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) : SecureCredentialStore {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val mutex = Mutex()

    private val directory: File get() = File(context.filesDir, DIRECTORY)
    private val file: File get() = File(directory, FILE_NAME)

    override suspend fun read(): StoredSession? = mutex.withLock {
        withContext(ioDispatcher) {
            if (!file.exists()) return@withContext null
            val blob = try {
                file.readBytes()
            } catch (e: IOException) {
                throw CredentialStoreException.Corrupt(e)
            }
            val plaintext = decrypt(blob)
            StoredSessionCodec.decode(plaintext)
        }
    }

    override suspend fun write(stored: StoredSession): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val blob = encrypt(StoredSessionCodec.encode(stored))
            directory.mkdirs()
            val temp = File(directory, "$FILE_NAME.tmp")
            temp.writeBytes(blob)
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            Unit
        }
    }

    override suspend fun clear() = mutex.withLock {
        withContext(ioDispatcher) {
            file.delete()
            File(directory, "$FILE_NAME.tmp").delete()
            // The key is also dropped so a wiped session cannot be resurrected from a
            // recovered file, and the next session gets fresh key material.
            keyStore().deleteEntry(KEY_ALIAS)
            Unit
        }
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(ASSOCIATED_DATA)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ciphertext.size).also { out ->
            out[0] = iv.size.toByte()
            iv.copyInto(out, 1)
            ciphertext.copyInto(out, 1 + iv.size)
        }
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        if (blob.isEmpty()) throw CredentialStoreException.Corrupt()
        val ivLength = blob[0].toInt()
        if (ivLength <= 0 || blob.size < 1 + ivLength + GCM_TAG_BYTES) {
            throw CredentialStoreException.Corrupt()
        }
        val iv = blob.copyOfRange(1, 1 + ivLength)
        val ciphertext = blob.copyOfRange(1 + ivLength, blob.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, existingKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(ASSOCIATED_DATA)
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw CredentialStoreException.Corrupt(e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw CredentialStoreException.KeyUnavailable(e)
        } catch (e: UnrecoverableKeyException) {
            throw CredentialStoreException.KeyUnavailable(e)
        }
    }

    /** The key for decryption must already exist; a missing key means the record is unreadable. */
    private fun existingKey(): SecretKey =
        keyStore().getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw CredentialStoreException.KeyUnavailable()

    /** The key for encryption is created on demand. */
    private fun key(): SecretKey =
        (keyStore().getKey(KEY_ALIAS, null) as? SecretKey) ?: generateKey()

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        return try {
            generator.init(keySpec(strongBox = true))
            generator.generateKey()
        } catch (e: StrongBoxUnavailableException) {
            generator.init(keySpec(strongBox = false))
            generator.generateKey()
        }
    }

    private fun keySpec(strongBox: Boolean): KeyGenParameterSpec =
        KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "cirava.identity.session.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val DIRECTORY = "identity"
        const val FILE_NAME = "session.bin"
        val ASSOCIATED_DATA: ByteArray = "cirava.identity.session.v1".toByteArray()
    }
}
