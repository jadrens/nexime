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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

@Composable
internal fun SettingsActivity.rememberPersonalDictionaryMigration(
    host: SettingsHostState,
    mode: PersonalDictionaryMigration.ImportMode
): @Composable () -> Unit {
    val backup = mode == PersonalDictionaryMigration.ImportMode.BACKUP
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
                if (!backup) NeximeAssetInstaller.ensureBundledAssetsExtracted(applicationContext)
                val input = checkNotNull(resolver.openInputStream(uri)) { host.activity.getString(R.string.settings_couldn_t_read_the_selected_file) }
                val result = PersonalDictionaryMigration.import(
                    input, resolveDisplayFileName(uri), host.sqliteTarget, host.userDictTarget, host.activity, mode
                )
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
                    val count = snapshot.outputStream().use { PersonalDictionaryMigration.export(host.userDictTarget, it, host.activity) }
                    val output = checkNotNull(resolver.openOutputStream(uri, "wt")) { host.activity.getString(R.string.settings_couldn_t_write_to_the_selected) }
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
        if (!backup) {
            Text(stringResource(R.string.settings_personal_dictionary_migration),
                fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Text(
            stringResource(if (backup) R.string.settings_dictionary_backup_detail else R.string.settings_import_personal_words_txt_rime_scel),
            color = colors.onSurfaceVariant,
            fontSize = 12.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { importer.launch(arrayOf("*/*")) }, enabled = !host.isDictBusy) {
                Text(stringResource(if (backup) R.string.settings_restore_dictionary_backup else R.string.settings_import_words))
            }
            if (backup) {
                OutlinedButton(onClick = { exporter.launch(PersonalDictionaryMigration.BACKUP_FILE_NAME) }, enabled = !host.isDictBusy) {
                    Text(stringResource(R.string.settings_export_backup))
                }
            }
        }
        val status = when {
            pending -> stringResource(R.string.settings_working_2)
            error != null -> stringResource(R.string.settings_could_not_complete_the_operation_1, error)
            result != null -> stringResource(R.string.settings_personal_dictionary_import_result, result.format, result.imported, result.skipped)
            count != null -> pluralStringResource(R.plurals.settings_personal_dictionary_backup_exported, count, count)
            else -> ""
        }
        if (status.isNotEmpty()) Text(status, color = if (error != null) colors.error else colors.primary, fontSize = 12.sp)
    }
}
