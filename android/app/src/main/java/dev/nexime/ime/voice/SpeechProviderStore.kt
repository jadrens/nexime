package dev.nexime.ime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SpeechProviderStore(context: Context) {
    private val prefs = context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)

    fun active(): SpeechProvider? = SpeechProvider.entries.firstOrNull { it.name == prefs.getString(ACTIVE, null) }

    fun load(provider: SpeechProvider): Map<SpeechField, String> {
        val stored = prefs.getString("voice_provider_${provider.name}", null) ?: return emptyMap()
        val parts = stored.split(':', limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val decoder = Base64.getDecoder()
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, decoder.decode(parts[0])))
        cipher.updateAAD(provider.name.toByteArray())
        val json = JSONObject(String(cipher.doFinal(decoder.decode(parts[1])), Charsets.UTF_8))
        return provider.fields.associateWith { json.optString(it.name) }
    }

    fun save(provider: SpeechProvider, values: Map<SpeechField, String>) {
        check(SpeechProviderConfig(provider, values).isConfigured())
        val json = JSONObject()
        provider.fields.forEach { json.put(it.name, values[it].orEmpty().trim()) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(provider.name.toByteArray())
        val encoder = Base64.getEncoder()
        val stored = encoder.encodeToString(cipher.iv) + ":" + encoder.encodeToString(cipher.doFinal(json.toString().toByteArray()))
        prefs.edit().putString("voice_provider_${provider.name}", stored).putString(ACTIVE, provider.name)
            .putString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_PROVIDER).apply()
    }

    private companion object {
        const val ACTIVE = "voice_provider_active"
        const val ALIAS = "nexime-speech-provider-v1"

        @Synchronized
        fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
    }
}
