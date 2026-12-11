package dev.nexime.ime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class PluginSettingOptionSpec(val label: String, val value: String) {
    fun toJson(): JSONObject = JSONObject().put("label", label).put("value", value)
    companion object {
        fun fromJson(obj: JSONObject): PluginSettingOptionSpec? {
            val value = obj.optString("value", "").takeIf { it.isNotEmpty() } ?: return null
            return PluginSettingOptionSpec(label = obj.optString("label", value).ifEmpty { value }, value = value)
        }
    }
}

data class PluginSettingFieldSpec(
    val key: String, val label: String, val type: String, val defaultValue: Any,
    val description: String = "", val group: String = "",
    val options: List<PluginSettingOptionSpec> = emptyList(),
    val min: Double? = null, val max: Double? = null, val step: Double? = null,
    val placeholder: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("label", label); put("type", type); put("default", defaultValue)
        if (description.isNotEmpty()) put("description", description)
        if (group.isNotEmpty()) put("group", group)
        if (options.isNotEmpty()) put("options", JSONArray().apply { options.forEach { put(it.toJson()) } })
        min?.let { put("min", it) }; max?.let { put("max", it) }; step?.let { put("step", it) }
        if (placeholder.isNotEmpty()) put("placeholder", placeholder)
    }

    companion object {
        val SUPPORTED_TYPES = setOf("boolean", "string", "secret", "number", "select", "textarea", "color")

        fun fromJson(obj: JSONObject): PluginSettingFieldSpec? {
            val key = obj.optString("key", "").trim().takeIf { it.isNotEmpty() } ?: return null
            val rawType = obj.optString("type", "string").trim().lowercase(Locale.ROOT)
            val type = if (rawType in SUPPORTED_TYPES) rawType else "string"
            val opts = buildList {
                val optArr = obj.optJSONArray("options") ?: return@buildList
                for (i in 0 until optArr.length()) optArr.optJSONObject(i)?.let(PluginSettingOptionSpec::fromJson)?.let(::add)
            }
            val rawDefault = obj.opt("default")
            val normalizedDefault: Any = when (type) {
                "boolean" -> when (rawDefault) {
                    is Boolean -> rawDefault; is String -> rawDefault.equals("true", ignoreCase = true)
                    is Number -> rawDefault.toInt() != 0; else -> false
                }
                "number" -> (rawDefault as? Number)?.toDouble() ?: (rawDefault as? String)?.toDoubleOrNull() ?: 0.0
                "select" -> rawDefault?.takeIf { it != JSONObject.NULL }?.toString().orEmpty().let { str ->
                    if (opts.isEmpty() || opts.any { it.value == str }) str else opts.first().value
                }
                "color" -> rawDefault?.takeIf { it != JSONObject.NULL }?.toString()?.ifBlank { "#2f65f5" } ?: "#2f65f5"
                else -> rawDefault?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()
            }
            return PluginSettingFieldSpec(
                key = key, label = obj.optString("label", key).ifEmpty { key }, type = type,
                defaultValue = normalizedDefault, description = obj.optString("description", ""),
                group = obj.optString("group", ""), options = opts,
                min = obj.optFiniteDouble("min"), max = obj.optFiniteDouble("max"),
                step = obj.optFiniteDouble("step"), placeholder = obj.optString("placeholder", "")
            )
        }
    }
}

data class PluginSettingsPanelSpec(val title: String = "", val html: String, val css: String = "") {
    fun toJson(): JSONObject = JSONObject().apply {
        if (title.isNotEmpty()) put("title", title)
        put("html", html)
        if (css.isNotEmpty()) put("css", css)
    }
    companion object {
        fun fromJson(obj: JSONObject): PluginSettingsPanelSpec? =
            obj.optString("html", "").takeIf { it.isNotEmpty() }?.let {
                PluginSettingsPanelSpec(obj.optString("title", ""), it, obj.optString("css", ""))
            }
    }
}

data class PortablePluginDescriptor(
    val id: String, val name: String, val version: String = "1.0.0",
    val description: String = "", val author: String = "",
    val origin: String = "builtin", val fileName: String = "",
    val triggers: List<String> = emptyList(), val platforms: List<String> = emptyList(),
    val defaultEnabled: Boolean = true, val enabled: Boolean = true,
    val settingsSchema: List<PluginSettingFieldSpec> = emptyList(),
    val settingsValues: Map<String, Any> = emptyMap(),
    val settingsPanel: PluginSettingsPanelSpec? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("version", version); put("description", description)
        if (author.isNotEmpty()) put("author", author)
        put("origin", origin)
        if (fileName.isNotEmpty()) put("fileName", fileName)
        put("triggers", JSONArray(triggers)); put("platforms", JSONArray(platforms))
        put("defaultEnabled", defaultEnabled); put("enabled", enabled)
        put("settingsSchema", JSONArray().apply { settingsSchema.forEach { put(it.toJson()) } })
        put("settingsValues", JSONObject().apply { settingsValues.forEach { (k, v) -> put(k, v) } })
        put("settingsPanel", settingsPanel?.toJson() ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(obj: JSONObject): PortablePluginDescriptor? {
            val id = obj.optString("id", "").trim().takeIf { it.isNotEmpty() } ?: return null
            val schemaArr = obj.optJSONArray("settingsSchema") ?: obj.optJSONArray("settings")
            val schema = buildList {
                if (schemaArr != null) {
                    for (i in 0 until schemaArr.length()) schemaArr.optJSONObject(i)?.let(PluginSettingFieldSpec::fromJson)?.let(::add)
                }
            }
            val rawValues = PortablePluginStore.jsonObjectToFlatMap(obj.optJSONObject("settingsValues"))
            val defaultEn = if (obj.has("defaultEnabled")) obj.optBoolean("defaultEnabled", true) else true
            val enabled = if (obj.has("enabled")) obj.optBoolean("enabled", defaultEn) else defaultEn
            return PortablePluginDescriptor(
                id = id, name = obj.optString("name", id).ifEmpty { id },
                version = obj.optString("version", "1.0.0").ifEmpty { "1.0.0" },
                description = obj.optString("description", ""), author = obj.optString("author", ""),
                origin = obj.optString("origin", "builtin").ifEmpty { "builtin" },
                fileName = obj.optString("fileName", ""),
                triggers = obj.optStringList("triggers"), platforms = obj.optStringList("platforms"),
                defaultEnabled = defaultEn, enabled = enabled, settingsSchema = schema,
                settingsValues = PortablePluginStore.resolveEffectiveValues(schema, rawValues),
                settingsPanel = obj.optJSONObject("settingsPanel")?.let(PluginSettingsPanelSpec::fromJson)
            )
        }
    }
}

data class UserPluginScript(val fileName: String, val pluginId: String, val code: String, val origin: String = "user")
data class StoredPluginEntry(val enabled: Boolean? = null, val fileName: String? = null, val values: Map<String, Any> = emptyMap())

/**
 * Manages portable `.js` / `.nexplugin.js` bundles in `File(context.filesDir, "plugins")`
 * and persists per-plugin `{ enabled, values }` in `plugins/plugin_settings.json`.
 */
class PortablePluginStore(val pluginsDir: File, private val context: Context? = null) {
    constructor(context: Context) : this(File(context.filesDir, "plugins"), context)

    internal class ValidationException(@androidx.annotation.StringRes val resourceId: Int, message: String?) :
        IllegalArgumentException(message)

    private fun validate(condition: Boolean, @androidx.annotation.StringRes messageRes: Int) {
        if (!condition) throw ValidationException(messageRes, context?.getString(messageRes))
    }

    private val ioLock = Any()
    val settingsFile: File get() = File(pluginsDir, SETTINGS_FILE_NAME)

    fun installPluginJs(fileName: String, code: String): Result<PortablePluginDescriptor> = runCatching {
        val trimmed = code.trim()
        validate(trimmed.isNotEmpty(), R.string.service_plugin_empty)
        validate(trimmed.toByteArray(Charsets.UTF_8).size <= MAX_PLUGIN_BYTES, R.string.service_plugin_too_large)
        validate(trimmed.contains("definePlugin") || trimmed.contains("__neximeRegisterPlugin"), R.string.service_plugin_entry_missing)
        val safeName = sanitizeJsFileName(fileName)
        val parsed = extractStaticPluginDescriptor(trimmed, safeName, origin = "user")
        val pluginId = parsed?.id ?: safeName.removeSuffix(".nexplugin.js").removeSuffix(".js")
        validate(pluginId.isNotBlank(), R.string.service_plugin_id_invalid)

        synchronized(ioLock) {
            pluginsDir.mkdirs()
            val states = readSettingsMapLocked().toMutableMap()
            val prevFile = states[pluginId]?.fileName
            if (!prevFile.isNullOrEmpty() && prevFile != safeName) File(pluginsDir, prevFile).delete()
            writeTextAtomically(File(pluginsDir, safeName), trimmed)
            val existing = states[pluginId]
            val mergedValues = resolveEffectiveValues(parsed?.settingsSchema.orEmpty(), existing?.values.orEmpty())
            val effectiveEnabled = existing?.enabled ?: (parsed?.defaultEnabled ?: true)
            states[pluginId] = StoredPluginEntry(effectiveEnabled, safeName, mergedValues)
            writeSettingsMapLocked(states)
            (parsed ?: PortablePluginDescriptor(id = pluginId, name = pluginId, origin = "user", fileName = safeName))
                .copy(enabled = effectiveEnabled, fileName = safeName, settingsValues = mergedValues)
        }
    }

    fun removeUserPlugin(pluginId: String): Boolean {
        val cleanId = pluginId.trim().takeIf { it.isNotEmpty() } ?: return false
        return synchronized(ioLock) {
            var removedFile = false
            val states = readSettingsMapLocked().toMutableMap()
            states[cleanId]?.fileName?.takeIf { it.isNotEmpty() }?.let { recorded ->
                if (File(pluginsDir, sanitizeJsFileName(recorded)).delete()) removedFile = true
            }
            for (file in pluginsDir.listFiles { f -> f.isFile && f.name.endsWith(".js") }.orEmpty()) {
                val src = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                val extractedId = extractStaticPluginDescriptor(src, file.name, "user")?.id
                val stem = file.name.removeSuffix(".nexplugin.js").removeSuffix(".js")
                if ((extractedId == cleanId || stem == cleanId) && file.delete()) removedFile = true
            }
            val removedState = states.remove(cleanId) != null
            if (removedState) writeSettingsMapLocked(states)
            removedFile || removedState
        }
    }

    fun listUserPluginScripts(): List<UserPluginScript> = synchronized(ioLock) { loadScriptsFromDir(pluginsDir, "user") }

    fun listBundledPluginScripts(context: Context?): List<UserPluginScript> {
        val assetNames = runCatching { context?.assets?.list("plugins")?.toList().orEmpty() }
            .getOrDefault(emptyList()).filter { it.endsWith(".js") }.sorted()
        if (assetNames.isNotEmpty() && context != null) {
            return assetNames.mapNotNull { name ->
                runCatching {
                    val code = context.assets.open("plugins/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val id = extractStaticPluginDescriptor(code, name, "builtin")?.id
                        ?: name.removeSuffix(".nexplugin.js").removeSuffix(".js")
                    UserPluginScript(name, id, code, "builtin")
                }.getOrNull()
            }
        }
        val dir = listOf(
            File("src/main/assets/plugins"),
            File("app/src/main/assets/plugins"),
            File("android/app/src/main/assets/plugins")
        ).firstOrNull { it.isDirectory } ?: return emptyList()
        return loadScriptsFromDir(dir, "builtin")
    }

    private fun loadScriptsFromDir(dir: File, origin: String): List<UserPluginScript> {
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".js") && f.length() in 1..MAX_PLUGIN_BYTES.toLong() }
            ?.sortedBy { it.name }.orEmpty().mapNotNull { file ->
                runCatching {
                    val code = file.readText(Charsets.UTF_8)
                    val id = extractStaticPluginDescriptor(code, file.name, origin)?.id
                        ?: file.name.removeSuffix(".nexplugin.js").removeSuffix(".js")
                    UserPluginScript(file.name, id, code, origin)
                }.getOrNull()
            }
    }

    fun getAllStoredStates(): Map<String, StoredPluginEntry> = synchronized(ioLock) { readSettingsMapLocked() }

    fun setPluginEnabled(pluginId: String, enabled: Boolean): StoredPluginEntry = synchronized(ioLock) {
        val cleanId = pluginId.trim().also { validate(it.isNotEmpty(), R.string.service_plugin_id_missing) }
        val states = readSettingsMapLocked().toMutableMap()
        val updated = (states[cleanId] ?: StoredPluginEntry()).copy(enabled = enabled)
        states[cleanId] = updated
        writeSettingsMapLocked(states)
        updated
    }

    fun savePluginSettings(
        pluginId: String,
        values: Map<String, Any>,
        schema: List<PluginSettingFieldSpec> = emptyList()
    ): StoredPluginEntry = synchronized(ioLock) {
        val cleanId = pluginId.trim().also { validate(it.isNotEmpty(), R.string.service_plugin_id_missing) }
        val states = readSettingsMapLocked().toMutableMap()
        val prev = states[cleanId] ?: StoredPluginEntry()
        val merged = LinkedHashMap<String, Any>(prev.values).apply { putAll(values) }
        val normalized = if (schema.isNotEmpty()) resolveEffectiveValues(schema, merged) else merged
        val updated = prev.copy(values = normalized)
        states[cleanId] = updated
        writeSettingsMapLocked(states)
        updated
    }

    fun savePluginSettingsJson(
        pluginId: String,
        valuesJson: String,
        schema: List<PluginSettingFieldSpec> = emptyList()
    ): StoredPluginEntry {
        val obj = if (valuesJson.isBlank()) JSONObject() else JSONObject(valuesJson)
        return savePluginSettings(pluginId, jsonObjectToFlatMap(obj), schema)
    }

    fun buildRuntimeStateJson(): String = synchronized(ioLock) {
        serializeStates(readSettingsMapLocked(), includeFileName = false).toString()
    }

    fun discoverPlugins(context: Context?): List<PortablePluginDescriptor> {
        val states = getAllStoredStates()
        val combined = LinkedHashMap<String, PortablePluginDescriptor>()
        for (script in listBundledPluginScripts(context) + listUserPluginScripts()) {
            val base = extractStaticPluginDescriptor(script.code, script.fileName, script.origin)
                ?: PortablePluginDescriptor(script.pluginId, script.pluginId, origin = script.origin, fileName = script.fileName)
            val saved = states[base.id]
            combined[base.id] = base.copy(
                origin = script.origin, fileName = script.fileName,
                enabled = saved?.enabled ?: base.defaultEnabled,
                settingsValues = resolveEffectiveValues(base.settingsSchema, saved?.values.orEmpty())
            )
        }
        return combined.values.toList()
    }

    private fun readSettingsMapLocked(): Map<String, StoredPluginEntry> {
        if (!settingsFile.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(settingsFile.readText(Charsets.UTF_8))
            val out = LinkedHashMap<String, StoredPluginEntry>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val item = root.optJSONObject(id) ?: continue
                val enabled = if (item.has("enabled") && !item.isNull("enabled")) item.optBoolean("enabled") else null
                val fileName = item.optString("fileName", "").takeIf { it.isNotEmpty() }
                out[id] = StoredPluginEntry(enabled, fileName, jsonObjectToFlatMap(item.optJSONObject("values")))
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun writeSettingsMapLocked(states: Map<String, StoredPluginEntry>) {
        pluginsDir.mkdirs()
        writeTextAtomically(settingsFile, serializeStates(states, includeFileName = true).toString(2))
    }

    private fun serializeStates(states: Map<String, StoredPluginEntry>, includeFileName: Boolean): JSONObject =
        JSONObject().apply {
            for ((id, entry) in states) {
                put(id, JSONObject().apply {
                    entry.enabled?.let { put("enabled", it) }
                    if (includeFileName) entry.fileName?.takeIf { it.isNotEmpty() }?.let { put("fileName", it) }
                    put("values", JSONObject().apply { entry.values.forEach { (k, v) -> put(k, v) } })
                })
            }
        }

    companion object {
        const val SETTINGS_FILE_NAME = "plugin_settings.json"
        const val MAX_PLUGIN_BYTES = 2 * 1024 * 1024
        private val SKIP_VALUE = Any()

        fun sanitizeJsFileName(rawName: String): String {
            val leaf = rawName.replace('\\', '/').substringAfterLast('/').trim()
            val cleaned = leaf.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_')
            val base = cleaned.ifEmpty { "user_plugin_${System.currentTimeMillis()}.nexplugin.js" }
            return if (base.endsWith(".js", ignoreCase = true)) base else "$base.js"
        }

        fun resolveEffectiveValues(
            schema: List<PluginSettingFieldSpec>,
            savedValues: Map<String, Any>
        ): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            for (field in schema) out[field.key] = coerceFieldValue(field, savedValues[field.key])
            for ((k, v) in savedValues) if (!out.containsKey(k)) out[k] = v
            return out
        }

        private fun coerceFieldValue(field: PluginSettingFieldSpec, raw: Any?): Any {
            if (raw == null || raw == JSONObject.NULL) return field.defaultValue
            return when (field.type) {
                "boolean" -> when (raw) {
                    is Boolean -> raw
                    is String -> raw.equals("true", ignoreCase = true)
                    is Number -> raw.toInt() != 0
                    else -> field.defaultValue
                }
                "number" -> {
                    val num = (raw as? Number)?.toDouble()
                        ?: (raw as? String)?.toDoubleOrNull()
                        ?: (field.defaultValue as? Number)?.toDouble() ?: 0.0
                    val clamped = field.max?.let { (field.min?.let(num::coerceAtLeast) ?: num).coerceAtMost(it) }
                        ?: (field.min?.let(num::coerceAtLeast) ?: num)
                    if (clamped % 1.0 == 0.0 && clamped in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) clamped.toInt() else clamped
                }
                "select" -> raw.toString().let { s ->
                    if (field.options.isEmpty() || field.options.any { it.value == s }) s else field.defaultValue
                }
                else -> raw.toString()
            }
        }

        fun jsonObjectToFlatMap(obj: JSONObject?): Map<String, Any> {
            if (obj == null) return emptyMap()
            val out = LinkedHashMap<String, Any>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                when (val v = obj.opt(k)) {
                    null, JSONObject.NULL -> Unit
                    is Boolean, is Int, is Long, is Double, is String -> out[k] = v
                    is Number -> out[k] = v.toDouble()
                }
            }
            return out
        }

        private fun writeTextAtomically(target: File, content: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }

        fun extractStaticPluginDescriptor(
            code: String,
            fileName: String = "",
            origin: String = "builtin"
        ): PortablePluginDescriptor? = runCatching {
            val match = Regex("""(?:(?:NeximeSdk|globalThis)\s*\.\s*)?(?:definePlugin|__neximeRegisterPlugin|register)\s*\(\s*(?=\{)""").find(code)
                ?: return null
            val reader = JsMetadataReader(code, match.range.last + 1)
            reader.skipWs()
            val obj = reader.readObject() ?: return null
            obj.put("origin", origin)
            if (fileName.isNotEmpty()) obj.put("fileName", fileName)
            PortablePluginDescriptor.fromJson(obj)
        }.getOrNull()

        private class JsMetadataReader(private val src: String, private var pos: Int) {
            private fun peekIs(ch: Char): Boolean = pos < src.length && src[pos] == ch

            fun skipWs() {
                while (pos < src.length) {
                    val c = src[pos]
                    if (c.isWhitespace()) pos++
                    else if (c == '/' && pos + 1 < src.length && src[pos + 1] == '/') {
                        pos += 2; while (pos < src.length && src[pos] != '\n') pos++
                    } else if (c == '/' && pos + 1 < src.length && src[pos + 1] == '*') {
                        pos += 2
                        while (pos + 1 < src.length && !(src[pos] == '*' && src[pos + 1] == '/')) pos++
                        pos = (pos + 2).coerceAtMost(src.length)
                    } else break
                }
            }

            fun readObject(): JSONObject? {
                if (!peekIs('{')) return null
                pos++
                val obj = JSONObject()
                while (pos < src.length) {
                    skipWs()
                    if (peekIs('}')) { pos++; return obj }
                    if (peekIs(',')) { pos++; continue }
                    if (src.startsWith("...", pos)) { skipExpr(); continue }
                    if (src.startsWith("async", pos) && pos + 5 < src.length && src[pos + 5].isWhitespace()) {
                        pos += 5; skipWs()
                    }
                    val key = readKey() ?: run { skipExpr(); continue }
                    skipWs()
                    if (!peekIs(':')) { skipExpr(); continue }
                    pos++
                    val v = readValue()
                    if (v !== SKIP_VALUE && v != null) obj.put(key, v)
                    skipWs()
                    if (peekIs(',')) pos++
                }
                return obj
            }

            private fun readArray(): JSONArray {
                pos++
                val arr = JSONArray()
                while (pos < src.length) {
                    skipWs()
                    if (peekIs(']')) { pos++; return arr }
                    if (peekIs(',')) { pos++; continue }
                    val v = readValue()
                    if (v !== SKIP_VALUE && v != null) arr.put(v)
                    skipWs()
                    if (peekIs(',')) pos++
                }
                return arr
            }

            private fun readKey(): String? {
                if (pos >= src.length) return null
                val c = src[pos]
                if (c == '"' || c == '\'' || c == '`') return readQuoted(c)
                if (c.isLetter() || c == '_' || c == '$') {
                    val s = pos
                    while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '$')) pos++
                    return src.substring(s, pos)
                }
                return null
            }

            private fun readValue(): Any? {
                skipWs()
                if (pos >= src.length) return SKIP_VALUE
                val c = src[pos]
                return when {
                    c == '{' -> readObject() ?: SKIP_VALUE
                    c == '[' -> readArray()
                    c == '"' || c == '\'' || c == '`' -> {
                        val s = readQuoted(c); skipWs()
                        if (pos < src.length && (src[pos] == '+' || src[pos] == '.')) { skipExpr(); SKIP_VALUE } else s
                    }
                    c == '-' || c.isDigit() -> {
                        val s = pos; if (peekIs('-')) pos++
                        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
                        val tok = src.substring(s, pos)
                        val n = tok.toDoubleOrNull() ?: return SKIP_VALUE
                        if (!tok.contains('.') && n in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) n.toInt() else n
                    }
                    c.isLetter() || c == '_' || c == '$' -> {
                        val s = pos
                        while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '$')) pos++
                        val w = src.substring(s, pos); skipWs()
                        if (pos < src.length && (src[pos] == '(' || src[pos] == '=' || src[pos] == '.')) { skipExpr(); SKIP_VALUE }
                        else when (w) {
                            "true" -> true; "false" -> false; "null", "undefined" -> JSONObject.NULL
                            else -> { skipExpr(); SKIP_VALUE }
                        }
                    }
                    else -> { skipExpr(); SKIP_VALUE }
                }
            }

            private fun readQuoted(quote: Char): String {
                pos++
                val sb = StringBuilder()
                while (pos < src.length) {
                    val ch = src[pos++]
                    if (ch == quote) break
                    if (ch == '\\' && pos < src.length) {
                        when (val esc = src[pos++]) {
                            'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= src.length) {
                                src.substring(pos, pos + 4).toIntOrNull(16)?.let { sb.append(it.toChar()); pos += 4 } ?: sb.append('u')
                            }
                            else -> sb.append(esc)
                        }
                    } else sb.append(ch)
                }
                return sb.toString()
            }

            private fun skipExpr() {
                var depth = 0
                while (pos < src.length) {
                    skipWs()
                    if (pos >= src.length) break
                    val c = src[pos]
                    if (depth == 0 && (c == ',' || c == '}' || c == ']')) break
                    when (c) {
                        '"', '\'', '`' -> readQuoted(c)
                        '(', '{', '[' -> { depth++; pos++ }
                        ')', '}', ']' -> { depth = (depth - 1).coerceAtLeast(0); pos++ }
                        else -> pos++
                    }
                }
            }
        }
    }
}

private fun JSONObject.optFiniteDouble(key: String): Double? =
    if (!has(key) || isNull(key)) null else optDouble(key, Double.NaN).takeIf { it.isFinite() }

private fun JSONObject.optStringList(key: String): List<String> = buildList {
    val arr = optJSONArray(key) ?: return@buildList
    for (i in 0 until arr.length()) arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let(::add)
}
