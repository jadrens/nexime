package dev.nexime.ime

import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CrossPlatformPluginStoreTest {

    private val dummyContext = ContextWrapper(null)

    private val sampleUserPluginJs = """
        (function () {
          definePlugin({
            id: "user_snippet_pro",
            name: "跨端用户代码片段",
            version: "2.1.0",
            description: "测试全类型设置项与自定义面板",
            platforms: ["linux", "windows", "android"],
            triggers: ["/snip"],
            settings: [
              { key: "autoSpace", label: "自动空格", type: "boolean", default: true },
              { key: "authorTag", label: "作者署名", type: "string", default: "Nexime" },
              { key: "apiToken", label: "访问令牌", type: "secret", default: "" },
              { key: "maxCount", label: "最大条数", type: "number", default: 3, min: 1, max: 10, step: 1 },
              {
                key: "formatMode",
                label: "输出格式",
                type: "select",
                default: "md",
                options: [
                  { label: "Markdown", value: "md" },
                  { label: "纯文本", value: "txt" }
                ]
              },
              { key: "headerNote", label: "多行备注", type: "textarea", default: "line1" },
              { key: "badgeColor", label: "徽章颜色", type: "color", default: "#1a73e8" }
            ],
            settingsPanel: {
              title: "片段预览面板",
              html: "<div class='snip-box'>Ready</div>",
              css: ".snip-box { padding: 6px; }"
            },
            translators: [
              {
                name: "snip_tr",
                mode: "sync",
                translate(ctx) {
                  if (ctx.rawInput === "/snip") {
                    return [{ id: "s1", text: String(ctx.pluginSettings.authorTag), score: 300, source: "user_snip" }];
                  }
                  return [];
                }
              }
            ]
          });
        })();
    """.trimIndent()

    @Test
    fun `PortablePluginStore installs lists persists settings and removes user plugins`() {
        val tempDir = Files.createTempDirectory("nexime_plugin_store_test").toFile()
        try {
            val store = PortablePluginStore(tempDir)
            val invalid = store.installPluginJs("bad.js", "console.log('no plugin entry');")
            assertTrue(invalid.isFailure)
            assertEquals(R.string.service_plugin_entry_missing, (invalid.exceptionOrNull() as? PortablePluginStore.ValidationException)?.resourceId)
            val empty = store.installPluginJs("empty.js", "")
            assertEquals(R.string.service_plugin_empty, (empty.exceptionOrNull() as? PortablePluginStore.ValidationException)?.resourceId)

            val installed = store.installPluginJs("../evil/path/snippet.nexplugin.js", sampleUserPluginJs).getOrThrow()
            assertEquals("user_snippet_pro", installed.id)
            assertEquals("snippet.nexplugin.js", installed.fileName)
            assertEquals(7, installed.settingsSchema.size)
            assertNotNull(installed.settingsPanel)
            assertEquals("片段预览面板", installed.settingsPanel?.title)

            val scripts = store.listUserPluginScripts()
            assertEquals(1, scripts.size)
            assertEquals("user_snippet_pro", scripts[0].pluginId)

            // Persist custom values & verify min/max number clamping and invalid select fallback
            store.setPluginEnabled("user_snippet_pro", false)
            store.savePluginSettings(
                pluginId = "user_snippet_pro",
                values = mapOf(
                    "autoSpace" to false,
                    "authorTag" to "CrossPlatformDev",
                    "maxCount" to 99,
                    "formatMode" to "invalid_option"
                ),
                schema = installed.settingsSchema
            )
            assertTrue(store.settingsFile.isFile)

            // Re-open fresh store instance from disk to verify persistence
            val reloadedStore = PortablePluginStore(tempDir)
            val discovered = reloadedStore.discoverPlugins(null)
            val userDesc = discovered.first { it.id == "user_snippet_pro" }
            assertFalse(userDesc.enabled)
            assertEquals(false, userDesc.settingsValues["autoSpace"])
            assertEquals("CrossPlatformDev", userDesc.settingsValues["authorTag"])
            assertEquals(10, userDesc.settingsValues["maxCount"]) // clamped to max=10
            assertEquals("md", userDesc.settingsValues["formatMode"]) // fallback to valid default
            assertEquals("#1a73e8", userDesc.settingsValues["badgeColor"]) // merged default

            assertTrue(reloadedStore.removeUserPlugin("user_snippet_pro"))
            assertTrue(reloadedStore.listUserPluginScripts().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `bundled quick_templates sample plugin parses cleanly and merges defaults`() {
        val tempDir = Files.createTempDirectory("nexime_bundled_sample_test").toFile()
        try {
            val store = PortablePluginStore(tempDir)
            val bundled = store.listBundledPluginScripts(null)
            val tpl = bundled.find { it.pluginId == "cross_platform_templates" }
            assertNotNull("Expected bundled quick_templates.nexplugin.js", tpl)

            val desc = PortablePluginStore.extractStaticPluginDescriptor(tpl!!.code, tpl.fileName, "builtin")
            assertNotNull(desc)
            assertEquals("cross_platform_templates", desc!!.id)
            assertTrue(desc.triggers.contains("/sig"))
            assertTrue(desc.triggers.contains("/shrug"))
            assertEquals(true, desc.settingsValues["enabledBanner"])
            assertEquals("dash", desc.settingsValues["wrapperStyle"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `QuickJsPluginBridge exposes slash plugins and settings commands and hot reloads`() = runBlocking {
        val tempDir = Files.createTempDirectory("nexime_bridge_cmd_test").toFile()
        try {
            val store = PortablePluginStore(tempDir)
            store.installPluginJs("snippet.nexplugin.js", sampleUserPluginJs).getOrThrow()

            val openedSection = AtomicReference<String?>("unset")
            val evaluatedScripts = ArrayList<String>()
            val mockEvaluator = object : JsEvaluator {
                override suspend fun evaluate(script: String): String? {
                    evaluatedScripts.add(script)
                    return when {
                        script.startsWith("globalThis.__neximeListPlugins") -> {
                            val arr = JSONArray().apply {
                                store.discoverPlugins(null).forEach { put(it.toJson()) }
                            }
                            arr.toString()
                        }
                        script.startsWith("globalThis.__neximeRunTranslators") -> {
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "mock_sig")
                                    .put("text", "—— Sent via Nexime (android)")
                                    .put("score", 330.0)
                                    .put("source", "plugin_js")
                            ).toString()
                        }
                        else -> "true"
                    }
                }

                override fun close() = Unit
            }

            val bridge = QuickJsPluginBridge(
                context = dummyContext,
                onCommitText = {},
                onReplaceInput = {},
                onSelectSchema = {},
                onOpenSettings = { sec -> openedSection.set(sec) },
                pluginStore = store,
                evaluatorFactory = { mockEvaluator },
                resolveString = { id, args -> "$id: ${args.joinToString()}" },
                resolveQuantity = { id, count -> "$id: $count" }
            )
            try {
                val rootMenu = bridge.evaluateBuiltinCommandsSync("/", "microsoft")
                assertTrue(rootMenu.any { it.text == "/plugins" })
                assertTrue(rootMenu.first { it.text == "/plugins" }.comment.startsWith("${R.plurals.service_enabled_plugins}:"))
                assertTrue(rootMenu.any { it.text == "/settings" })

                val pluginCands = bridge.evaluateBuiltinCommandsSync("/plugins", "microsoft")
                assertTrue(pluginCands.isNotEmpty())
                assertEquals("plugins_open_center", pluginCands[0].id)
                assertTrue(pluginCands.any { it.id == "plugin_info_user_snippet_pro" })

                val settingsCands = bridge.evaluateBuiltinCommandsSync("/settings", "microsoft")
                assertEquals(2, settingsCands.size)
                assertTrue(bridge.handlePluginAction(settingsCands[0].action!!))
                assertEquals("plugins_center", openedSection.get())

                val jsCands = bridge.queryJsTranslators("/sig", "", ExpandedInput.EMPTY, "microsoft")
                assertEquals(1, jsCands.size)
                assertEquals("—— Sent via Nexime (android)", jsCands[0].text)
                assertTrue(evaluatedScripts.any { it.contains("__neximeApplyPluginState") })

                val reloaded = bridge.reloadPlugins()
                assertTrue(reloaded.any { it.id == "user_snippet_pro" })
            } finally {
                bridge.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `NeximeAndroidSettingsJsBridge fulfills shared cross-platform settings and plugin contract`() {
        val tempDir = Files.createTempDirectory("nexime_web_bridge_test").toFile()
        try {
            val prefs = InMemorySharedPrefs()
            val store = PortablePluginStore(tempDir)
            val mutations = AtomicInteger(0)
            val bridge = NeximeAndroidSettingsJsBridge(
                context = null,
                prefs = prefs,
                pluginStore = store,
                onStateMutatedOnMain = { mutations.incrementAndGet() }
            )

            val coreInit = JSONObject(bridge.getCoreSettingsJson())
            assertTrue(coreInit.getBoolean("ok"))
            assertEquals("android", coreInit.getString("platform"))
            assertEquals("microsoft", coreInit.getString("schemaId"))

            val coreSaved = JSONObject(
                bridge.saveCoreSettingsJson("""{"schemaId":"xiaohe","typoTolerant":false,"pageSize":8,"uiScale":1.1}""")
            )
            assertEquals("xiaohe", coreSaved.getString("schemaId"))
            assertFalse(coreSaved.getBoolean("typoTolerant"))
            assertEquals(8, coreSaved.getInt("pageSize"))
            assertEquals(110, prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100))

            val installResp = JSONObject(bridge.installPluginJs("snippet.nexplugin.js", sampleUserPluginJs))
            assertTrue(installResp.getBoolean("ok"))
            val epochAfterInstall = prefs.getLong(NeximeInputMethodService.PREF_PLUGIN_EPOCH, 0L)
            assertTrue(epochAfterInstall >= 1L)

            val savePluginResp = JSONObject(
                bridge.savePluginSettingsJson("user_snippet_pro", """{"authorTag":"AndroidHost"}""")
            )
            assertTrue(savePluginResp.getBoolean("ok"))
            assertEquals("AndroidHost", savePluginResp.getJSONObject("values").getString("authorTag"))

            assertTrue(JSONObject(bridge.setPluginEnabled("user_snippet_pro", false)).getBoolean("ok"))
            val listObj = JSONObject(bridge.getPluginsJson())
            val arr = listObj.getJSONArray("plugins")
            var foundDisabled = false
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                if (p.getString("id") == "user_snippet_pro") {
                    foundDisabled = !p.getBoolean("enabled")
                }
            }
            assertTrue(foundDisabled)

            val rmResp = JSONObject(bridge.removePlugin("user_snippet_pro"))
            assertTrue(rmResp.getBoolean("ok"))
            assertTrue(rmResp.getBoolean("removed"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val patch = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) patch[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) patch[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) patch[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) patch[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) patch[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) patch[key] = value }
            override fun remove(key: String?) = apply { if (key != null) patch[key] = REMOVE_SENTINEL }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in patch) if (v === REMOVE_SENTINEL) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        companion object { private val REMOVE_SENTINEL = Any() }
    }
}
