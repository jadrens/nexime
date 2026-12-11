package dev.nexime.ime

import android.app.Activity
import android.app.LocaleManager
import android.content.res.Configuration
import android.os.LocaleList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiLocaleTest {
    @Test
    fun changingAppLanguageKeepsSystemLanguageAndCanBeCleared() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val manager = activity.getSystemService(LocaleManager::class.java)!!
        val system = manager.systemLocales
        try {
            assertEquals(UiLanguage.SYSTEM, UiLocale.selected(activity))
            for (language in UiLanguage.entries.filterNot { it == UiLanguage.SYSTEM }) {
                UiLocale.select(activity, language)
                assertEquals(language.tag, manager.applicationLocales.toLanguageTags())
                assertEquals(language, UiLocale.selected(activity.applicationContext))
                assertEquals(system, manager.systemLocales)
            }
            UiLocale.select(activity, UiLanguage.SYSTEM)
            assertTrue(manager.applicationLocales.isEmpty)
            assertEquals(UiLanguage.SYSTEM, UiLocale.selected(activity))
        } finally {
            manager.applicationLocales = LocaleList.getEmptyLocaleList()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun imeReadsTheAppLocaleInsteadOfTheSystemLocale() {
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        val manager = activity.getSystemService(LocaleManager::class.java)!!
        manager.applicationLocales = LocaleList.forLanguageTags("ja")
        try {
            val controller = Robolectric.buildService(NeximeInputMethodService::class.java).create()
            try {
                assertEquals("句読点", controller.get().getString(R.string.keyboard_punctuation))
            } finally {
                controller.destroy()
            }
        } finally {
            manager.applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test
    fun languageTagsMatchTheirResourceCatalogs() {
        val context = Robolectric.buildActivity(Activity::class.java).get().applicationContext
        val expected = mapOf(
            UiLanguage.SIMPLIFIED_CHINESE to "界面语言",
            UiLanguage.TRADITIONAL_CHINESE to "介面語言",
            UiLanguage.ENGLISH to "UI language",
            UiLanguage.JAPANESE to "表示言語"
        )
        for ((language, title) in expected) {
            val localized = context.createConfigurationContext(Configuration().apply {
                setLocales(LocaleList.forLanguageTags(language.tag))
            })
            assertEquals(title, localized.getString(R.string.ui_language_title))
        }
    }
}
