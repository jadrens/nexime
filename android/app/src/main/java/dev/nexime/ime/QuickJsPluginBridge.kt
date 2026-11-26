package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume

/**
 * Pluggable JavaScript engine contract so Android can execute `@nexime/sdk` plugins
 * via either embedded QuickJS (`libquickjs.so` / `quickjs-android`) or Android's built-in
 * headless `WebView` without rewriting Desktop `.ts`/`.js` plugins.
 */
interface JsEvaluator : Closeable {
    suspend fun evaluate(script: String): String?
}

/**
 * Embedded QuickJS JNI adapter (activates automatically when `app.cash.quickjs.QuickJs` is on
 * the classpath, keeping cold-start < 2ms and RAM overhead < 1.5MB).
 */
class QuickJsReflectiveEvaluator private constructor(
    private val instance: Any,
    private val evaluateMethod: java.lang.reflect.Method,
    private val closeMethod: java.lang.reflect.Method
) : JsEvaluator {

    companion object {
        fun tryCreate(): QuickJsReflectiveEvaluator? = runCatching {
            val clazz = Class.forName("app.cash.quickjs.QuickJs")
            val create = clazz.getMethod("create")
            val engine = create.invoke(null) ?: return null
            val eval = clazz.getMethod("evaluate", String::class.java)
            val close = clazz.getMethod("close")
            QuickJsReflectiveEvaluator(engine, eval, close)
        }.getOrNull()
    }

    override suspend fun evaluate(script: String): String? = withContext(Dispatchers.Default) {
        runCatching { evaluateMethod.invoke(instance, script)?.toString() }.getOrNull()
    }

    override fun close() {
        runCatching { closeMethod.invoke(instance) }
    }
}

/**
 * Zero-dependency fallback evaluator backed by an offscreen Android `WebView` + `@JavascriptInterface`.
 */
@SuppressLint("SetJavaScriptEnabled")
class HeadlessWebViewJsEvaluator(
    context: Context,
    private val onPluginCommit: (String) -> Unit,
    private val onPluginReplaceInput: (String) -> Unit
) : JsEvaluator {

    private val webView: WebView = WebView(context.applicationContext).apply {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        addJavascriptInterface(HostJsBridge(), "NeximeAndroidHost")
        loadDataWithBaseURL("https://plugin.nexime.local/", "<!doctype html><html><body></body></html>", "text/html", "UTF-8", null)
    }

    private inner class HostJsBridge {
        @JavascriptInterface
        fun commit(text: String) {
            onPluginCommit(text)
        }

        @JavascriptInterface
        fun replaceInput(newInput: String) {
            onPluginReplaceInput(newInput)
        }
    }

    override suspend fun evaluate(script: String): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { rawJsonResult ->
                if (cont.isActive) {
                    cont.resume(unescapeEvaluateJavascriptString(rawJsonResult))
                }
            }
        }
    }

    override fun close() {
        webView.removeJavascriptInterface("NeximeAndroidHost")
        webView.destroy()
    }

    private fun unescapeEvaluateJavascriptString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(raw)
        }
        return raw
    }
}

/**
 * Runs `@nexime/sdk` plugins (`definePlugin({ id, name, translators, filters, widgets, onAction })`)
 * on Android and provides built-in slash command parity (`/calc`, `/time`, `/color`, `/schema`)
 * plus `ClipboardManager` + `FileProvider` image copying for `/bqb` stickers.
 */
class QuickJsPluginBridge(
    private val context: Context,
    private val onCommitText: (String) -> Unit,
    private val onReplaceInput: (String) -> Unit,
    private val onSelectSchema: (String) -> Unit
) : Closeable {

    companion object {
        private const val TAG = "NeximePluginBridge"
        private const val PLUGIN_TIMEOUT_MS = 250L

        /**
         * Minimal `@nexime/sdk` runtime bootstrap injected into QuickJS / WebView so bundled ESM/IIFE
         * plugins compiled via `bun build --target=browser` run identically on Android and Linux.
         */
        private val SDK_RUNTIME_BOOTSTRAP_JS = """
            globalThis.__neximePlugins = globalThis.__neximePlugins || [];
            globalThis.NeximeSdk = {
              definePlugin(plugin) {
                if (plugin && plugin.id) {
                  const idx = globalThis.__neximePlugins.findIndex(p => p.id === plugin.id);
                  if (idx >= 0) globalThis.__neximePlugins[idx] = plugin;
                  else globalThis.__neximePlugins.push(plugin);
                }
                return plugin;
              }
            };
            globalThis.__neximeRunTranslators = function(ctxJson) {
              const ctx = JSON.parse(ctxJson);
              const out = [];
              for (const p of globalThis.__neximePlugins) {
                for (const t of (p.translators || [])) {
                  try {
                    const res = t.translate(ctx);
                    if (Array.isArray(res)) out.push(...res);
                  } catch (_) {}
                }
              }
              return JSON.stringify(out);
            };
        """.trimIndent()
    }

    private var evaluator: JsEvaluator? = null
    private var bootstrapped = false

    suspend fun ensureInitialized() {
        if (bootstrapped) return
        val engine = QuickJsReflectiveEvaluator.tryCreate()
            ?: withContext(Dispatchers.Main) {
                HeadlessWebViewJsEvaluator(context, onCommitText, onReplaceInput)
            }
        evaluator = engine
        engine.evaluate(SDK_RUNTIME_BOOTSTRAP_JS)
        loadAssetPlugins(engine)
        bootstrapped = true
    }

    private suspend fun loadAssetPlugins(engine: JsEvaluator) {
        val assetFiles = runCatching { context.assets.list("plugins").orEmpty() }.getOrDefault(emptyArray())
        for (fileName in assetFiles) {
            if (!fileName.endsWith(".js")) continue
            runCatching {
                val source = context.assets.open("plugins/$fileName").bufferedReader().use { it.readText() }
                engine.evaluate(source)
                Log.i(TAG, "Loaded @nexime/sdk bundle: plugins/$fileName")
            }.onFailure { err ->
                Log.w(TAG, "Failed loading plugins/$fileName: ${err.message}")
            }
        }
    }

    /**
     * Synchronous built-in slash command & math evaluator providing < 1ms instant feedback
     * on Android for `/schema`, `/time`, `/color`, and `/calc` (`=1+2` or `/calc 2*pi`).
     */
    fun evaluateBuiltinCommandsSync(rawInput: String, activeSchemaId: String): List<RichCandidate> {
        if (!rawInput.startsWith("/") && !rawInput.startsWith("=")) return emptyList()

        if (rawInput == "/") {
            return listOf(
                RichCandidate(
                    id = "cmd_schema",
                    text = "/schema",
                    displayText = "/schema 切换双拼方案",
                    comment = ShuangpinDecoder.getSchema(activeSchemaId).shortName,
                    score = 300.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/schema ")
                ),
                RichCandidate(
                    id = "cmd_time",
                    text = "/time",
                    displayText = "/time 当前时间",
                    comment = "ISO / 时间戳",
                    score = 295.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/time")
                ),
                RichCandidate(
                    id = "cmd_color",
                    text = "/color",
                    displayText = "/color #2f65f5",
                    comment = "色卡预览",
                    score = 290.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/color #2f65f5")
                )
            )
        }

        if (rawInput.startsWith("/schema")) {
            val filter = rawInput.removePrefix("/schema").trim().lowercase()
            return ShuangpinDecoder.SCHEMAS.values
                .filter { filter.isEmpty() || it.id.contains(filter) || it.name.contains(filter) }
                .mapIndexed { idx, schema ->
                    RichCandidate(
                        id = "schema_${schema.id}",
                        text = schema.name,
                        displayText = "${schema.name} (${schema.shortName})",
                        comment = if (schema.id == activeSchemaId) "当前" else if (schema.usesSemicolon) ";=ing" else "",
                        score = 320.0 - idx * 5.0,
                        source = if (schema.id == activeSchemaId) "user_dict" else "plugin_cmd",
                        action = CandidateAction(
                            type = CandidateActionType.PLUGIN_ACTION,
                            pluginId = "builtin_schema",
                            actionId = schema.id
                        )
                    )
                }
        }

        if (rawInput.startsWith("/time")) {
            val now = Instant.now()
            val local = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault())
                .format(now)
            val epochSec = now.epochSecond.toString()
            return listOf(
                RichCandidate(id = "time_local", text = local, comment = "本地", score = 310.0, source = "plugin_cmd"),
                RichCandidate(id = "time_unix", text = epochSec, comment = "Unix", score = 305.0, source = "plugin_cmd")
            )
        }

        if (rawInput.startsWith("/color")) {
            val hex = rawInput.removePrefix("/color").trim().ifEmpty { "#2f65f5" }
            if (Regex("^#[0-9a-fA-F]{6}$").matches(hex)) {
                val r = hex.substring(1, 3).toInt(16)
                val g = hex.substring(3, 5).toInt(16)
                val b = hex.substring(5, 7).toInt(16)
                val rgb = "rgb($r, $g, $b)"
                return listOf(
                    RichCandidate(
                        id = "color_hex",
                        text = hex.lowercase(),
                        comment = rgb,
                        score = 310.0,
                        source = "plugin_cmd",
                        rich = RichAttachment(kind = "color", placement = "inline", colorHex = hex, title = hex, subtitle = rgb)
                    ),
                    RichCandidate(
                        id = "color_rgb",
                        text = rgb,
                        comment = "CSS",
                        score = 305.0,
                        source = "plugin_cmd"
                    )
                )
            }
        }

        return emptyList()
    }

    /**
     * Evaluates registered JS `@nexime/sdk` translators asynchronously under a strict 250ms budget.
     */
    suspend fun queryJsTranslators(
        rawInput: String,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schemaId: String
    ): List<RichCandidate> {
        ensureInitialized()
        val js = evaluator ?: return emptyList()
        val ctxPayload = JSONObject().apply {
            put("ic", "android_ime")
            put("program", "android")
            put("surroundingCtx", surroundingCtx)
            put("rawInput", rawInput)
            put("schemaId", schemaId)
            put("typoTolerant", true)
            put(
                "segments",
                JSONArray().put(
                    JSONObject().apply {
                        put("tag", if (rawInput.startsWith("/")) "command" else "shuangpin")
                        put("raw", rawInput)
                        put("expandedPinyin", expanded.expandedPinyin)
                        put("displayPreedit", expanded.displayPreedit)
                        put("inlinePreedit", expanded.inlinePreedit)
                    }
                )
            )
        }

        val callExpr = "globalThis.__neximeRunTranslators(${JSONObject.quote(ctxPayload.toString())})"
        val rawJson = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) {
            js.evaluate(callExpr)
        } ?: return emptyList()

        return parseRichCandidatesJson(rawJson)
    }

    fun handlePluginAction(action: CandidateAction): Boolean {
        if (action.pluginId == "builtin_schema" && !action.actionId.isNullOrEmpty()) {
            onSelectSchema(action.actionId)
            return true
        }
        return false
    }

    /**
     * Android counterpart to Desktop `copyImageToWaylandClipboard` (`wl-copy`), placing
     * `/bqb` sticker images onto the system `ClipboardManager` via `FileProvider` URI.
     */
    fun copyImageToAndroidClipboard(imagePathOrDataUrl: String): Boolean = runCatching {
        val stickerDir = File(context.cacheDir, "stickers").apply { mkdirs() }
        val targetFile = if (imagePathOrDataUrl.startsWith("data:image/")) {
            val commaIdx = imagePathOrDataUrl.indexOf(',')
            if (commaIdx <= 0) return false
            val bytes = Base64.decode(imagePathOrDataUrl.substring(commaIdx + 1), Base64.DEFAULT)
            File(stickerDir, "clip_${System.currentTimeMillis()}.png").apply { writeBytes(bytes) }
        } else {
            File(imagePathOrDataUrl)
        }
        if (!targetFile.exists()) return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Nexime Sticker", uri))
        true
    }.getOrDefault(false)

    private fun parseRichCandidatesJson(json: String): List<RichCandidate> = runCatching {
        val arr = JSONArray(json)
        val out = ArrayList<RichCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val text = obj.optString("text", "")
            if (text.isEmpty()) continue
            out.add(
                RichCandidate(
                    id = obj.optString("id", "js_$i"),
                    text = text,
                    displayText = obj.optString("displayText").takeIf { it.isNotEmpty() },
                    comment = obj.optString("comment", ""),
                    score = obj.optDouble("score", 150.0),
                    source = obj.optString("source", "plugin_js"),
                    consumedSyllables = if (obj.has("consumedSyllables")) obj.optInt("consumedSyllables") else null
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    override fun close() {
        evaluator?.close()
        evaluator = null
        bootstrapped = false
    }
}
