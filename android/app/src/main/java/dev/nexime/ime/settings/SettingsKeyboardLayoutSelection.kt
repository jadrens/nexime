package dev.nexime.ime

import android.content.SharedPreferences
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_HIDE_JAPANESE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_INPUT_LANGUAGE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_LAST_26KEY_SCHEMA_ID
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RECENT_INPUT_LANGUAGES
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SCHEMA_ID

internal data class KeyboardLayoutSelection(
    val schema: SchemaDefinition,
    val language: NeximeInputLanguage
) {
    fun uses(type: SchemaType): Boolean =
        language == NeximeInputLanguage.CHINESE && schema.type == type

    fun withSchema(id: String): KeyboardLayoutSelection =
        KeyboardLayoutSelection(ShuangpinDecoder.getSchema(id), NeximeInputLanguage.CHINESE)

    fun persist(prefs: SharedPreferences) {
        val current = readKeyboardLayoutSelection(prefs)
        if (current == this) return
        val editor = prefs.edit()
        if (language == NeximeInputLanguage.CHINESE) {
            editor.putString(PREF_SCHEMA_ID, schema.id)
            if (schema.type != SchemaType.T9) {
                editor.putString(PREF_LAST_26KEY_SCHEMA_ID, schema.id)
            }
        }
        if (language != current.language) {
            val hideJapanese = prefs.getBoolean(PREF_HIDE_JAPANESE, false)
            val recent = decodeRecentInputLanguages(prefs.getString(PREF_RECENT_INPUT_LANGUAGES, null), hideJapanese)
            val visible = coerceVisibleInputLanguage(language, recent, hideJapanese)
            editor.putString(PREF_INPUT_LANGUAGE, visible.id)
            editor.putString(
                PREF_RECENT_INPUT_LANGUAGES,
                encodeRecentInputLanguages(promoteRecentInputLanguage(recent, visible, hideJapanese))
            )
        }
        editor.apply()
    }
}

internal fun readKeyboardLayoutSelection(prefs: SharedPreferences): KeyboardLayoutSelection {
    val hideJapanese = prefs.getBoolean(PREF_HIDE_JAPANESE, false)
    val recent = decodeRecentInputLanguages(prefs.getString(PREF_RECENT_INPUT_LANGUAGES, null), hideJapanese)
    val language = parseInputLanguageId(prefs.getString(PREF_INPUT_LANGUAGE, null)) ?: NeximeInputLanguage.CHINESE
    return KeyboardLayoutSelection(
        schema = ShuangpinDecoder.getSchema(prefs.getString(PREF_SCHEMA_ID, "microsoft") ?: "microsoft"),
        language = coerceVisibleInputLanguage(language, recent, hideJapanese)
    )
}
