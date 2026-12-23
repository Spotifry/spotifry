package com.spotifry.music.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.spotifry.music.data.sync.SyncKey
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

/** This phone's sync key. It never leaves the Keystore, so a backup or another phone doesn't have it. */
object SyncKeys {
    private const val ALIAS = "wifi-sync"
    private const val STORE = "AndroidKeyStore"
    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

    /** Null only when there is no key, which unpairs. A Keystore that fails for a moment throws instead. */
    fun get(): SyncKey? {
        val store = store()
        // the key first: for the certificate, Android answers null after an error too
        val key = store.getKey(ALIAS, null) as PrivateKey? ?: return null
        return SyncKey(checkNotNull(store.getCertificate(ALIAS)) { "the sync key has no certificate" } as X509Certificate, key)
    }

    /** Replaces the key there was. */
    fun create(): SyncKey {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // TLS hashes some of what it signs itself: with SHA-256 alone the connection fails
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE).build(),
            )
        }.generateKeyPair()
        return checkNotNull(get()) { "the new sync key isn't there" }
    }

    fun delete() = store().deleteEntry(ALIAS)
}
