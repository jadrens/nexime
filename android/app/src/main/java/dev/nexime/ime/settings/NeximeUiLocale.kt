package dev.nexime.ime

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

enum class NeximeUiLang {
    ZH,
    EN,
    JA
}

/**
 * Automatic Chinese / English / Japanese UI locale helper.
 *
 * Follows Android's active Configuration locale:
 * - Chinese locales (`zh`, `zh-CN`, `zh-TW`, `zh-HK`, ...) -> Chinese UI
 * - Japanese locales (`ja`, `ja-JP`, ...) -> Japanese UI
 * - English and all other locales -> English UI
 */
object NeximeUiLocale {

    fun currentLang(configuration: Configuration?): NeximeUiLang {
        val locale = configuration?.locales?.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
        return languageOf(locale)
    }

    private fun languageOf(locale: Locale): NeximeUiLang =
        when (locale.language) {
            "zh" -> NeximeUiLang.ZH
            "ja" -> NeximeUiLang.JA
            else -> NeximeUiLang.EN
        }

    internal fun applicationLang(context: Context?): NeximeUiLang? {
        if (Build.VERSION.SDK_INT >= 33) {
            val locales = context?.getSystemService(LocaleManager::class.java)?.applicationLocales
            if (locales != null && !locales.isEmpty) return languageOf(locales[0])
        }
        return null
    }

    fun currentLang(context: Context? = null): NeximeUiLang =
        applicationLang(context) ?: currentLang(context?.resources?.configuration)

    fun isEnglish(configuration: Configuration?): Boolean = currentLang(configuration) == NeximeUiLang.EN

    fun isEnglish(context: Context? = null): Boolean = currentLang(context) == NeximeUiLang.EN

    fun tr(lang: NeximeUiLang, zh: String, en: String, ja: String = en): String = when (lang) {
        NeximeUiLang.ZH -> zh
        NeximeUiLang.JA -> ja
        NeximeUiLang.EN -> en
    }

    fun tr(isEn: Boolean, zh: String, en: String): String = if (isEn) en else zh

    fun tr(context: Context?, zh: String, en: String, ja: String = en): String =
        tr(currentLang(context), zh, en, ja)
}

@Composable
internal fun currentUiLang(): NeximeUiLang {
    val configuration = LocalConfiguration.current
    return NeximeUiLocale.applicationLang(LocalContext.current) ?: NeximeUiLocale.currentLang(configuration)
}

@Composable
internal fun isEnglishUi(): Boolean {
    return currentUiLang() == NeximeUiLang.EN
}

@Composable
internal fun tr(zh: String, en: String, ja: String = en): String {
    return NeximeUiLocale.tr(currentUiLang(), zh, en, ja)
}
