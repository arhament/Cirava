package com.cirava.app.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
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

/** Why a record could not be read. Callers fail closed on either. */
sealed class RecordFileException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Bytes fail authentication or are structurally impossible: tampering, corruption, or a format change. */
    class Corrupt(cause: Throwable? = null) : RecordFileException("Stored record failed integrity", cause)

    /** The protecting key no longer exists or was invalidated by the platform. */
    class KeyUnavailable(cause: Throwable? = null) : RecordFileException("Record protection key is unavailable", cause)
}

/**
 * One app-private file whose bytes are protected by a non-exportable Android Keystore
 * key (AES-256-GCM, StrongBox where available), bound to a fixed associated-data label
 * and written atomically. This is the mechanism behind every sensitive record Cirava
 * keeps on the device (docs/adr/0005, 0015); the *format* of the bytes is the caller's
 * versioned codec.
 *
 * Each record kind gets its own key alias and label, so a blob copied from one purpose
 * cannot be presented as another. [clear] removes the file *and the key*, so a recovered
 * file can never be decrypted again.
 *
 * Not thread-safe by itself: callers serialise access (a mutex) and choose a dispatcher.
 */
class KeystoreRecordFile(
    private val context: Context,
    private val directoryName: String,
    private val fileName: String,
    private val keyAlias: String,
    associatedDataLabel: String
) {
    private val associatedData = associatedDataLabel.toByteArray()
    private val directory: File get() = File(context.filesDir, directoryName)
    private val file: File get() = File(directory, fileName)
    private val temp: File get() = File(directory, "$fileName.tmp")

    fun exists(): Boolean = file.exists()

    /** Plaintext bytes, or null when nothing is stored. Throws [RecordFileException] when the file cannot be trusted. */
    fun read(): ByteArray? {
        if (!file.exists()) return null
        val blob = try {
            file.readBytes()
        } catch (e: IOException) {
            throw RecordFileException.Corrupt(e)
        }
        return decrypt(blob)
    }

    /** Encrypts and replaces the file atomically; a crash mid-write leaves the previous record intact. */
    fun write(plaintext: ByteArray) {
        val blob = encrypt(plaintext)
        directory.mkdirs()
        temp.writeBytes(blob)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Removes the file and its key. */
    fun clear() {
        file.delete()
        temp.delete()
        keyStore().deleteEntry(keyAlias)
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(associatedData)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ciphertext.size).also { out ->
            out[0] = iv.size.toByte()
            iv.copyInto(out, 1)
            ciphertext.copyInto(out, 1 + iv.size)
        }
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        if (blob.isEmpty()) throw RecordFileException.Corrupt()
        val ivLength = blob[0].toInt()
        if (ivLength <= 0 || blob.size < 1 + ivLength + GCM_TAG_BYTES) throw RecordFileException.Corrupt()
        val iv = blob.copyOfRange(1, 1 + ivLength)
        val ciphertext = blob.copyOfRange(1 + ivLength, blob.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, existingKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(associatedData)
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw RecordFileException.Corrupt(e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw RecordFileException.KeyUnavailable(e)
        } catch (e: UnrecoverableKeyException) {
            throw RecordFileException.KeyUnavailable(e)
        }
    }

    /** The key for decryption must already exist; a missing key means the record is unreadable. */
    private fun existingKey(): SecretKey =
        keyStore().getKey(keyAlias, null) as? SecretKey ?: throw RecordFileException.KeyUnavailable()

    /** The key for encryption is created on demand. */
    private fun key(): SecretKey = (keyStore().getKey(keyAlias, null) as? SecretKey) ?: generateKey()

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
        KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    }
}
