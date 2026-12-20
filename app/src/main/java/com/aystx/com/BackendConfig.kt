package com.aystx.com

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class BackendMode(val id: String, val label: String) {
    CHATGPT_SKYDIVE("chatgpt_skydive", "ChatGPT Pro (Skydive 30fps)"),
    SARVAM_AGENT("sarvam_agent", "Sarvam GLM-5.3 Flash");

    companion object {
        fun fromId(id: String?): BackendMode =
            entries.firstOrNull { it.id == id } ?: CHATGPT_SKYDIVE
    }
}

/**
 * Stores the active backend mode (ChatGPT Pro Skydive vs Sarvam GLM-5.3 Flash)
 * and encrypts the Sarvam API key in AndroidKeyStore (AES-GCM).
 */
class BackendConfig(context: Context) {
    private val prefs = context.getSharedPreferences("backend_config", Context.MODE_PRIVATE)
    private val keyAlias = "aystx.sarvam.key"

    var mode: BackendMode
        get() = BackendMode.fromId(prefs.getString("mode", BackendMode.CHATGPT_SKYDIVE.id))
        set(value) { prefs.edit().putString("mode", value.id).apply() }

    var sarvamModel: String
        get() = prefs.getString("sarvam_model", DEFAULT_SARVAM_MODEL) ?: DEFAULT_SARVAM_MODEL
        set(value) { prefs.edit().putString("sarvam_model", value.trim()).apply() }

    val hasSarvamKey: Boolean
        get() = prefs.contains("sarvam_key_ct") && prefs.contains("sarvam_key_iv")

    fun saveSarvamApiKey(apiKey: String) {
        val clean = apiKey.trim()
        if (clean.isEmpty()) {
            clearSarvamApiKey()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString("sarvam_key_ct", Base64.encodeToString(ct, Base64.NO_WRAP))
            .putString("sarvam_key_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun readSarvamApiKey(): String? {
        val ct = prefs.getString("sarvam_key_ct", null) ?: return null
        val iv = prefs.getString("sarvam_key_iv", null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()
    }

    fun clearSarvamApiKey() {
        prefs.edit().remove("sarvam_key_ct").remove("sarvam_key_iv").apply()
    }

    private fun secretKey(): Key {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(keyAlias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(keyAlias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    companion object {
        const val DEFAULT_SARVAM_MODEL = "glm5.3-flash"
    }
}
