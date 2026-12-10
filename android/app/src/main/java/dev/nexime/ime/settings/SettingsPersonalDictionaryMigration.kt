package dev.nexime.ime

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsActivity.rememberPersonalDictionaryMigration(host: SettingsHostState): @Composable () -> Unit {
    var importResult by remember { mutableStateOf<PersonalDictionaryMigration.Result?>(null) }
    var exportCount by remember { mutableStateOf<Int?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(false) }
    val resolver = contentResolver

    fun runMigration(operation: suspend () -> Unit) {
        if (host.isDictBusy) return
        importResult = null
        exportCount = null
        failure = null
        host.isDictBusy = true
        pending = true
        host.scope.launch {
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = e.localizedMessage ?: e.javaClass.simpleName
            } finally {
                host.isDictBusy = false
                pending = false
            }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runMigration {
            importResult = withContext(Dispatchers.IO) {
                NeximeAssetInstaller.ensureBundledAssetsExtracted(applicationContext)
                val input = checkNotNull(resolver.openInputStream(uri)) { "Unable to read the selected file" }
                val result = PersonalDictionaryMigration.import(input, resolveDisplayFileName(uri), host.sqliteTarget, host.userDictTarget)
                if (result.imported > 0 && result.error == null) {
                    val epoch = PREF_SHORTCUTS_EPOCH
                    host.prefs.edit().putLong(epoch, host.prefs.getLongCompat(epoch, 0L) + 1L).apply()
                }
                result
            }
            host.refreshDictCountsSuspend()
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) runMigration {
            exportCount = withContext(Dispatchers.IO) {
                val snapshot = File.createTempFile("personal-dict-", ".backup", cacheDir)
                try {
                    val count = snapshot.outputStream().use { PersonalDictionaryMigration.export(host.userDictTarget, it) }
                    val output = checkNotNull(resolver.openOutputStream(uri, "wt")) { "Unable to write the selected file" }
                    output.use { target -> snapshot.inputStream().use { it.copyTo(target) } }
                    count
                } finally {
                    snapshot.delete()
                }
            }
        }
    }

    return {
        val result = importResult
        val count = exportCount
        val error = failure ?: result?.error
        val colors = MaterialTheme.colorScheme
        Text(tr("个人词库迁移", "Personal dictionary migration", "個人辞書の移行"),
            fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Text(
            tr(
                "导入其他输入法的个人词条（TXT、Rime、SCEL、Gboard），或恢复 NexIME 备份。备份含学习词频、词语联想、快捷短语和屏蔽词，请妥善保管。",
                "Import personal words (TXT, Rime, SCEL, Gboard) or restore a NexIME backup. Backups contain learned words and predictions, shortcuts, and blocked words. Keep them private.",
                "個人辞書（TXT、Rime、SCEL、Gboard）の読み込みや NexIME バックアップの復元ができます。バックアップには学習データ、ショートカット、非表示の単語が含まれます。"
            ),
            color = colors.onSurfaceVariant,
            fontSize = 12.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { importer.launch(arrayOf("*/*")) }, enabled = !host.isDictBusy) {
                Text(tr("导入个人词库", "Import words", "読み込む"))
            }
            OutlinedButton(onClick = { exporter.launch(PersonalDictionaryMigration.BACKUP_FILE_NAME) }, enabled = !host.isDictBusy) {
                Text(tr("导出备份", "Export backup", "書き出す"))
            }
        }
        val status = when {
            pending -> tr("处理中…", "Working…", "処理中…")
            error != null -> tr("操作失败：$error", "Could not complete the operation: $error", "処理に失敗しました：$error")
            result != null -> tr(
                "${result.format}：已导入 ${result.imported} 条，跳过 ${result.skipped} 条。",
                "${result.format}: ${result.imported} imported, ${result.skipped} skipped.",
                "${result.format}：${result.imported} 件読み込み、${result.skipped} 件スキップ。"
            )
            count != null -> tr("已导出备份：$count 条记录。", "Backup exported: $count records.", "バックアップを書き出しました：$count 件。")
            else -> ""
        }
        if (status.isNotEmpty()) Text(status, color = if (error != null) colors.error else colors.primary, fontSize = 12.sp)
    }
}
