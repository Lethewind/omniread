package dev.lethewind.omniread

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The same atomic snapshot holds the address and ciphertext. The key stays in Android Keystore. */
internal class ServiceKeys(private val key: () -> SecretKey = ::deviceKey) {
    fun seal(url: String, value: String): String {
        if (value.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(url.encodeToByteArray())
        check(cipher.iv.size == 12)
        val bytes = value.encodeToByteArray()
        return try {
            Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    fun read(endpoint: Endpoint): String {
        if (endpoint.sealedKey.isEmpty() || endpoint.engine == Engine.OFFLINE) return ""
        val data = Base64.getDecoder().decode(endpoint.sealedKey)
        require(data.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(endpoint.url.encodeToByteArray())
        val bytes = cipher.doFinal(data, 12, data.size - 12)
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        private const val ALIAS = "omniread.service"
        private const val PROVIDER = "AndroidKeyStore"

        @Synchronized
        private fun deviceKey(): SecretKey {
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(spec)
                generateKey()
            }
        }
    }
}
