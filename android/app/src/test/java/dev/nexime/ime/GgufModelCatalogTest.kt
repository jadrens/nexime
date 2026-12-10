package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class GgufModelCatalogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyGguf(dir: File, name: String): File {
        val f = File(dir, name)
        RandomAccessFile(f, "rw").use { raf ->
            raf.setLength(SettingsActivity.MIN_VALID_GGUF_BYTES + 1024L)
        }
        return f
    }

    @Test
    fun scanInstalledModels_tracksDistinctPresetsAndSelectedState() {
        val dir = tempFolder.newFolder("models")
        val p1 = GgufModelCatalog.PRESETS[0]
        val p2 = GgufModelCatalog.PRESETS[1]
        val cb = GgufModelCatalog.PRESETS[2]

        createDummyGguf(dir, p1.targetFileName)
        createDummyGguf(dir, p2.targetFileName)
        createDummyGguf(dir, cb.targetFileName)
        // Small invalid/temp files must be ignored
        File(dir, "partial.gguf.downloading").writeText("tmp")
        File(dir, "tiny.gguf").writeText("GGUF")

        val snap = GgufModelCatalog.scanInstalledModels(
            modelsDir = dir,
            selectedMainFileName = p2.targetFileName,
            selectedChiboardFileName = cb.targetFileName
        )

        assertEquals(3, snap.models.size)
        assertEquals(p2.targetFileName, snap.activeMainModel?.fileName)
        assertEquals(cb.targetFileName, snap.activeChiboardModel?.fileName)
        assertTrue(snap.models.first { it.fileName == p2.targetFileName }.isSelectedForSlot)
        assertTrue(!snap.models.first { it.fileName == p1.targetFileName }.isSelectedForSlot)
    }

    @Test
    fun resolveEffectiveModelFile_fallsBackToLegacyWhenNoPreferenceSet() {
        val dir = tempFolder.newFolder("models_legacy")
        createDummyGguf(dir, GgufModelCatalog.LEGACY_MAIN_FILE_NAME)

        val resolved = GgufModelCatalog.resolveEffectiveModelFile(
            modelsDir = dir,
            slot = GgufModelSlot.PINYIN_MAIN,
            preferredFileName = null
        )
        assertNotNull(resolved)
        assertEquals(GgufModelCatalog.LEGACY_MAIN_FILE_NAME, resolved?.name)
        assertNull(
            GgufModelCatalog.resolveEffectiveModelFile(
                modelsDir = dir,
                slot = GgufModelSlot.CHIBOARD,
                preferredFileName = null
            )
        )
    }

    @Test
    fun bundledV2IsDefaultAndExplicitLegacyModelStillWins() {
        val dir = tempFolder.newFolder("models_bundled")
        val bundled = createDummyGguf(dir, GgufModelCatalog.BUNDLED_V2_FILE_NAME)
        val legacy = createDummyGguf(dir, GgufModelCatalog.LEGACY_MAIN_FILE_NAME)
        createDummyGguf(dir, GgufModelCatalog.PRESETS.first().targetFileName)

        assertEquals(bundled, GgufModelCatalog.resolveEffectiveModelFile(dir, GgufModelSlot.PINYIN_MAIN, null))
        assertEquals(legacy, GgufModelCatalog.resolveEffectiveModelFile(dir, GgufModelSlot.PINYIN_MAIN, legacy.name))
        assertEquals(
            "imported-${bundled.name}",
            GgufModelCatalog.sanitizeGgufFileName(bundled.name, GgufModelSlot.PINYIN_MAIN)
        )
    }

    @Test
    fun sanitizeGgufFileName_preservesReadableNameAndBlocksTraversal() {
        assertEquals(
            "my_custom_qwen.gguf",
            GgufModelCatalog.sanitizeGgufFileName("../downloads/my custom qwen.gguf?token=1", GgufModelSlot.PINYIN_MAIN)
        )
        assertEquals(
            "custom_model.gguf",
            GgufModelCatalog.sanitizeGgufFileName("custom_model", GgufModelSlot.PINYIN_MAIN)
        )
        assertEquals(
            GgufModelCatalog.LEGACY_CHIBOARD_FILE_NAME,
            GgufModelCatalog.sanitizeGgufFileName("   ", GgufModelSlot.CHIBOARD)
        )
    }
}
