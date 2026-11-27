package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.E
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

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
 *
 * Confines `QuickJs.create()`, `evaluate()`, and `close()` to a single dedicated daemon thread
 * because QuickJS `JSRuntime`/`JSContext` is single-threaded and validates C stack bounds
 * against the creator thread.
 */
class QuickJsReflectiveEvaluator private constructor(
    private val instance: Any,
    private val evaluateMethod: java.lang.reflect.Method,
    private val closeMethod: java.lang.reflect.Method,
    private val executor: ExecutorService,
    private val dispatcher: ExecutorCoroutineDispatcher,
    private val engineThread: Thread
) : JsEvaluator {

    private val closed = AtomicBoolean(false)

    companion object {
        fun tryCreate(): QuickJsReflectiveEvaluator? {
            val clazz = runCatching { Class.forName("app.cash.quickjs.QuickJs") }.getOrNull()
                ?: return null
            var capturedThread: Thread? = null
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "nexime-quickjs").apply {
                    isDaemon = true
                    capturedThread = this
                }
            }
            return try {
                val created = executor.submit<Triple<Any, java.lang.reflect.Method, java.lang.reflect.Method>?> {
                    val create = clazz.getMethod("create")
                    val engine = create.invoke(null) ?: return@submit null
                    val eval = clazz.getMethod("evaluate", String::class.java)
                    val close = clazz.getMethod("close")
                    Triple(engine, eval, close)
                }.get()
                val ownerThread = capturedThread
                if (created == null || ownerThread == null) {
                    executor.shutdown()
                    null
                } else {
                    QuickJsReflectiveEvaluator(
                        instance = created.first,
                        evaluateMethod = created.second,
                        closeMethod = created.third,
                        executor = executor,
                        dispatcher = executor.asCoroutineDispatcher(),
                        engineThread = ownerThread
                    )
                }
            } catch (_: Throwable) {
                executor.shutdown()
                null
            }
        }
    }

    override suspend fun evaluate(script: String): String? {
        if (closed.get()) return null
        return runCatching {
            withContext(dispatcher) {
                if (closed.get()) return@withContext null
                runCatching { evaluateMethod.invoke(instance, script)?.toString() }.getOrNull()
            }
        }.getOrNull()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closeTask = Runnable {
            try {
                runCatching { closeMethod.invoke(instance) }
            } finally {
                runCatching { dispatcher.close() }
                executor.shutdown()
            }
        }
        if (Thread.currentThread() === engineThread) {
            closeTask.run()
        } else {
            runCatching { executor.execute(closeTask) }.onFailure {
                runCatching { dispatcher.close() }
                executor.shutdown()
            }
        }
    }
}

/**
 * Zero-dependency fallback evaluator backed by an offscreen Android `WebView` + `@JavascriptInterface`.
 * All `WebView` operations are strictly enforced on `Looper.getMainLooper()`.
 */
@Keep
@SuppressLint("SetJavaScriptEnabled")
class HeadlessWebViewJsEvaluator(
    context: Context,
    private val onPluginCommit: (String) -> Unit,
    private val onPluginReplaceInput: (String) -> Unit
) : JsEvaluator {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val pageReady = CompletableDeferred<Unit>()

    private val webView: WebView

    init {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "HeadlessWebViewJsEvaluator must be instantiated on the Main thread"
        }
        webView = WebView(context.applicationContext ?: context).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.domStorageEnabled = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady.complete(Unit)
                }
            }
            addJavascriptInterface(HostJsBridge(), "NeximeAndroidHost")
            loadDataWithBaseURL(
                "https://plugin.nexime.local/",
                "<!doctype html><html><body></body></html>",
                "text/html",
                "UTF-8",
                null
            )
        }
    }

    @Keep
    inner class HostJsBridge {
        @Keep
        @JavascriptInterface
        fun commit(text: String) {
            if (closed.get()) return
            mainHandler.post {
                if (!closed.get()) {
                    onPluginCommit(text)
                }
            }
        }

        @Keep
        @JavascriptInterface
        fun replaceInput(newInput: String) {
            if (closed.get()) return
            mainHandler.post {
                if (!closed.get()) {
                    onPluginReplaceInput(newInput)
                }
            }
        }
    }

    override suspend fun evaluate(script: String): String? {
        if (closed.get()) return null
        withTimeoutOrNull(2_000L) { pageReady.await() }
        if (closed.get()) return null
        return withContext(Dispatchers.Main.immediate) {
            if (closed.get()) return@withContext null
            suspendCancellableCoroutine { cont ->
                if (closed.get()) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                runCatching {
                    webView.evaluateJavascript(script) { rawJsonResult ->
                        if (cont.isActive) {
                            cont.resume(unescapeEvaluateJavascriptString(rawJsonResult))
                        }
                    }
                }.onFailure {
                    if (cont.isActive) {
                        cont.resume(null)
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pageReady.cancel()
        val destroyTask = Runnable {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("NeximeAndroidHost")
                webView.webViewClient = WebViewClient()
                webView.destroy()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyTask.run()
        } else {
            mainHandler.post(destroyTask)
        }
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
        private const val MAX_STICKER_BYTES = 8 * 1024 * 1024
        private const val MAX_CACHED_STICKERS = 8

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
            globalThis.__neximeRunAction = function(actionJson) {
              const req = JSON.parse(actionJson);
              const plugin = (globalThis.__neximePlugins || []).find(p => p.id === req.pluginId);
              if (!plugin || typeof plugin.onAction !== "function") return "false";
              const host = typeof NeximeAndroidHost !== "undefined" ? NeximeAndroidHost : null;
              const actions = [];
              try {
                plugin.onAction({
                  ic: "android_ime",
                  actionId: req.actionId || "",
                  payload: req.payload || undefined,
                  commit(text) {
                    if (host && typeof host.commit === "function") host.commit(String(text));
                    else actions.push({ type: "commit", text: String(text) });
                  },
                  replaceInput(next) {
                    if (host && typeof host.replaceInput === "function") host.replaceInput(String(next));
                    else actions.push({ type: "replace_input", newInput: String(next) });
                  },
                  copyImageToClipboard() { return Promise.resolve(false); }
                });
              } catch (_) {
                return "false";
              }
              return JSON.stringify(actions);
            };
        """.trimIndent()
    }

    private val initMutex = Mutex()
    private val stateLock = Any()
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var evaluator: JsEvaluator? = null

    @Volatile
    private var bootstrapped = false

    @Volatile
    private var closed = false

    private fun isUserUnlocked(): Boolean {
        return runCatching {
            context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        }.getOrDefault(true)
    }

    suspend fun ensureInitialized() {
        if (closed) return
        if (bootstrapped && evaluator != null) return
        initMutex.withLock {
            if (closed) return
            if (bootstrapped && evaluator != null) return

            val engine: JsEvaluator = withContext(Dispatchers.IO) {
                QuickJsReflectiveEvaluator.tryCreate()
            } ?: run {
                if (!isUserUnlocked()) {
                    Log.i(TAG, "Deferring WebView JS evaluator initialization until user unlock")
                    return
                }
                withContext(Dispatchers.Main.immediate) {
                    if (closed) {
                        null
                    } else {
                        runCatching {
                            HeadlessWebViewJsEvaluator(
                                context = context,
                                onPluginCommit = { text -> dispatchMain { onCommitText(text) } },
                                onPluginReplaceInput = { next -> dispatchMain { onReplaceInput(next) } }
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "HeadlessWebViewJsEvaluator unavailable: ${err.message}")
                        }.getOrNull()
                    }
                }
            } ?: return

            if (closed) {
                engine.close()
                return
            }

            val ok = runCatching {
                engine.evaluate(SDK_RUNTIME_BOOTSTRAP_JS)
                loadAssetPlugins(engine)
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed bootstrapping JS runtime: ${err.message}")
            }.getOrDefault(false)

            if (!ok) {
                engine.close()
                return
            }

            val published = synchronized(stateLock) {
                if (closed) {
                    false
                } else {
                    evaluator = engine
                    bootstrapped = true
                    true
                }
            }
            if (!published) {
                engine.close()
            }
        }
    }

    private fun dispatchMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private suspend fun loadAssetPlugins(engine: JsEvaluator) {
        val scripts = withContext(Dispatchers.IO) {
            val assetFiles = runCatching { context.assets.list("plugins").orEmpty() }
                .getOrDefault(emptyArray())
                .filter { it.endsWith(".js") }
                .sorted()
            val loaded = ArrayList<Pair<String, String>>(assetFiles.size)
            for (fileName in assetFiles) {
                runCatching {
                    val source = context.assets.open("plugins/$fileName")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    loaded.add(fileName to source)
                }.onFailure { err ->
                    Log.w(TAG, "Failed reading plugins/$fileName: ${err.message}")
                }
            }
            loaded
        }
        for ((fileName, source) in scripts) {
            if (closed) return
            runCatching {
                engine.evaluate(source)
                Log.i(TAG, "Loaded @nexime/sdk bundle: plugins/$fileName")
            }.onFailure { err ->
                Log.w(TAG, "Failed evaluating plugins/$fileName: ${err.message}")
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
                    id = "cmd_calc",
                    text = "/calc",
                    displayText = "/calc 科学计算器",
                    comment = "=1+2 / 2*pi",
                    score = 298.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/calc ")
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
            val filter = rawInput.removePrefix("/schema").trim().lowercase(Locale.ROOT)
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
                        text = hex.lowercase(Locale.ROOT),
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

        if (rawInput.startsWith("=") || rawInput.startsWith("/calc")) {
            val expr = if (rawInput.startsWith("=")) {
                rawInput.removePrefix("=").trim()
            } else {
                rawInput.removePrefix("/calc").trim()
            }
            if (expr.isNotEmpty() && expr.length <= 128) {
                val value = SafeMathEvaluator.evaluateOrNull(expr)
                if (value != null && value.isFinite()) {
                    val formatted = SafeMathEvaluator.formatNumber(value)
                    val eqText = "$expr=$formatted"
                    return listOf(
                        RichCandidate(
                            id = "calc_val",
                            text = formatted,
                            comment = "计算结果",
                            score = 315.0,
                            source = "plugin_cmd"
                        ),
                        RichCandidate(
                            id = "calc_eq",
                            text = eqText,
                            comment = "算式",
                            score = 308.0,
                            source = "plugin_cmd"
                        )
                    )
                }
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
        if (closed) return emptyList()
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
                        put("tag", if (rawInput.startsWith("/") || rawInput.startsWith("=")) "command" else "shuangpin")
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
            dispatchMain { onSelectSchema(action.actionId) }
            return true
        }
        val pluginId = action.pluginId?.takeIf { it.isNotEmpty() } ?: return false
        if (closed) return false
        val js = evaluator ?: return false
        val reqObj = JSONObject().apply {
            put("pluginId", pluginId)
            put("actionId", action.actionId.orEmpty())
            if (!action.payloadJson.isNullOrEmpty()) {
                runCatching { JSONObject(action.payloadJson) }.getOrNull()?.let { put("payload", it) }
            }
        }
        bridgeScope.launch {
            val callExpr = "globalThis.__neximeRunAction(${JSONObject.quote(reqObj.toString())})"
            val resultJson = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) { js.evaluate(callExpr) } ?: return@launch
            if (resultJson == "false") return@launch
            runCatching {
                val arr = JSONArray(resultJson)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    when (item.optNullableString("type")) {
                        "commit" -> item.optNullableString("text")?.let { onCommitText(it) }
                        "replace_input" -> item.optNullableString("newInput")?.let { onReplaceInput(it) }
                    }
                }
            }
        }
        return true
    }

    /**
     * Materializes a `/bqb` sticker or data-URL image into a `FileProvider`-backed file along
     * with its canonical MIME type so `NeximeInputMethodService` can directly invoke
     * `InputConnectionCompat.commitContent` (Gboard-style rich sticker insertion).
     */
    fun prepareStickerImageFile(imagePathOrDataUrl: String): Pair<File, String>? = runCatching {
        if (!isUserUnlocked()) return null
        val stickerDir = File(context.cacheDir, "stickers").apply { mkdirs() }
        pruneOldStickers(stickerDir)

        val targetFile: File
        val mimeType: String
        if (imagePathOrDataUrl.startsWith("data:image/")) {
            val commaIdx = imagePathOrDataUrl.indexOf(',')
            if (commaIdx <= 0) return null
            val header = imagePathOrDataUrl.substring(0, commaIdx).lowercase(Locale.ROOT)
            val (ext, mime) = when {
                header.contains("image/jpeg") || header.contains("image/jpg") -> "jpg" to "image/jpeg"
                header.contains("image/webp") -> "webp" to "image/webp"
                header.contains("image/gif") -> "gif" to "image/gif"
                else -> "png" to "image/png"
            }
            val encodedPayload = imagePathOrDataUrl.substring(commaIdx + 1)
            if (encodedPayload.length > MAX_STICKER_BYTES * 2) return null
            val bytes = Base64.decode(encodedPayload, Base64.DEFAULT)
            if (bytes.isEmpty() || bytes.size > MAX_STICKER_BYTES) return null
            targetFile = File(stickerDir, "clip_${System.currentTimeMillis()}.$ext").apply { writeBytes(bytes) }
            mimeType = mime
        } else {
            val rawFile = File(imagePathOrDataUrl)
            if (!rawFile.exists() || !rawFile.isFile || rawFile.length() > MAX_STICKER_BYTES) return null
            val canonicalStickerDir = stickerDir.canonicalPath
            val canonicalAssetsDir = File(context.filesDir, "assets").canonicalPath
            val canonicalRaw = rawFile.canonicalPath
            val ext = rawFile.extension.lowercase(Locale.ROOT).ifEmpty { "png" }
            mimeType = when (ext) {
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "image/png"
            }
            targetFile = if (
                canonicalRaw.startsWith("$canonicalStickerDir${File.separator}") ||
                canonicalRaw.startsWith("$canonicalAssetsDir${File.separator}")
            ) {
                rawFile
            } else {
                val copied = File(stickerDir, "clip_${System.currentTimeMillis()}.$ext")
                rawFile.copyTo(copied, overwrite = true)
                copied
            }
        }
        if (!targetFile.exists()) return null
        targetFile to mimeType
    }.getOrNull()

    /**
     * Android counterpart to Desktop `copyImageToWaylandClipboard` (`wl-copy`), placing
     * `/bqb` sticker images onto the system `ClipboardManager` via `FileProvider` URI.
     */
    fun copyImageToAndroidClipboard(imagePathOrDataUrl: String): Boolean = runCatching {
        val (targetFile, _) = prepareStickerImageFile(imagePathOrDataUrl) ?: return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Nexime Sticker", uri))
        true
    }.getOrDefault(false)

    private fun pruneOldStickers(stickerDir: File) {
        runCatching {
            val files = stickerDir.listFiles { f -> f.isFile && f.name.startsWith("clip_") } ?: return
            if (files.size <= MAX_CACHED_STICKERS) return
            files.sortByDescending { it.lastModified() }
            for (i in MAX_CACHED_STICKERS until files.size) {
                files[i].delete()
            }
        }
    }

    private fun parseRichCandidatesJson(json: String): List<RichCandidate> = runCatching {
        val arr = JSONArray(json)
        val out = ArrayList<RichCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val text = if (obj.isNull("text")) "" else obj.optString("text", "")
            val displayText = obj.optNullableString("displayText")
            val action = obj.optJSONObject("action")?.let { parseCandidateAction(it) }
            if (text.isEmpty() && action == null) continue
            val rich = obj.optJSONObject("rich")?.let { parseRichAttachment(it) }
            val comment = if (obj.isNull("comment")) "" else obj.optString("comment", "")
            val score = obj.optDouble("score", 150.0).let { if (it.isFinite()) it else 150.0 }
            val source = obj.optNullableString("source") ?: "plugin_js"
            val consumed = if (!obj.isNull("consumedSyllables") && obj.has("consumedSyllables")) {
                obj.optInt("consumedSyllables", -1).takeIf { it > 0 }
            } else {
                null
            }
            out.add(
                RichCandidate(
                    id = obj.optNullableString("id") ?: "js_$i",
                    text = text,
                    displayText = displayText,
                    comment = comment,
                    score = score,
                    source = source,
                    consumedSyllables = consumed,
                    rich = rich,
                    action = action
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun parseCandidateAction(obj: JSONObject): CandidateAction {
        val rawType = obj.optNullableString("type")?.uppercase(Locale.ROOT) ?: "COMMIT"
        val actionType = runCatching { CandidateActionType.valueOf(rawType) }
            .getOrDefault(CandidateActionType.COMMIT)
        val payloadJson = obj.optNullableString("payloadJson")
            ?: obj.optJSONObject("payload")?.toString()
        return CandidateAction(
            type = actionType,
            commitText = obj.optNullableString("commitText"),
            newInput = obj.optNullableString("newInput"),
            imagePath = obj.optNullableString("imagePath"),
            pluginId = obj.optNullableString("pluginId"),
            actionId = obj.optNullableString("actionId"),
            payloadJson = payloadJson
        )
    }

    private fun parseRichAttachment(obj: JSONObject): RichAttachment? {
        val kind = obj.optNullableString("kind") ?: return null
        return RichAttachment(
            kind = kind,
            placement = obj.optNullableString("placement") ?: "preview",
            html = obj.optNullableString("html"),
            css = obj.optNullableString("css"),
            imageUrl = obj.optNullableString("imageUrl"),
            title = obj.optNullableString("title"),
            subtitle = obj.optNullableString("subtitle"),
            footer = obj.optNullableString("footer"),
            colorHex = obj.optNullableString("colorHex")
        )
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key) || !has(key)) return null
        val value = optString(key, "")
        return value.takeIf { it.isNotEmpty() }
    }

    override fun close() {
        val prev: JsEvaluator?
        synchronized(stateLock) {
            closed = true
            prev = evaluator
            evaluator = null
            bootstrapped = false
        }
        bridgeScope.cancel()
        prev?.close()
    }
}

/**
 * Zero-eval recursive-descent scientific expression evaluator for `/calc` and `=...`.
 */
private object SafeMathEvaluator {

    fun evaluateOrNull(expr: String): Double? = runCatching {
        val normalized = expr
            .replace("×", "*")
            .replace("÷", "/")
            .replace("（", "(")
            .replace("）", ")")
            .replace("**", "^")
            .trim()
        if (normalized.isEmpty()) return null
        val parser = Parser(normalized)
        val result = parser.parseExpression()
        parser.skipWhitespace()
        if (!parser.isAtEnd()) null else result
    }.getOrNull()

    fun formatNumber(value: Double): String {
        if (value == 0.0 || abs(value) < 1e-15) return "0"
        val bd = BigDecimal.valueOf(value).stripTrailingZeros()
        return if (bd.scale() <= 0 && abs(value) < 1e15) {
            bd.toPlainString()
        } else {
            bd.toString()
        }
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseExpression(): Double {
            var left = parseTerm()
            while (true) {
                skipWhitespace()
                val op = if (pos < s.length) s[pos] else break
                if (op == '+') {
                    pos++
                    left += parseTerm()
                } else if (op == '-') {
                    pos++
                    left -= parseTerm()
                } else {
                    break
                }
            }
            return left
        }

        private fun parseTerm(): Double {
            var left = parsePower()
            while (true) {
                skipWhitespace()
                val op = if (pos < s.length) s[pos] else break
                when (op) {
                    '*' -> {
                        pos++
                        left *= parsePower()
                    }
                    '/' -> {
                        pos++
                        val denom = parsePower()
                        if (denom == 0.0) throw ArithmeticException("div by zero")
                        left /= denom
                    }
                    '%' -> {
                        pos++
                        val denom = parsePower()
                        if (denom == 0.0) throw ArithmeticException("mod by zero")
                        left %= denom
                    }
                    else -> return left
                }
            }
            return left
        }

        private fun parsePower(): Double {
            val base = parseUnary()
            skipWhitespace()
            if (pos < s.length && s[pos] == '^') {
                pos++
                val exp = parsePower()
                return base.pow(exp)
            }
            return base
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            if (pos < s.length) {
                if (s[pos] == '+') {
                    pos++
                    return parseUnary()
                }
                if (s[pos] == '-') {
                    pos++
                    return -parseUnary()
                }
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            if (pos >= s.length) throw IllegalArgumentException("Unexpected end")
            if (s[pos] == '(') {
                pos++
                val inner = parseExpression()
                skipWhitespace()
                if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing ')'")
                pos++
                return inner
            }
            if (s[pos].isDigit() || s[pos] == '.') {
                val start = pos
                var sawDot = false
                while (pos < s.length && (s[pos].isDigit() || (!sawDot && s[pos] == '.'))) {
                    if (s[pos] == '.') sawDot = true
                    pos++
                }
                return s.substring(start, pos).toDouble()
            }
            if (s[pos].isLetter()) {
                val start = pos
                while (pos < s.length && (s[pos].isLetter() || s[pos].isDigit())) pos++
                val ident = s.substring(start, pos).lowercase(Locale.ROOT)
                skipWhitespace()
                if (pos < s.length && s[pos] == '(') {
                    pos++
                    val arg = parseExpression()
                    skipWhitespace()
                    if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing ')'")
                    pos++
                    return when (ident) {
                        "sin" -> sin(arg)
                        "cos" -> cos(arg)
                        "tan" -> tan(arg)
                        "sqrt" -> if (arg >= 0.0) sqrt(arg) else throw ArithmeticException("sqrt(<0)")
                        "abs" -> abs(arg)
                        "ln" -> if (arg > 0.0) ln(arg) else throw ArithmeticException("ln(<=0)")
                        "log", "log10" -> if (arg > 0.0) log10(arg) else throw ArithmeticException("log(<=0)")
                        else -> throw IllegalArgumentException("Unknown fn: $ident")
                    }
                }
                return when (ident) {
                    "pi" -> PI
                    "e" -> E
                    else -> throw IllegalArgumentException("Unknown const: $ident")
                }
            }
            throw IllegalArgumentException("Unexpected char: ${s[pos]}")
        }
    }
}
