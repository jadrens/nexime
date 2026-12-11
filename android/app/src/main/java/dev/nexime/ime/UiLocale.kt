package dev.nexime.ime

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList

internal enum class UiLanguage(val tag: String, val labelRes: Int) {
    SYSTEM("", R.string.ui_language_system),
    SIMPLIFIED_CHINESE("zh-CN", R.string.ui_language_simplified),
    TRADITIONAL_CHINESE("zh-TW", R.string.ui_language_traditional),
    ENGLISH("en", R.string.ui_language_english),
    JAPANESE("ja", R.string.ui_language_japanese);

    companion object {
        fun fromTag(tag: String?) = entries.firstOrNull { it.tag == tag } ?: SYSTEM
    }
}

internal object UiLocale {
    const val LANGUAGE_KEY = "language_tag"

    fun legacyPreferences(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext().getSharedPreferences("ui_locale", Context.MODE_PRIVATE)

    fun selected(context: Context): UiLanguage = if (Build.VERSION.SDK_INT >= 33) {
        UiLanguage.fromTag(context.getSystemService(LocaleManager::class.java)?.applicationLocales?.get(0)?.toLanguageTag())
    } else {
        UiLanguage.fromTag(legacyPreferences(context).getString(LANGUAGE_KEY, null))
    }

    fun select(activity: Activity, language: UiLanguage) {
        if (selected(activity) == language) return
        if (Build.VERSION.SDK_INT >= 33) {
            activity.getSystemService(LocaleManager::class.java)?.applicationLocales = LocaleList.forLanguageTags(language.tag)
        } else {
            legacyPreferences(activity).edit().putString(LANGUAGE_KEY, language.tag).apply()
            activity.recreate()
        }
    }

    fun legacyContext(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val selection = selected(base)
        if (selection == UiLanguage.SYSTEM) return base
        return base.createConfigurationContext(Configuration().apply {
            setLocales(LocaleList.forLanguageTags(selection.tag))
        })
    }
}
