package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonalDictionaryMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private val userFile get() = File(folder.root, "user.sqlite")
    private val baseFile get() = File(folder.root, "missing-base.sqlite")

    @Test
    fun textOrdersDelimitersAndEncoding() = runBlocking(Dispatchers.IO) {
        val text = """
            # Plain, Baidu and QQ styles
            你好	ni hao	11
            ni'hao 你好,23
            wo'men 我们 31
            10,我的,wo de
            hǎo 好 9
            你
            1	2	3
        """.trimIndent()
        val summary = import(text.toByteArray(charset("GB18030")), "dictionary.txt")
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_txt_word_list, "GB18030"), summary.format)
        assertEquals(5, summary.imported)
        assertEquals(2, summary.skipped)
        assertEquals(
            listOf("hao:好:9", "ni:你:150", "nihao:你好:23", "wode:我的:10", "women:我们:31"),
            words()
        )
    }

    @Test
    fun rimeYamlAndUserDb() = runBlocking(Dispatchers.IO) {
        val yaml = "---\nname: personal_pinyin\ncolumns: [code, text, weight]\n...\nni hao\t你好\t45\n"
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_rime_yaml), import(yaml.toByteArray(), "personal.dict.yaml").format)
        val noCode = "---\nname: subset\ncolumns: [text, weight]\n...\n你\t72\n"
        assertEquals(1, import(noCode.toByteArray(), "subset.dict.yaml").imported)
        val db = "# Rime user dictionary\nwo men\t我们\tc=12 d=0.5 t=3\nni hao\t你好\tc=-1 d=0 t=0\n"
        val summary = import(db.toByteArray(), "user.txt")
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_rime_user_db), summary.format)
        assertEquals(1, summary.imported)
        assertEquals(1, summary.skipped)
        assertEquals(listOf("ni:你:72", "nihao:你好:45", "women:我们:12"), words())
    }

    @Test
    fun scelFromHeaderAndLittleEndianRecords() = runBlocking(Dispatchers.IO) {
        val data = ByteBuffer.allocate(0x2628 + 16).order(ByteOrder.LITTLE_ENDIAN)
        data.put(byteArrayOf(0x40, 0x15, 0, 0, 0x44, 0x43, 0x53, 0x01))
        data.position(0x1544)
        data.putShort(0).putShort(4).put("ni".toByteArray(Charsets.UTF_16LE))
        data.putShort(1).putShort(6).put("hao".toByteArray(Charsets.UTF_16LE))
        data.position(0x2628)
        data.putShort(1).putShort(4).putShort(0).putShort(1)
        data.putShort(4).put("你好".toByteArray(Charsets.UTF_16LE)).putShort(0)
        val summary = import(data.array(), "unknown.bin")
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_scel_dictionary), summary.format)
        assertEquals(1, summary.imported)
        assertEquals(listOf("nihao:你好:100"), words())
    }

    @Test
    fun gboardZipAndTsvPreserveWordsAndShortcuts() = runBlocking(Dispatchers.IO) {
        val text = "# Gboard Dictionary version:1\n\t你好\tzh-CN\nhw\tHello world\ten-US\nzz\t我们\tzh-CN\n"
        val zipped = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("dictionary.txt"))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val summary = import(zipped, "dictionary.zip")
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_gboard_zip), summary.format)
        assertEquals(3, summary.imported)
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_gboard_tsv), import(text.toByteArray(), "list.tsv").format)
        assertEquals(listOf("nihao:你好:500", "women:我们:500"), words())
        assertEquals(
            listOf("hw:Hello world", "zz:我们"),
            rows(userFile, "SELECT shortcut || ':' || expansion FROM user_shortcuts ORDER BY shortcut")
        )
        assertEquals(listOf("Hello world"), rows(userFile, "SELECT word FROM en_user_words"))
    }

    @Test
    fun aospExportRetainsFrequencyAndShortcut() = runBlocking(Dispatchers.IO) {
        val text = "dictionary=main:en\n word=你好;frequency=61;locale=zh_CN;shortcut=a\n word=Nexime,f=42\n"
        val summary = import(text.toByteArray(), "words.txt")
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_aosp), summary.format)
        assertEquals(2, summary.imported)
        assertEquals(listOf("nihao:你好:61"), words())
        assertEquals(listOf("a"), rows(userFile, "SELECT shortcut FROM user_shortcuts"))
        assertEquals(listOf("42"), rows(userFile, "SELECT freq FROM en_user_words"))
    }

    @Test
    fun backupRoundTripMergeAndRollback() = runBlocking(Dispatchers.IO) {
        AndroidUserDict(userFile).use { dictionary ->
            val db = checkNotNull(dictionary.acquireDatabase(forWrite = true))
            try {
                ensureChineseUserBigramSchema(db)
                db.execSQL("INSERT INTO user_words VALUES ('nihao','你好',123,111)")
                db.execSQL("INSERT INTO user_bigrams VALUES ('你好','世界',11,222)")
                db.execSQL("INSERT INTO en_user_words VALUES ('NexIME','nexime',3,1,333)")
                db.execSQL("INSERT INTO en_user_bigrams VALUES ('hello','World',12,444)")
                db.execSQL("INSERT INTO user_shortcuts VALUES ('sig','Hello, \"friend\"','en',555)")
                db.execSQL("INSERT INTO blocked_words VALUES ('spam',666)")
            } finally {
                db.releaseReference()
            }
        }
        val original = backup(userFile)
        val restoredFile = File(folder.root, "restored.sqlite")
        val summary = import(original, "renamed.txt", restoredFile)
        assertEquals(org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.service_dict_backup_format), summary.format)
        assertEquals(6, summary.imported)
        assertNull(summary.error)
        assertArrayEquals(original, backup(restoredFile))
        import(original, "backup.nexime-dict", restoredFile)
        assertArrayEquals(original, backup(restoredFile))

        SQLiteDatabase.openDatabase(restoredFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE user_words SET hits = 456, updated_at = 1000")
            db.execSQL("UPDATE user_shortcuts SET expansion = 'local', updated_at = 1000")
        }
        val afterLocalLearning = backup(restoredFile)
        import(original, "backup.nexime-dict", restoredFile)
        assertArrayEquals(afterLocalLearning, backup(restoredFile))
        val incomplete = original.toString(Charsets.UTF_8).substringBefore("[\"end\",").toByteArray()
        val emptyFile = File(folder.root, "empty.sqlite")
        assertNotNull(import(incomplete, "bad.nexime-dict", emptyFile).error)
        assertEquals(emptyList<String>(), rows(emptyFile, "SELECT word FROM user_words"))
        val unknownVersion = original.toString(Charsets.UTF_8).replaceFirst("\t1\n", "\t99\n").toByteArray()
        assertNotNull(import(unknownVersion, "unknown.nexime-dict", emptyFile).error)
    }

    @Test
    fun backupAndWordImportAreSeparateActions() = runBlocking(Dispatchers.IO) {
        val text = "你好\tni hao\t3\n".toByteArray()
        assertNotNull(import(text, "words.txt", mode = PersonalDictionaryMigration.ImportMode.BACKUP).error)
        assertEquals(1, import(text, "words.txt", mode = PersonalDictionaryMigration.ImportMode.WORDS).imported)
        val backup = backup(userFile)
        assertNotNull(import(backup, "renamed.txt", mode = PersonalDictionaryMigration.ImportMode.WORDS).error)
        val restoredFile = File(folder.root, "separate-restore.sqlite")
        assertNull(import(backup, "renamed.txt", target = restoredFile, mode = PersonalDictionaryMigration.ImportMode.BACKUP).error)
        assertArrayEquals(backup, backup(restoredFile))
    }

    private fun import(
        bytes: ByteArray,
        fileName: String,
        target: File = userFile,
        mode: PersonalDictionaryMigration.ImportMode = PersonalDictionaryMigration.ImportMode.AUTO
    ) = PersonalDictionaryMigration.import(
        bytes.inputStream(), fileName, baseFile, target, org.robolectric.RuntimeEnvironment.getApplication(), mode
    )

    private fun backup(file: File): ByteArray =
        ByteArrayOutputStream().also { PersonalDictionaryMigration.export(file, it, org.robolectric.RuntimeEnvironment.getApplication()) }.toByteArray()

    private fun words() =
        rows(userFile, "SELECT py || ':' || word || ':' || hits FROM user_words ORDER BY py, word")

    private fun rows(file: File, query: String): List<String> =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(query, null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        }
}
