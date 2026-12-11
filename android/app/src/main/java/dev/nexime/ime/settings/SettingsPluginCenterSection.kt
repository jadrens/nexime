package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.ui.res.stringResource

internal const val PREF_SHARED_PAGE_SIZE = "shared_panel_page_size"
internal const val PREF_SHARED_PANEL_LAYOUT = "shared_panel_layout"

internal fun bumpPluginEpochInPrefs(prefs: SharedPreferences): Long {
    val next = prefs.getLongCompat(NeximeInputMethodService.PREF_PLUGIN_EPOCH, 0L) + 1L
    prefs.edit().putLong(NeximeInputMethodService.PREF_PLUGIN_EPOCH, next).apply()
    return next
}

internal fun hasBundledSharedSettingsHtml(context: Context): Boolean = runCatching {
    context.assets.open("ui/settings.html").use { true }
}.getOrDefault(false)

/**
 * Shared cross-platform `@JavascriptInterface` registered as `window.NeximeNativeSettingsBridge`
 * so `assets/ui/settings.html` runs identically on Android, Linux, and Windows.
 */
@Keep
class NeximeAndroidSettingsJsBridge(
    private val context: Context?,
    private val prefs: SharedPreferences,
    private val pluginStore: PortablePluginStore,
    private val onStateMutatedOnMain: (() -> Unit)? = null
) {
    private val mainHandler: Handler? = runCatching { Looper.getMainLooper()?.let(::Handler) }.getOrNull()

    private fun notifyMutated() {
        bumpPluginEpochInPrefs(prefs)
        val cb = onStateMutatedOnMain ?: return
        val h = mainHandler
        if (h == null || Looper.myLooper() == Looper.getMainLooper()) cb() else h.post(cb)
    }

    private fun notifyCoreMutated() {
        val cb = onStateMutatedOnMain ?: return
        val h = mainHandler
        if (h == null || Looper.myLooper() == Looper.getMainLooper()) cb() else h.post(cb)
    }

    @Keep
    @JavascriptInterface
    fun getCoreSettingsJson(): String = runCatching {
        val schemaId = prefs.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
        val typoTolerant = prefs.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
        val tradChinese = prefs.getBoolean(NeximeInputMethodService.PREF_TRADITIONAL_CHINESE, false)
        val pageSize = prefs.getInt(PREF_SHARED_PAGE_SIZE, 6).coerceIn(3, 10)
        val layout = prefs.getString(PREF_SHARED_PANEL_LAYOUT, "horizontal") ?: "horizontal"
        val heightPct = prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
        val schemasArr = JSONArray().apply {
            for (s in ShuangpinDecoder.SCHEMAS.values) {
                val mappedType = when {
                    s.id == "chiboard" -> "chiboard"
                    s.type == SchemaType.QUANPIN -> "quanpin"
                    else -> "shuangpin"
                }
                put(JSONObject().apply {
                    put("id", s.id)
                    put("name", context?.getString(s.nameRes) ?: s.name)
                    put("shortName", context?.getString(s.shortNameRes) ?: s.shortName)
                    put("type", mappedType)
                    put("description", context?.getString(s.descriptionRes).orEmpty())
                })
            }
        }
        JSONObject().apply {
            put("ok", true)
            put("platform", "android")
            put("schemaId", schemaId)
            put("schemas", schemasArr)
            put("typoTolerant", typoTolerant)
            put("outputScript", if (tradChinese) "traditional" else "simplified")
            put("pageSize", pageSize)
            put("layout", layout)
            put("uiScale", (heightPct / 100.0).coerceIn(0.75, 1.5))
        }.toString()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_read_settings).orEmpty()).toString()
    }

    @Keep
    @JavascriptInterface
    fun saveCoreSettingsJson(json: String): String = runCatching {
        val obj = JSONObject(json)
        val editor = prefs.edit()
        if (obj.has("schemaId") && !obj.isNull("schemaId")) {
            val reqSchema = obj.optString("schemaId", "").trim()
            if (ShuangpinDecoder.SCHEMAS.containsKey(reqSchema)) {
                editor.putString(NeximeInputMethodService.PREF_SCHEMA_ID, reqSchema)
                if (reqSchema != "t9") {
                    editor.putString(NeximeInputMethodService.PREF_LAST_26KEY_SCHEMA_ID, reqSchema)
                }
            }
        }
        if (obj.has("typoTolerant") && !obj.isNull("typoTolerant")) {
            editor.putBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, obj.optBoolean("typoTolerant", true))
        }
        if (obj.has("outputScript") && !obj.isNull("outputScript")) {
            val os = obj.optString("outputScript", "simplified").trim()
            if (os == "simplified" || os == "traditional") {
                editor.putBoolean(NeximeInputMethodService.PREF_TRADITIONAL_CHINESE, os == "traditional")
            }
        }
        if (obj.has("pageSize") && !obj.isNull("pageSize")) {
            editor.putInt(PREF_SHARED_PAGE_SIZE, obj.optInt("pageSize", 6).coerceIn(3, 10))
        }
        if (obj.has("layout") && !obj.isNull("layout")) {
            val l = obj.optString("layout", "horizontal")
            if (l == "horizontal" || l == "vertical" || l == "grid") {
                editor.putString(PREF_SHARED_PANEL_LAYOUT, l)
            }
        }
        if (obj.has("uiScale") && !obj.isNull("uiScale")) {
            val scale = obj.optDouble("uiScale", 1.0)
            if (scale.isFinite()) {
                val pct = (scale * 100.0).roundToInt().coerceIn(75, 130)
                editor.putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, pct)
            }
        }
        editor.apply()
        notifyCoreMutated()
        getCoreSettingsJson()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_save_settings).orEmpty()).toString()
    }

    @Keep
    @JavascriptInterface
    fun getPluginsJson(): String = runCatching {
        val list = pluginStore.discoverPlugins(context)
        val arr = JSONArray().apply {
            for (p in list) {
                put(p.toJson().apply {
                    if (p.fileName.isNotEmpty()) put("filePath", p.fileName)
                    put("reloadCount", 0)
                    put("hooks", JSONArray().put("translators"))
                })
            }
        }
        JSONObject().apply {
            put("ok", true)
            put("platform", "android")
            put("totalHotReloads", prefs.getLongCompat(NeximeInputMethodService.PREF_PLUGIN_EPOCH, 0L))
            put("plugins", arr)
        }.toString()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_load_the_plugin_list).orEmpty()).toString()
    }

    @Keep
    @JavascriptInterface
    fun setPluginEnabled(pluginId: String, enabled: Boolean): String = runCatching {
        pluginStore.setPluginEnabled(pluginId, enabled)
        notifyMutated()
        JSONObject().put("ok", true).put("enabled", enabled).toString()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_update_the_plugin).orEmpty()).toString()
    }

    @Keep
    @JavascriptInterface
    fun savePluginSettingsJson(pluginId: String, valuesJson: String): String = runCatching {
        val schema = pluginStore.discoverPlugins(context).find { it.id == pluginId }?.settingsSchema.orEmpty()
        val saved = pluginStore.savePluginSettingsJson(pluginId, valuesJson, schema)
        notifyMutated()
        JSONObject().apply {
            put("ok", true)
            put("values", JSONObject().apply { saved.values.forEach { (k, v) -> put(k, v) } })
        }.toString()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_save_plugin_settings).orEmpty()).toString()
    }

    @Keep
    @JavascriptInterface
    fun installPluginJs(fileName: String, code: String): String {
        val res = pluginStore.installPluginJs(fileName, code)
        return res.fold(
            onSuccess = { desc ->
                notifyMutated()
                JSONObject().put("ok", true).put("plugin", desc.toJson()).toString()
            },
            onFailure = { err ->
                JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_install_the_plugin).orEmpty()).toString()
            }
        )
    }

    @Keep
    @JavascriptInterface
    fun removePlugin(pluginId: String): String = runCatching {
        val removed = pluginStore.removeUserPlugin(pluginId)
        if (removed) notifyMutated()
        JSONObject().put("ok", true).put("removed", removed).toString()
    }.getOrElse { err ->
        JSONObject().put("ok", false).put("error", err.message ?: context?.getString(R.string.settings_couldn_t_remove_the_plugin).orEmpty()).toString()
    }
}

@Composable
internal fun CrossPlatformPluginCenterCard() {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val prefs = remember(context) {
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
    }
    val pluginStore = remember(context) { PortablePluginStore(context.applicationContext ?: context) }

    var plugins by remember { mutableStateOf<List<PortablePluginDescriptor>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showSharedWindow by remember { mutableStateOf(false) }
    var expandedPluginId by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf("") }
    var isImportingJs by remember { mutableStateOf(false) }

    LaunchedEffect(refreshTick) {
        plugins = withContext(Dispatchers.IO) { pluginStore.discoverPlugins(context) }
    }

    val jsDocumentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null || isImportingJs) return@rememberLauncherForActivityResult
        isImportingJs = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = resolvePickedJsName(context, uri)
                    val code = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val bytes = stream.readBytes()
                        require(bytes.size <= PortablePluginStore.MAX_PLUGIN_BYTES) { context.getString(R.string.settings_plugin_script_exceeds_the_2_mb) }
                        bytes.toString(Charsets.UTF_8)
                    } ?: error(context.getString(R.string.settings_couldn_t_read_the_selected_plugin))
                    pluginStore.installPluginJs(fileName, code).getOrThrow()
                }
            }
            isImportingJs = false
            outcome.fold(
                onSuccess = { desc ->
                    bumpPluginEpochInPrefs(prefs)
                    statusMessage = context.getString(R.string.settings_imported_plugin_1_s_2_s, desc.name, desc.id)
                    expandedPluginId = desc.id
                    refreshTick++
                    Toast.makeText(context, statusMessage, Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    statusMessage = context.getString(R.string.settings_couldn_t_import_1_s, err.message ?: context.getString(R.string.settings_invalid_script))
                }
            )
        }
    }

    if (showSharedWindow) {
        NeximeSharedSettingsDialog(
            prefs = prefs,
            pluginStore = pluginStore,
            onDismiss = {
                showSharedWindow = false
                refreshTick++
            },
            onMutated = { refreshTick++ }
        )
    }

    Gm3SectionCard(
        title = stringResource(R.string.settings_cross_platform_plugins_shared_settings),
        icon = NeximeIcons.AppsGrid,
        defaultExpanded = false
    ) {
        Text(
            text = stringResource(R.string.settings_portable_js_and_nexplugin_js_plugins),
            color = cs.onSurfaceVariant,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { showSharedWindow = true },
                modifier = Modifier.weight(1.15f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Icon(imageVector = NeximeIcons.Globe, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(5.dp))
                Text(stringResource(R.string.settings_open_shared_settings), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            FilledTonalButton(
                onClick = {
                    jsDocumentPicker.launch(
                        arrayOf("application/javascript", "text/javascript", "text/plain", "*/*")
                    )
                },
                enabled = !isImportingJs,
                modifier = Modifier.weight(0.95f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Icon(imageVector = NeximeIcons.UploadImport, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(5.dp))
                Text(if (isImportingJs) stringResource(R.string.settings_importing_2) else stringResource(R.string.settings_import_a_js_plugin), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }

        if (statusMessage.isNotEmpty()) {
            Text(
                text = statusMessage,
                color = if (statusMessage.startsWith(stringResource(R.string.settings_import_failed))) cs.error else cs.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }

        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.settings_installed_plugins_1_d_2_d, plugins.count { it.enabled }, plugins.size),
                color = cs.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.settings_manage_with_the_plugins_command),
                color = cs.onSurfaceVariant,
                fontSize = 11.sp
            )
        }

        if (plugins.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_no_plugins_loaded_use_the_button),
                color = cs.onSurfaceVariant,
                fontSize = 12.sp
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                plugins.forEach { plugin ->
                    NativePortablePluginItem(
                        plugin = plugin,
                        expanded = expandedPluginId == plugin.id,
                        onToggleExpand = {
                            expandedPluginId = if (expandedPluginId == plugin.id) null else plugin.id
                        },
                        onToggleEnabled = { nextEnabled ->
                            scope.launch {
                                withContext(Dispatchers.IO) { pluginStore.setPluginEnabled(plugin.id, nextEnabled) }
                                bumpPluginEpochInPrefs(prefs)
                                refreshTick++
                            }
                        },
                        onSaveValues = { updatedMap ->
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    pluginStore.savePluginSettings(plugin.id, updatedMap, plugin.settingsSchema)
                                }
                                bumpPluginEpochInPrefs(prefs)
                                statusMessage = context.getString(R.string.settings_saved_and_applied_settings_for_1, plugin.name)
                                refreshTick++
                            }
                        },
                        onRemoveUserPlugin = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { pluginStore.removeUserPlugin(plugin.id) }
                                if (ok) {
                                    bumpPluginEpochInPrefs(prefs)
                                    statusMessage = context.getString(R.string.settings_removed_plugin_1_s, plugin.name)
                                    if (expandedPluginId == plugin.id) expandedPluginId = null
                                    refreshTick++
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun NativePortablePluginItem(
    plugin: PortablePluginDescriptor,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSaveValues: (Map<String, Any>) -> Unit,
    onRemoveUserPlugin: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val drafts = remember(plugin.id, plugin.settingsValues) {
        mutableStateMapOf<String, Any>().apply { putAll(plugin.settingsValues) }
    }
    var revealedSecrets by remember(plugin.id) { mutableStateOf(setOf<String>()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surfaceVariant.copy(alpha = 0.55f))
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingsLeadingIcon(NeximeIcons.AppsGrid)
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = plugin.name,
                        color = cs.onSurface,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (plugin.origin == "user") cs.primaryContainer else cs.secondaryContainer)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (plugin.origin == "user") stringResource(R.string.settings_external_v1_s, plugin.version) else stringResource(R.string.settings_built_in_v1_s, plugin.version),
                            color = if (plugin.origin == "user") cs.onPrimaryContainer else cs.onSecondaryContainer,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (plugin.description.isNotEmpty()) {
                    Text(
                        text = plugin.description,
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (plugin.triggers.isNotEmpty()) {
                    Row(
                        modifier = Modifier.padding(top = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        plugin.triggers.take(5).forEach { trig ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(cs.surface)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(text = trig, color = cs.primary, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
            Switch(checked = plugin.enabled, onCheckedChange = onToggleEnabled)
        }

        if (plugin.settingsSchema.isNotEmpty() || plugin.origin == "user") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (plugin.settingsSchema.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = onToggleExpand,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = if (expanded) NeximeIcons.ChevronUp else NeximeIcons.TuneSliders,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (expanded) stringResource(R.string.settings_hide_plugin_settings) else stringResource(R.string.settings_settings_1_d, plugin.settingsSchema.size),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
                if (plugin.origin == "user") {
                    OutlinedButton(onClick = onRemoveUserPlugin, shape = RoundedCornerShape(16.dp)) {
                        Icon(
                            imageVector = NeximeIcons.DeleteTrash,
                            contentDescription = stringResource(R.string.settings_remove_plugin_1_s, plugin.name),
                            tint = cs.error,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.settings_remove), color = cs.error, fontSize = 11.5.sp)
                    }
                }
            }
        }

        if (expanded && plugin.settingsSchema.isNotEmpty()) {
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                plugin.settingsSchema.forEach { field ->
                    val currentVal = drafts[field.key] ?: field.defaultValue
                    when (field.type) {
                        "boolean" -> {
                            Gm3SwitchRow(
                                title = field.label,
                                icon = NeximeIcons.TuneSliders,
                                subtitle = field.description.ifEmpty { null },
                                checked = currentVal as? Boolean ?: false,
                                onCheckedChange = { next ->
                                    drafts[field.key] = next
                                    onSaveValues(drafts.toMap())
                                }
                            )
                        }
                        "select" -> {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                SettingsEntryLabel(NeximeIcons.SelectMultiple, field.label)
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    field.options.forEach { opt ->
                                        Gm3PresetChip(
                                            label = opt.label,
                                            active = currentVal.toString() == opt.value,
                                            onClick = {
                                                drafts[field.key] = opt.value
                                                onSaveValues(drafts.toMap())
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        "number" -> {
                            val numVal = (currentVal as? Number)?.toFloat()
                                ?: currentVal.toString().toFloatOrNull() ?: 0f
                            val minV = field.min?.toFloat()
                            val maxV = field.max?.toFloat()
                            if (minV != null && maxV != null && maxV > minV) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        SettingsEntryLabel(NeximeIcons.TuneSliders, field.label)
                                        Text(currentVal.toString(), color = cs.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Slider(
                                        value = numVal.coerceIn(minV, maxV),
                                        onValueChange = { v ->
                                            val stepped = if ((field.step ?: 1.0) >= 1.0) v.roundToInt() else ((v * 100).roundToInt() / 100.0)
                                            drafts[field.key] = stepped
                                        },
                                        onValueChangeFinished = { onSaveValues(drafts.toMap()) },
                                        valueRange = minV..maxV
                                    )
                                }
                            } else {
                                OutlinedTextField(
                                    value = currentVal.toString(),
                                    onValueChange = { txt -> drafts[field.key] = txt.toDoubleOrNull() ?: 0.0 },
                                    label = { Text(field.label, fontSize = 11.5.sp) },
                                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        "color" -> {
                            val hexStr = currentVal.toString().ifBlank { "#2f65f5" }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(parseColorHexSafe(hexStr, cs.primary))
                                        .border(1.dp, cs.outlineVariant, CircleShape)
                                )
                                OutlinedTextField(
                                    value = hexStr,
                                    onValueChange = { drafts[field.key] = it },
                                    label = { Text(field.label, fontSize = 11.5.sp) },
                                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                                    placeholder = { Text(stringResource(R.string.settings_2f65f5), fontSize = 12.sp) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        "secret", "textarea", "string" -> {
                            val isSecret = field.type == "secret"
                            val isArea = field.type == "textarea"
                            val visible = !isSecret || field.key in revealedSecrets
                            OutlinedTextField(
                                value = currentVal.toString(),
                                onValueChange = { drafts[field.key] = it },
                                label = { Text(field.label, fontSize = 11.5.sp) },
                                leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                                placeholder = if (field.placeholder.isNotEmpty()) ({ Text(field.placeholder, fontSize = 12.sp) }) else null,
                                supportingText = if (!isArea && field.description.isNotEmpty()) ({ Text(field.description, fontSize = 10.5.sp) }) else null,
                                singleLine = !isArea,
                                minLines = if (isArea) 2 else 1,
                                maxLines = if (isArea) 4 else 1,
                                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = if (isSecret) ({
                                    Text(
                                        text = if (visible) stringResource(R.string.settings_hide) else stringResource(R.string.settings_show),
                                        color = cs.primary,
                                        fontSize = 11.5.sp,
                                        modifier = Modifier.clickable {
                                            revealedSecrets = if (visible) revealedSecrets - field.key else revealedSecrets + field.key
                                        }.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }) else null,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        else -> {
                            OutlinedTextField(
                                value = currentVal.toString(),
                                onValueChange = { drafts[field.key] = it },
                                label = { Text(field.label, fontSize = 11.5.sp) },
                                leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                Button(
                    onClick = { onSaveValues(drafts.toMap()) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Icon(imageVector = NeximeIcons.CheckDone, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(stringResource(R.string.settings_save_plugin_settings), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun NeximeSharedSettingsDialog(
    prefs: SharedPreferences,
    pluginStore: PortablePluginStore,
    onDismiss: () -> Unit,
    onMutated: () -> Unit
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val webChooserLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        cb?.onReceiveValue(if (uri != null) arrayOf(uri) else emptyArray())
    }
    val bridge = remember(context, prefs, pluginStore) {
        NeximeAndroidSettingsJsBridge(context, prefs, pluginStore, onMutated)
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileCallback?.onReceiveValue(emptyArray())
            pendingFileCallback = null
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("NeximeNativeSettingsBridge")
                    wv.webChromeClient = null
                    wv.webViewClient = WebViewClient()
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize().systemBarsPadding(), color = cs.background) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().background(cs.surface).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(imageVector = NeximeIcons.Globe, contentDescription = null, tint = cs.primary, modifier = Modifier.size(20.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_nexime_shared_settings), color = cs.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text(stringResource(R.string.settings_shared_settings_and_plugins_for_linux), color = cs.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
                    }
                    FilledTonalButton(onClick = onDismiss, shape = RoundedCornerShape(18.dp)) {
                        Icon(imageVector = NeximeIcons.CloseX, contentDescription = stringResource(R.string.settings_close), modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.settings_back_to_app_settings), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = true
                            settings.allowContentAccess = true
                            settings.allowFileAccessFromFileURLs = false
                            settings.allowUniversalAccessFromFileURLs = false
                            webViewClient = WebViewClient()
                            webChromeClient = object : WebChromeClient() {
                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?
                                ): Boolean {
                                    pendingFileCallback?.onReceiveValue(emptyArray())
                                    pendingFileCallback = filePathCallback
                                    webChooserLauncher.launch(arrayOf("application/javascript", "text/javascript", "text/plain", "*/*"))
                                    return true
                                }
                            }
                            addJavascriptInterface(bridge, "NeximeNativeSettingsBridge")
                            if (hasBundledSharedSettingsHtml(ctx)) {
                                loadUrl("file:///android_asset/ui/settings.html")
                            } else {
                                loadDataWithBaseURL("https://settings.nexime.local/", sharedSettingsFallbackHtml(context), "text/html", "UTF-8", null)
                            }
                            webViewRef = this
                        }
                    }
                )
            }
        }
    }
}

private fun resolvePickedJsName(context: Context, uri: Uri): String {
    val queried = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
            } else null
        }
    }.getOrNull()
    return PortablePluginStore.sanitizeJsFileName(queried ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported_plugin.nexplugin.js")
}

private fun parseColorHexSafe(hex: String, fallback: Color): Color {
    val clean = hex.trim().removePrefix("#")
    val rgb = if (clean.length == 6) clean.toLongOrNull(16) else null
    return if (rgb != null) Color(0xFF000000L or rgb) else fallback
}

private fun sharedSettingsFallbackHtml(context: Context): String {
    fun html(@androidx.annotation.StringRes res: Int) = android.text.TextUtils.htmlEncode(context.getString(res))
    fun js(@androidx.annotation.StringRes res: Int) = JSONObject.quote(context.getString(res)).replace("<", "\\u003c")
    return """
<!doctype html><html lang="${androidx.core.os.ConfigurationCompat.getLocales(context.resources.configuration)[0]?.toLanguageTag().orEmpty()}"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>${html(R.string.settings_nexime_shared_settings_and_plugins)}</title>
<style>
  body { margin:0; padding:16px; background:#0f141c; color:#e5eaf3; font-family:system-ui,sans-serif; }
  .card { background:#18202c; border:1px solid #2b3648; border-radius:14px; padding:14px; margin-bottom:14px; }
  h3 { margin:0 0 10px; font-size:15px; color:#8ab4f8; }
  .row { display:flex; align-items:center; justify-content:space-between; gap:10px; margin:8px 0; }
  select, input[type="text"], textarea { width:100%; box-sizing:border-box; background:#101620; color:#e5eaf3; border:1px solid #334155; border-radius:8px; padding:8px; }
  button { background:#2f65f5; color:#fff; border:0; border-radius:8px; padding:8px 12px; font-weight:600; cursor:pointer; }
  button.danger { background:#b91c1c; }
  .muted { color:#94a3b8; font-size:12px; }
</style></head><body>
  <div class="card"><h3>${html(R.string.settings_input_settings_android)}</h3>
    <div class="row"><span>${html(R.string.settings_shuangpin_full_pinyin_layout)}</span><select id="schemaSel"></select></div>
    <div class="row"><span>${html(R.string.settings_nearby_key_correction_2)}</span><input type="checkbox" id="typoChk"/></div>
    <button id="saveCoreBtn">${html(R.string.settings_save_input_settings)}</button></div>
  <div class="card"><h3>${html(R.string.settings_portable_plugins_nexplugin_js)}</h3><div id="pluginList" class="muted">${html(R.string.settings_loading_plugins)}</div></div>
  <div class="card"><h3>${html(R.string.settings_install_a_js_plugin_from_code)}</h3>
    <input type="text" id="jsName" value="custom.nexplugin.js" placeholder="${html(R.string.settings_filename_nexplugin_js)}"/>
    <textarea id="jsCode" rows="5" style="margin-top:8px" placeholder="${html(R.string.settings_paste_a_defineplugin_id_script)}"></textarea>
    <div style="margin-top:8px"><button id="installBtn">${html(R.string.settings_install_and_reload)}</button></div>
    <div id="msg" class="muted" style="margin-top:6px"></div></div>
<script>
  const B = window.NeximeNativeSettingsBridge;
  const esc = (s) => String(s ?? "").replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;","\"":"&quot;","'":"&#39;"}[c]));
  function render() {
    if (!B) return;
    const core = JSON.parse(B.getCoreSettingsJson());
    document.getElementById("schemaSel").innerHTML = (core.schemas||[]).map(s => '<option value="' + esc(s.id) + '" ' + (s.id===core.schemaId ? 'selected' : '') + '>' + esc(s.name) + '</option>').join("");
    document.getElementById("typoChk").checked = !!core.typoTolerant;
    const list = (JSON.parse(B.getPluginsJson()).plugins) || [];
    document.getElementById("pluginList").innerHTML = list.map(p =>
      '<div style="padding:8px 0;border-bottom:1px solid #263142">' +
      '<div class="row"><strong>' + esc(p.name) + ' <span class="muted">v' + esc(p.version) + ' (' + esc(p.origin) + ')</span></strong>' +
      '<input type="checkbox" ' + (p.enabled ? 'checked' : '') + ' onchange="window.toggleP(\'' + esc(p.id) + '\',this.checked)"/></div>' +
      '<div class="muted">' + esc(p.description) + ' ' + esc((p.triggers||[]).join(" ")) + '</div>' +
      (p.origin === "user" ? '<button class="danger" style="margin-top:6px" onclick="window.rmP(\'' + esc(p.id) + '\')">${html(R.string.settings_remove)}</button>' : '') +
      '</div>'
    ).join("") || ${js(R.string.settings_no_plugins)};
  }
  window.toggleP = (id, en) => { B.setPluginEnabled(id, en); render(); };
  window.rmP = (id) => { B.removePlugin(id); render(); };
  document.getElementById("saveCoreBtn").onclick = () => {
    B.saveCoreSettingsJson(JSON.stringify({ schemaId: document.getElementById("schemaSel").value, typoTolerant: document.getElementById("typoChk").checked }));
    document.getElementById("msg").textContent = ${js(R.string.settings_input_settings_saved)};
  };
  document.getElementById("installBtn").onclick = () => {
    const r = JSON.parse(B.installPluginJs(document.getElementById("jsName").value, document.getElementById("jsCode").value));
    document.getElementById("msg").textContent = r.ok ? ${js(R.string.settings_plugin_installed)} : ${js(R.string.settings_error_1_s)}.replace("%1${'$'}s", () => r.error);
    render();
  };
  render();
</script></body></html>
""".trimIndent()
}
