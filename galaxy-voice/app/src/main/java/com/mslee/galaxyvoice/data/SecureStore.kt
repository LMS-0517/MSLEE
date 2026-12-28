package com.mslee.galaxyvoice.data

import android.content.Context
import androidx.core.content.edit
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Claude API 키를 폰 안에만 보관한다.
 * 안드로이드 키 저장소(AndroidKeyStore)에 만든 AES-256-GCM 키로 암호화하므로,
 * 저장 파일만 빼내서는 키를 알 수 없다.
 */
class SecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("secure", Context.MODE_PRIVATE)

    private val connection = ConnectionStatus(context)

    val hasApiKey: Boolean get() = prefs.contains(KEY_API)

    /** 저장된 키. 없거나 풀 수 없으면 null(이때는 다시 입력받는다). */
    fun apiKey(): String? {
        val stored = prefs.getString(KEY_API, null) ?: return null
        return try {
            val blob = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, blob, 0, IV_BYTES))
            String(cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun saveApiKey(key: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val blob = cipher.iv + cipher.doFinal(key.trim().toByteArray(Charsets.UTF_8))
        prefs.edit { putString(KEY_API, Base64.encodeToString(blob, Base64.NO_WRAP)) }
        connection.keyChanged()
        true
    } catch (e: Exception) {
        false
    }

    fun clearApiKey() {
        prefs.edit { remove(KEY_API) }
        connection.keyChanged()
    }

    /** 화면에 보여 줄 끝 4자리. 키 전체는 화면에 다시 보여 주지 않는다. */
    fun apiKeyHint(): String? = apiKey()?.takeLast(4)?.let { "…$it" }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "galaxyvoice_api_key"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val KEY_API = "claude_api_key"
        const val IV_BYTES = 12
    }
}
