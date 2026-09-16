package com.cirava.app.data.identity

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Session credential storage on the Android Keystore.
 *
 * Design (docs/adr/0005-credential-storage.md): a non-exportable AES-256 key in the
 * Keystore (StrongBox where offered), AES-GCM so tampering is an authentication failure
 * not garbage, ciphertext bound to a fixed associated-data label, an app-private file
 * written atomically. The mechanism lives in [KeystoreRecordFile] since Phase 6 so
 * saved places share it; the alias, label and path here are unchanged from Phase 3, so
 * a session stored before the refactor still reads.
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
    private val record = KeystoreRecordFile(
        context = context,
        directoryName = DIRECTORY,
        fileName = FILE_NAME,
        keyAlias = KEY_ALIAS,
        associatedDataLabel = ASSOCIATED_DATA
    )

    override suspend fun read(): StoredSession? = mutex.withLock {
        withContext(ioDispatcher) {
            val plaintext = try {
                record.read()
            } catch (e: RecordFileException.Corrupt) {
                throw CredentialStoreException.Corrupt(e)
            } catch (e: RecordFileException.KeyUnavailable) {
                throw CredentialStoreException.KeyUnavailable(e)
            } ?: return@withContext null
            StoredSessionCodec.decode(plaintext)
        }
    }

    override suspend fun write(stored: StoredSession): Unit = mutex.withLock {
        withContext(ioDispatcher) { record.write(StoredSessionCodec.encode(stored)) }
    }

    override suspend fun clear() = mutex.withLock {
        // The key is also dropped so a wiped session cannot be resurrected from a
        // recovered file, and the next session gets fresh key material.
        withContext(ioDispatcher) { record.clear() }
    }

    private companion object {
        const val KEY_ALIAS = "cirava.identity.session.v1"
        const val DIRECTORY = "identity"
        const val FILE_NAME = "session.bin"
        const val ASSOCIATED_DATA = "cirava.identity.session.v1"
    }
}
