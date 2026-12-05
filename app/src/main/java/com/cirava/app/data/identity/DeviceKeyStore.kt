package com.cirava.app.data.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.cirava.contract.v1.RefreshProofs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The key that ties a session to this install (docs/security/refresh-token-fix-final-audit.md, M1).
 *
 * At sign-in the app sends the public half of a key made for the new device id; every refresh then carries a
 * signature by it over [RefreshProofs.message]. The private half never leaves the Android Keystore, so a copy of
 * the stored tokens — the only thing a backup, a debugger or a leaked file could carry — cannot be refreshed.
 */
interface DeviceKeyStore {
    /** The public key for [deviceId] (X.509 SubjectPublicKeyInfo, base64), made now if there is none; null when this device cannot make one. */
    suspend fun publicKey(deviceId: String): String?

    /**
     * The proof for one refresh: the public key and a signature over [RefreshProofs.message], making the key if
     * there is none (a session from before device keys is then bound to it by the server). Null when this device
     * cannot make a key: the refresh goes without one, as before. Throws when a key exists but could not sign this
     * time — the caller must not send the refresh unsigned then, because a session bound to that key would read an
     * unsigned refresh as a copy.
     */
    suspend fun prove(deviceId: String, refreshToken: String): RefreshProof?

    /** Deletes every device key except the one for [deviceId] (all of them when null): after a sign-out, a verdict, or a new sign-in. */
    suspend fun retainOnly(deviceId: String?)
}

/** What a refresh carries in [com.cirava.contract.v1.WireHeaders.DEVICE_KEY] and [com.cirava.contract.v1.WireHeaders.REFRESH_PROOF]. */
class RefreshProof(val publicKey: String, val signature: String) {
    override fun toString() = "RefreshProof(<redacted>)"
}

/** For builds and tests that make no keys: every session stays unbound, as before device keys. */
object NoDeviceKeys : DeviceKeyStore {
    override suspend fun publicKey(deviceId: String): String? = null
    override suspend fun prove(deviceId: String, refreshToken: String): RefreshProof? = null
    override suspend fun retainOnly(deviceId: String?) = Unit
}

/** EC P-256 keys in the Android Keystore, one per device id, usable only for signing. */
@Singleton
class KeystoreDeviceKeyStore @Inject constructor() : DeviceKeyStore {
    private val mutex = Mutex()

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun alias(deviceId: String) = ALIAS_PREFIX + deviceId

    /** The existing key's private half, or a new key's; null when the Keystore cannot make one. */
    private fun privateKey(store: KeyStore, deviceId: String, create: Boolean): PrivateKey? {
        (store.getKey(alias(deviceId), null) as? PrivateKey)?.let { return it }
        if (!create) return null
        return try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).run {
                initialize(
                    KeyGenParameterSpec.Builder(alias(deviceId), KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build()
                )
                generateKeyPair().private
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun publicText(store: KeyStore, deviceId: String): String? =
        store.getCertificate(alias(deviceId))?.publicKey?.encoded?.let { Base64.getEncoder().encodeToString(it) }

    override suspend fun publicKey(deviceId: String): String? = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val store = keyStore()
                privateKey(store, deviceId, create = true) ?: return@withContext null
                publicText(store, deviceId)
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun prove(deviceId: String, refreshToken: String): RefreshProof? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val store = try { keyStore() } catch (_: Exception) { return@withContext null }
            val existed = store.containsAlias(alias(deviceId))
            val key = privateKey(store, deviceId, create = true)
            if (key == null) {
                // A key that was there and cannot be read now is a passing failure, not "no key": do not send unsigned.
                if (existed) throw IllegalStateException("device key unreadable")
                return@withContext null
            }
            val public = publicText(store, deviceId) ?: throw IllegalStateException("device key has no public half")
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(RefreshProofs.message(deviceId, refreshToken))
                sign()
            }
            RefreshProof(public, Base64.getEncoder().encodeToString(signature))
        }
    }

    override suspend fun retainOnly(deviceId: String?) = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val store = keyStore()
                val keep = deviceId?.let(::alias)
                store.aliases().toList().filter { it.startsWith(ALIAS_PREFIX) && it != keep }.forEach { runCatching { store.deleteEntry(it) } }
            } catch (_: Exception) {
                // A key left behind signs nothing: no session is bound to it any more.
            }
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS_PREFIX = "cirava.identity.device."
    }
}
