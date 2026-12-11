package dev.nexime.ime

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsKeyboardLayoutTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("layout-settings-test", Context.MODE_PRIVATE)

    @Test
    fun switchingBetweenChineseLayoutsPreservesTheLast26KeySchema() {
        assertEquals("microsoft", readKeyboardLayoutSelection(prefs).schema.id)

        readKeyboardLayoutSelection(prefs).withSchema("xiaohe").persist(prefs)
        readKeyboardLayoutSelection(prefs).withSchema("t9").persist(prefs)

        val selected = readKeyboardLayoutSelection(prefs)
        assertTrue(selected.uses(SchemaType.T9))
        assertEquals("xiaohe", prefs.getString(NeximeInputMethodService.PREF_LAST_26KEY_SCHEMA_ID, null))
    }

    @Test
    fun languageSelectionRetainsChineseSchemaAndHonorsJapaneseVisibility() {
        val chinese = readKeyboardLayoutSelection(prefs).withSchema("wubi86")
        chinese.persist(prefs)
        chinese.copy(language = NeximeInputLanguage.JAPANESE_HANDWRITING).persist(prefs)
        val handwriting = readKeyboardLayoutSelection(prefs)
        assertEquals(NeximeInputLanguage.JAPANESE_HANDWRITING, handwriting.language)
        assertEquals("wubi86", handwriting.schema.id)
        assertFalse(handwriting.uses(SchemaType.WUBI))

        prefs.edit().putBoolean(NeximeInputMethodService.PREF_HIDE_JAPANESE, true).apply()
        assertEquals(NeximeInputLanguage.CHINESE_HANDWRITING, readKeyboardLayoutSelection(prefs).language)
        chinese.persist(prefs)
        assertTrue(readKeyboardLayoutSelection(prefs).uses(SchemaType.WUBI))
    }

    @Test
    fun selectingEnglishPromotesItUsingTheExistingLanguageHistory() {
        val chinese = readKeyboardLayoutSelection(prefs)
        chinese.copy(language = NeximeInputLanguage.ENGLISH).persist(prefs)
        assertEquals(NeximeInputLanguage.ENGLISH, readKeyboardLayoutSelection(prefs).language)
        assertEquals("en,zh,ja", prefs.getString(NeximeInputMethodService.PREF_RECENT_INPUT_LANGUAGES, null))

        chinese.persist(prefs)
        assertEquals("zh,en,ja", prefs.getString(NeximeInputMethodService.PREF_RECENT_INPUT_LANGUAGES, null))
    }
}
