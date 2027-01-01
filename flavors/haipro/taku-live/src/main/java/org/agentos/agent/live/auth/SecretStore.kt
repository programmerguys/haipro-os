package org.agentos.agent.live.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import org.agentos.agent.live.data.FormerStorage
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small secrets file encrypted with a non-exportable Android Keystore key.
 * Excluded from cloud backup and device transfer.
 */
open class SecretStore(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    init {
        // The key cannot leave the Keystore under another name, so every secret is encrypted again.
        val moved =
            FormerStorage.move(context, FormerStorage.SECRETS) { name, stored ->
                val value = decrypt(stored as String, FormerStorage.SECRETS)
                value != null && (name in prefs || runCatching { prefs.edit().putString(name, encrypt(value)).commit() }.getOrDefault(false))
            }
        if (moved) runCatching { keystore().deleteEntry(FormerStorage.SECRETS) }
    }

    open fun read(name: String): String? = prefs.getString(name, null)?.let { decrypt(it, ALIAS) }

    private fun decrypt(
        stored: String,
        alias: String,
    ): String? =
        try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, storedKey(alias), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }

    open fun write(
        name: String,
        value: String,
    ) {
        val stored = encrypt(value)
        prefs.edit { putString(name, stored) }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    open fun clear(name: String) {
        prefs.edit { remove(name) }
    }

    private fun keystore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun storedKey(alias: String) = keystore().getKey(alias, null) as? SecretKey

    private fun key(): SecretKey {
        storedKey(ALIAS)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val FILE = "taku-live.secrets"
        const val ALIAS = "taku-live.secrets"
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
