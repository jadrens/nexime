package dev.nexime.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Runs portable `@nexime/sdk` `.js` / `.nexplugin.js` bundles on Android, manages per-plugin
 * `enabled` + `pluginSettings` state, and provides built-in slash command parity (`/calc`, `/time`,
 * `/color`, `/schema`, `/plugins`, `/settings`).
 */
class QuickJsPluginBridge(
    private val context: Context,
    private val onCommitText: (String) -> Unit,
    private val onReplaceInput: (String) -> Unit,
    private val onSelectSchema: (String) -> Unit,
    private val onOpenSettings: ((String?) -> Unit)? = null,
    val pluginStore: PortablePluginStore = PortablePluginStore(context),
    private val evaluatorFactory: (() -> JsEvaluator?)? = null,
    private val resolveString: (Int, Array<out Any>) -> String = { id, args -> context.getString(id, *args) },
    private val resolveQuantity: (Int, Int) -> String = { id, count -> context.resources.getQuantityString(id, count, count) }
) : Closeable {

    private fun localized(id: Int, vararg args: Any): String = resolveString(id, args)

    companion object {
        private const val TAG = "NeximePluginBridge"
        private const val PLUGIN_TIMEOUT_MS = 250L
        private const val MAX_STICKER_BYTES = 8 * 1024 * 1024
        private const val MAX_CACHED_STICKERS = 8

        /**
         * Cross-platform `@nexime/sdk` runtime bootstrap supporting `NeximeSdk.definePlugin`,
         * `globalThis.definePlugin`, and `globalThis.__neximeRegisterPlugin` with per-plugin
         * `enabled`, `pluginSettings`, `onSettingsChange`, and metadata introspection.
         */
        internal val SDK_RUNTIME_BOOTSTRAP_JS = """
            globalThis.__neximePlugins = globalThis.__neximePlugins || [];
            globalThis.__neximePluginState = globalThis.__neximePluginState || {};
            globalThis.__neximeNotifiedJson = globalThis.__neximeNotifiedJson || {};
            globalThis.__neximeLoadingOrigin = globalThis.__neximeLoadingOrigin || "builtin";
            globalThis.__neximeLoadingFile = globalThis.__neximeLoadingFile || "";
            globalThis.NeximeSdk = {
              definePlugin(plugin) {
                if (plugin && plugin.id) {
                  plugin.__origin = plugin.__origin || globalThis.__neximeLoadingOrigin || "builtin";
                  plugin.__fileName = plugin.__fileName || globalThis.__neximeLoadingFile || "";
                  const idx = globalThis.__neximePlugins.findIndex(p => p.id === plugin.id);
                  if (idx >= 0) globalThis.__neximePlugins[idx] = plugin;
                  else globalThis.__neximePlugins.push(plugin);
                }
                return plugin;
              }
            };
            globalThis.__neximeRegisterPlugin = (p) => globalThis.NeximeSdk.definePlugin(p);
            globalThis.definePlugin = (p) => globalThis.NeximeSdk.definePlugin(p);
            globalThis.__neximeResolveConfig = function(p) {
              const st = (globalThis.__neximePluginState && globalThis.__neximePluginState[p.id]) || {};
              const platOk = !Array.isArray(p.platforms) || p.platforms.length === 0 || p.platforms.indexOf("android") >= 0;
              const enabled = platOk && (typeof st.enabled === "boolean" ? st.enabled : p.defaultEnabled !== false);
              const values = {};
              const schema = Array.isArray(p.settings) ? p.settings : [];
              for (const f of schema) {
                if (f && f.key) values[f.key] = f.default;
              }
              if (st.values && typeof st.values === "object") {
                for (const k of Object.keys(st.values)) values[k] = st.values[k];
              }
              return { enabled, values };
            };
            globalThis.__neximeApplyPluginState = function(stateJson) {
              try {
                globalThis.__neximePluginState = stateJson ? JSON.parse(stateJson) : {};
              } catch (_) {
                globalThis.__neximePluginState = {};
              }
              for (const p of (globalThis.__neximePlugins || [])) {
                const cfg = globalThis.__neximeResolveConfig(p);
                const snap = JSON.stringify(cfg.values);
                if (globalThis.__neximeNotifiedJson[p.id] !== snap) {
                  globalThis.__neximeNotifiedJson[p.id] = snap;
                  if (typeof p.onSettingsChange === "function") {
                    try { p.onSettingsChange(cfg.values); } catch (_) {}
                  }
                }
              }
              return "true";
            };
            globalThis.__neximeListPlugins = function() {
              const list = (globalThis.__neximePlugins || []).map(p => {
                const cfg = globalThis.__neximeResolveConfig(p);
                return {
                  id: p.id,
                  name: p.name || p.id,
                  version: p.version || "1.0.0",
                  description: p.description || "",
                  author: p.author || "",
                  origin: p.__origin || "builtin",
                  fileName: p.__fileName || "",
                  triggers: Array.isArray(p.triggers) ? p.triggers : [],
                  platforms: Array.isArray(p.platforms) ? p.platforms : [],
                  defaultEnabled: p.defaultEnabled !== false,
                  enabled: cfg.enabled,
                  settingsSchema: Array.isArray(p.settings) ? p.settings : [],
                  settingsValues: cfg.values,
                  settingsPanel: p.settingsPanel || null
                };
              });
              return JSON.stringify(list);
            };
            globalThis.__neximeRunFilters = function(candsJson, ctxJson) {
              let cands = JSON.parse(candsJson);
              const baseCtx = JSON.parse(ctxJson);
              for (const p of (globalThis.__neximePlugins || [])) {
                const cfg = globalThis.__neximeResolveConfig(p);
                if (!cfg.enabled) continue;
                const pCtx = Object.assign({}, baseCtx, { platform: "android", pluginSettings: cfg.values });
                for (const f of (p.filters || [])) {
                  try {
                    const next = f.filter(cands, pCtx);
                    if (Array.isArray(next)) cands = next;
                  } catch (_) {}
                }
              }
              return JSON.stringify(cands);
            };
            globalThis.__neximeRunTranslators = function(ctxJson) {
              const baseCtx = JSON.parse(ctxJson);
              let out = [];
              for (const p of (globalThis.__neximePlugins || [])) {
                const cfg = globalThis.__neximeResolveConfig(p);
                if (!cfg.enabled) continue;
                const pCtx = Object.assign({}, baseCtx, { platform: "android", pluginSettings: cfg.values });
                for (const t of (p.translators || [])) {
                  try {
                    const res = t.translate(pCtx);
                    if (Array.isArray(res)) out.push(...res);
                  } catch (_) {}
                }
              }
              if (out.length > 0) {
                try { out = JSON.parse(globalThis.__neximeRunFilters(JSON.stringify(out), ctxJson)); } catch (_) {}
              }
              return JSON.stringify(out);
            };
            globalThis.__neximeRunAction = function(actionJson) {
              const req = JSON.parse(actionJson);
              const plugin = (globalThis.__neximePlugins || []).find(p => p.id === req.pluginId);
              if (!plugin || typeof plugin.onAction !== "function") return "false";
              const cfg = globalThis.__neximeResolveConfig(plugin);
              if (!cfg.enabled) return "false";
              const host = typeof NeximeAndroidHost !== "undefined" ? NeximeAndroidHost : null;
              const actions = [];
              try {
                plugin.onAction({
                  ic: "android_ime",
                  actionId: req.actionId || "",
                  payload: req.payload || undefined,
                  platform: "android",
                  pluginSettings: cfg.values,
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
    private val mainDispatcher = runCatching {
        if (Looper.getMainLooper() != null) Dispatchers.Main.immediate else Dispatchers.Unconfined
    }.getOrDefault(Dispatchers.Unconfined)
    private val bridgeScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val mainHandler: Handler? = runCatching { Looper.getMainLooper()?.let(::Handler) }.getOrNull()

    @Volatile
    private var evaluator: JsEvaluator? = null

    @Volatile
    private var bootstrapped = false

    @Volatile
    private var closed = false

    @Volatile
    private var cachedDescriptors: List<PortablePluginDescriptor>? = null

    private fun isUserUnlocked(): Boolean = runCatching {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    }.getOrDefault(true)

    suspend fun ensureInitialized() {
        if (closed || (bootstrapped && evaluator != null)) return
        initMutex.withLock {
            if (closed || (bootstrapped && evaluator != null)) return
            val engine: JsEvaluator = evaluatorFactory?.invoke()
                ?: withContext(Dispatchers.IO) { QuickJsReflectiveEvaluator.tryCreate() }
                ?: run {
                    if (!isUserUnlocked()) {
                        Log.i(TAG, "Deferring WebView JS evaluator initialization until user unlock")
                        return
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (closed) null
                        else runCatching {
                            HeadlessWebViewJsEvaluator(
                                context = context,
                                onPluginCommit = { text -> dispatchMain { onCommitText(text) } },
                                onPluginReplaceInput = { next -> dispatchMain { onReplaceInput(next) } }
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "HeadlessWebViewJsEvaluator unavailable: ${err.message}")
                        }.getOrNull()
                    }
                } ?: return

            if (closed) {
                engine.close()
                return
            }

            val ok = runCatching {
                loadAllPluginBundlesIntoEngine(engine)
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed bootstrapping JS runtime: ${err.message}")
            }.getOrDefault(false)

            if (!ok) {
                engine.close()
                return
            }

            val published = synchronized(stateLock) {
                if (closed) false else {
                    evaluator = engine
                    bootstrapped = true
                    true
                }
            }
            if (!published) engine.close()
        }
    }

    private suspend fun loadAllPluginBundlesIntoEngine(engine: JsEvaluator) {
        engine.evaluate("globalThis.__neximePlugins = []; globalThis.__neximeNotifiedJson = {};")
        engine.evaluate(SDK_RUNTIME_BOOTSTRAP_JS)
        val allScripts = withContext(Dispatchers.IO) {
            pluginStore.listBundledPluginScripts(context) + pluginStore.listUserPluginScripts()
        }
        for (script in allScripts) {
            if (closed) return
            runCatching {
                val setMeta = "globalThis.__neximeLoadingOrigin = ${JSONObject.quote(script.origin)}; " +
                    "globalThis.__neximeLoadingFile = ${JSONObject.quote(script.fileName)};"
                engine.evaluate(setMeta)
                engine.evaluate(script.code)
                Log.i(TAG, "Loaded @nexime/sdk bundle (${script.origin}): ${script.fileName}")
            }.onFailure { err ->
                Log.w(TAG, "Failed evaluating ${script.fileName}: ${err.message}")
            }
        }
        val stateJson = withContext(Dispatchers.IO) { pluginStore.buildRuntimeStateJson() }
        engine.evaluate("globalThis.__neximeApplyPluginState(${JSONObject.quote(stateJson)})")
        refreshCachedDescriptorsFromEngine(engine)
    }

    private suspend fun refreshCachedDescriptorsFromEngine(engine: JsEvaluator): List<PortablePluginDescriptor> {
        val raw = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) { engine.evaluate("globalThis.__neximeListPlugins()") }
        val parsed = if (!raw.isNullOrBlank()) parseDescriptorsJson(raw) else emptyList()
        val effective = parsed.ifEmpty { withContext(Dispatchers.IO) { pluginStore.discoverPlugins(context) } }
        cachedDescriptors = effective
        return effective
    }

    suspend fun reloadPlugins(): List<PortablePluginDescriptor> {
        if (closed) return emptyList()
        ensureInitialized()
        val js = evaluator
        if (js == null) {
            val fallback = withContext(Dispatchers.IO) { pluginStore.discoverPlugins(context) }
            cachedDescriptors = fallback
            return fallback
        }
        return initMutex.withLock {
            loadAllPluginBundlesIntoEngine(js)
            cachedDescriptors ?: emptyList()
        }
    }

    fun reloadPluginsAsync() {
        if (closed) return
        cachedDescriptors = null
        bridgeScope.launch { reloadPlugins() }
    }

    suspend fun syncPluginState(): List<PortablePluginDescriptor> {
        if (closed) return emptyList()
        val js = evaluator
        if (js == null) {
            val fallback = withContext(Dispatchers.IO) { pluginStore.discoverPlugins(context) }
            cachedDescriptors = fallback
            return fallback
        }
        val stateJson = withContext(Dispatchers.IO) { pluginStore.buildRuntimeStateJson() }
        withTimeoutOrNull(PLUGIN_TIMEOUT_MS) {
            js.evaluate("globalThis.__neximeApplyPluginState(${JSONObject.quote(stateJson)})")
        }
        return refreshCachedDescriptorsFromEngine(js)
    }

    suspend fun listPlugins(): List<PortablePluginDescriptor> {
        if (closed) return emptyList()
        ensureInitialized()
        val js = evaluator
        return if (js != null) {
            refreshCachedDescriptorsFromEngine(js)
        } else {
            withContext(Dispatchers.IO) { pluginStore.discoverPlugins(context) }.also { cachedDescriptors = it }
        }
    }

    private fun currentDescriptorsSnapshot(): List<PortablePluginDescriptor> =
        cachedDescriptors ?: runCatching { pluginStore.discoverPlugins(context) }.getOrDefault(emptyList())
            .also { cachedDescriptors = it }

    private fun dispatchMain(block: () -> Unit) {
        val h = mainHandler
        if (h == null || Looper.myLooper() == Looper.getMainLooper()) block() else h.post(block)
    }

    /**
     * Synchronous built-in slash command & math evaluator providing < 1ms instant feedback
     * for `/schema`, `/plugins`, `/settings`, `/time`, `/color`, and `/calc` (`=1+2` or `/calc 2*pi`).
     */
    fun evaluateBuiltinCommandsSync(rawInput: String, activeSchemaId: String): List<RichCandidate> {
        if (!rawInput.startsWith("/") && !rawInput.startsWith("=")) return emptyList()

        if (rawInput == "/") {
            val pluginCount = currentDescriptorsSnapshot().count { it.enabled }
            return listOf(
                RichCandidate(
                    id = "cmd_schema",
                    text = "/schema",
                    displayText = localized(R.string.service_command_label, "/schema", localized(R.string.service_switch_schema)),
                    caption = CandidateCaption(ShuangpinDecoder.getSchema(activeSchemaId).shortNameRes),
                    score = 300.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/schema ")
                ),
                RichCandidate(
                    id = "cmd_plugins",
                    text = "/plugins",
                    displayText = localized(R.string.service_command_label, "/plugins", localized(R.string.service_plugin_center)),
                    comment = resolveQuantity(R.plurals.service_enabled_plugins, pluginCount),
                    score = 299.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/plugins")
                ),
                RichCandidate(
                    id = "cmd_settings",
                    text = "/settings",
                    displayText = localized(R.string.service_command_label, "/settings", localized(R.string.service_cross_device_settings)),
                    caption = CandidateCaption(R.string.service_cross_device_settings),
                    score = 298.5,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/settings")
                ),
                RichCandidate(
                    id = "cmd_calc",
                    text = "/calc",
                    displayText = localized(R.string.service_command_label, "/calc", localized(R.string.service_scientific_calculator)),
                    comment = "=1+2 / 2*pi",
                    score = 298.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/calc ")
                ),
                RichCandidate(
                    id = "cmd_time",
                    text = "/time",
                    displayText = localized(R.string.service_command_label, "/time", localized(R.string.service_current_time)),
                    caption = CandidateCaption(R.string.service_iso_timestamp),
                    score = 295.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/time")
                ),
                RichCandidate(
                    id = "cmd_color",
                    text = "/color",
                    displayText = "/color #2f65f5",
                    caption = CandidateCaption(R.string.service_color_preview),
                    score = 290.0,
                    source = "plugin_cmd",
                    action = CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = "/color #2f65f5")
                )
            )
        }

        if (rawInput.startsWith("/plugins")) {
            val filter = rawInput.removePrefix("/plugins").trim().lowercase(Locale.ROOT)
            val descriptors = currentDescriptorsSnapshot().filter {
                filter.isEmpty() ||
                    it.id.lowercase(Locale.ROOT).contains(filter) ||
                    it.name.lowercase(Locale.ROOT).contains(filter)
            }
            val openCenter = RichCandidate(
                id = "plugins_open_center",
                text = "打开跨端插件中心",
                displayText = localized(R.string.service_plugin_center),
                caption = CandidateCaption(R.string.service_plugins_enabled_count, listOf(descriptors.count { it.enabled }, descriptors.size)),
                score = 325.0,
                source = "plugin_cmd",
                action = CandidateAction(
                    type = CandidateActionType.PLUGIN_ACTION,
                    pluginId = "builtin_settings",
                    actionId = "plugins_center"
                )
            )
            val items = descriptors.mapIndexed { idx, p ->
                val firstTrigger = p.triggers.firstOrNull { it.startsWith("/") }
                val statusLabel = localized(
                    if (p.enabled) R.string.service_plugin_version_enabled else R.string.service_plugin_version_disabled,
                    p.version
                )
                RichCandidate(
                    id = "plugin_info_${p.id}",
                    text = firstTrigger ?: p.name,
                    displayText = localized(
                        R.string.service_plugin_with_origin,
                        p.name,
                        localized(if (p.origin == "user") R.string.service_plugin_external else R.string.service_plugin_built_in)
                    ),
                    comment = if (firstTrigger != null && p.enabled) localized(R.string.service_plugin_trigger_status, firstTrigger, statusLabel) else statusLabel,
                    score = 318.0 - idx * 3.0,
                    source = "plugin_cmd",
                    action = if (firstTrigger != null && p.enabled) {
                        CandidateAction(type = CandidateActionType.REPLACE_INPUT, newInput = firstTrigger)
                    } else {
                        CandidateAction(
                            type = CandidateActionType.PLUGIN_ACTION,
                            pluginId = "builtin_settings",
                            actionId = "plugins_center"
                        )
                    }
                )
            }
            return listOf(openCenter) + items
        }

        if (rawInput.startsWith("/settings")) {
            return listOf(
                RichCandidate(
                    id = "settings_shared_window",
                    text = "跨端共用设置与插件中心",
                    displayText = localized(R.string.service_shared_settings_and_plugins),
                    caption = CandidateCaption(R.string.service_shared_settings_panel),
                    score = 322.0,
                    source = "plugin_cmd",
                    action = CandidateAction(
                        type = CandidateActionType.PLUGIN_ACTION,
                        pluginId = "builtin_settings",
                        actionId = "plugins_center"
                    )
                ),
                RichCandidate(
                    id = "settings_native_home",
                    text = "Nexime 原生设置首页",
                    displayText = localized(R.string.service_native_settings),
                    caption = CandidateCaption(R.string.service_settings_sections),
                    score = 315.0,
                    source = "plugin_cmd",
                    action = CandidateAction(
                        type = CandidateActionType.PLUGIN_ACTION,
                        pluginId = "builtin_settings",
                        actionId = "all"
                    )
                )
            )
        }

        if (rawInput.startsWith("/schema")) {
            val filter = rawInput.removePrefix("/schema").trim().lowercase(Locale.ROOT)
            return ShuangpinDecoder.SCHEMAS.values
                .filter { filter.isEmpty() || it.id.contains(filter) || it.name.contains(filter) || localized(it.nameRes).contains(filter, ignoreCase = true) }
                .mapIndexed { idx, schema ->
                    RichCandidate(
                        id = "schema_${schema.id}",
                        text = schema.name,
                        displayText = localized(R.string.service_schema_display, localized(schema.nameRes), localized(schema.shortNameRes)),
                        comment = if (schema.id != activeSchemaId && schema.usesSemicolon) ";=ing" else "",
                        caption = if (schema.id == activeSchemaId) CandidateCaption(R.string.service_current) else null,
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
                RichCandidate(id = "time_local", text = local, caption = CandidateCaption(R.string.service_local_time), score = 310.0, source = "plugin_cmd"),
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
                    RichCandidate(id = "color_rgb", text = rgb, comment = "CSS", score = 305.0, source = "plugin_cmd")
                )
            }
        }

        if (rawInput.startsWith("=") || rawInput.startsWith("/calc")) {
            val expr = if (rawInput.startsWith("=")) rawInput.removePrefix("=").trim() else rawInput.removePrefix("/calc").trim()
            if (expr.isNotEmpty() && expr.length <= 128) {
                val value = SafeMathEvaluator.evaluateOrNull(expr)
                if (value != null && value.isFinite()) {
                    val formatted = SafeMathEvaluator.formatNumber(value)
                    return listOf(
                        RichCandidate(id = "calc_val", text = formatted, caption = CandidateCaption(R.string.service_calc_result), score = 315.0, source = "plugin_cmd"),
                        RichCandidate(id = "calc_eq", text = "$expr=$formatted", caption = CandidateCaption(R.string.service_expression), score = 308.0, source = "plugin_cmd")
                    )
                }
            }
        }

        return emptyList()
    }

    private fun buildTranslationContextJson(
        rawInput: String,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schemaId: String
    ): JSONObject = JSONObject().apply {
        put("ic", "android_ime")
        put("program", "android")
        put("platform", "android")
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

    suspend fun queryJsTranslators(
        rawInput: String,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schemaId: String
    ): List<RichCandidate> {
        if (closed) return emptyList()
        ensureInitialized()
        val js = evaluator ?: return emptyList()
        val ctxPayload = buildTranslationContextJson(rawInput, surroundingCtx, expanded, schemaId)
        val callExpr = "globalThis.__neximeRunTranslators(${JSONObject.quote(ctxPayload.toString())})"
        val rawJson = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) { js.evaluate(callExpr) } ?: return emptyList()
        return parseRichCandidatesJson(rawJson)
    }

    suspend fun applyJsFilters(
        candidates: List<RichCandidate>,
        rawInput: String,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schemaId: String
    ): List<RichCandidate> {
        if (closed || candidates.isEmpty()) return candidates
        ensureInitialized()
        val js = evaluator ?: return candidates
        val candsArr = JSONArray().apply {
            for (c in candidates) {
                put(JSONObject().apply {
                    put("id", c.id)
                    put("text", c.text)
                    c.displayText?.let { put("displayText", it) }
                    put("comment", c.resolveComment { id, args -> resolveString(id, args) })
                    put("score", c.score)
                    put("source", c.source)
                    c.consumedSyllables?.let { put("consumedSyllables", it) }
                })
            }
        }
        val ctxPayload = buildTranslationContextJson(rawInput, surroundingCtx, expanded, schemaId)
        val callExpr = "globalThis.__neximeRunFilters(${JSONObject.quote(candsArr.toString())}, ${JSONObject.quote(ctxPayload.toString())})"
        val rawJson = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) { js.evaluate(callExpr) } ?: return candidates
        return parseRichCandidatesJson(rawJson).ifEmpty { candidates }
    }

    fun handlePluginAction(action: CandidateAction): Boolean {
        if (action.pluginId == "builtin_schema" && !action.actionId.isNullOrEmpty()) {
            dispatchMain { onSelectSchema(action.actionId) }
            return true
        }
        if (action.pluginId == "builtin_settings") {
            val targetSection = action.actionId?.takeIf { it != "all" }
            dispatchMain {
                onReplaceInput("")
                if (onOpenSettings != null) {
                    onOpenSettings.invoke(targetSection)
                } else {
                    runCatching {
                        context.startActivity(SettingsActivity.createDeepLinkIntent(context, section = targetSection))
                    }
                }
            }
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
                File(stickerDir, "clip_${System.currentTimeMillis()}.$ext").also { rawFile.copyTo(it, overwrite = true) }
            }
        }
        if (!targetFile.exists()) null else targetFile to mimeType
    }.getOrNull()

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
            for (i in MAX_CACHED_STICKERS until files.size) files[i].delete()
        }
    }

    private fun parseDescriptorsJson(json: String): List<PortablePluginDescriptor> = runCatching {
        val arr = JSONArray(json)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(PortablePluginDescriptor::fromJson)?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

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
            } else null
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
        val actionType = runCatching { CandidateActionType.valueOf(rawType) }.getOrDefault(CandidateActionType.COMMIT)
        return CandidateAction(
            type = actionType,
            commitText = obj.optNullableString("commitText"),
            newInput = obj.optNullableString("newInput"),
            imagePath = obj.optNullableString("imagePath"),
            pluginId = obj.optNullableString("pluginId"),
            actionId = obj.optNullableString("actionId"),
            payloadJson = obj.optNullableString("payloadJson") ?: obj.optJSONObject("payload")?.toString()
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

    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key) || !has(key)) null else optString(key, "").takeIf { it.isNotEmpty() }

    override fun close() {
        val prev: JsEvaluator?
        synchronized(stateLock) {
            closed = true
            prev = evaluator
            evaluator = null
            bootstrapped = false
            cachedDescriptors = null
        }
        bridgeScope.cancel()
        prev?.close()
    }
}
