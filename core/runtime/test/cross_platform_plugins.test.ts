import { useIsolatedEnvironment } from "./isolated_environment";
import { describe, expect, test } from "bun:test";
import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import {
  definePlugin,
  type NeximePlugin,
  type PluginSettingValue,
  type RenderState,
} from "@nexime/sdk";
import { CrossPlatformSettingsClient } from "../../../desktop/panel-ui/src/settings_bridge";
import { bundlePortablePlugin } from "../../../desktop/linux/nexime-cli";
import { loadUserConfig } from "../src/config";
import { NeximePipeline } from "../src/pipeline";
import { PluginHost, type PluginDiagnosticInfo } from "../src/plugin_host";
import { PluginSettingsStore } from "../src/plugin_settings_store";
import acgPreviewPlugin from "../src/plugins/acg_preview";
import calcPlugin from "../src/plugins/calc";
import { resolveCloudLlmConfig } from "../src/plugins/cloud_llm";
import correctorPlugin from "../src/plugins/corrector";
import { NeximeServer } from "../src/server";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";
import { SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";
import { UserDictTranslator } from "../src/translators/user_dict";
import { JsonLineSocketClient } from "./verify_core_helpers";

useIsolatedEnvironment();

describe("Cross-Platform Plugin SDK, Settings Store, Bundler & Unified Settings API", () => {
  test("definePlugin registers into globalThis.__neximeRegisterPlugin when present", () => {
    const g = globalThis as { __neximeRegisterPlugin?: (p: NeximePlugin) => void };
    const prev = g.__neximeRegisterPlugin;
    const captured: NeximePlugin[] = [];
    g.__neximeRegisterPlugin = (p) => captured.push(p);
    try {
      const p = definePlugin({
        id: "portable_hook_test",
        name: "Portable Hook Test",
        platforms: ["linux", "windows", "android"],
        triggers: ["/portable"],
      });
      expect(p.id).toBe("portable_hook_test");
      expect(captured).toHaveLength(1);
      expect(captured[0]).toBe(p);
    } finally {
      if (prev === undefined) delete g.__neximeRegisterPlugin;
      else g.__neximeRegisterPlugin = prev;
    }
  });

  test("PluginSettingsStore resolves defaults, validates overrides, persists, and triggers onSettingsChange", async () => {
    const tmpDir = `/tmp/nexime-plg-store-${process.pid}-${Date.now()}`;
    mkdirSync(tmpDir, { recursive: true });
    const storeFile = path.join(tmpDir, "plugin_settings.json");

    try {
      const changeEvents: Array<Record<string, PluginSettingValue>> = [];
      const demoPlugin = definePlugin({
        id: "demo_cfg",
        name: "Demo Configurable Plugin",
        defaultEnabled: true,
        settings: [
          { key: "flag", label: "Flag", type: "boolean", default: true },
          { key: "count", label: "Count", type: "number", default: 5, min: 1, max: 10 },
          {
            key: "mode",
            label: "Mode",
            type: "select",
            default: "fast",
            options: [
              { label: "Fast", value: "fast" },
              { label: "Deep", value: "deep" },
            ],
          },
          { key: "accent", label: "Accent", type: "color", default: "#3b82f6" },
          { key: "apiKey", label: "API Key", type: "secret", default: "" },
        ],
        onSettingsChange(resolved) {
          changeEvents.push({ ...resolved });
        },
      });

      const store = new PluginSettingsStore({ persistConfig: true, filePath: storeFile });
      expect(store.isPluginEnabled(demoPlugin)).toBe(true);
      expect(store.resolveSettings(demoPlugin)).toEqual({
        flag: true,
        count: 5,
        mode: "fast",
        accent: "#3b82f6",
        apiKey: "",
      });

      const updated = await store.updatePluginSettings(demoPlugin, {
        flag: false,
        count: 999, // clamped to max=10
        mode: "invalid_choice", // falls back to default "fast"
        accent: "#EC4899",
        apiKey: "sk-secret-123",
        customPanelKey: "extra_val",
      });

      expect(updated).toEqual({
        flag: false,
        count: 10,
        mode: "fast",
        accent: "#ec4899",
        apiKey: "sk-secret-123",
        customPanelKey: "extra_val",
      });
      expect(changeEvents).toHaveLength(1);
      expect(changeEvents[0].count).toBe(10);
      expect(existsSync(storeFile)).toBe(true);

      store.setPluginEnabled(demoPlugin, false);

      // Reload from disk into a fresh store instance
      const reloadedStore = new PluginSettingsStore({ persistConfig: true, filePath: storeFile });
      expect(reloadedStore.isPluginEnabled(demoPlugin)).toBe(false);
      expect(reloadedStore.resolveSettings(demoPlugin)).toEqual(updated);

      // In-memory store must never touch disk
      const memFile = path.join(tmpDir, "should_not_exist.json");
      const memStore = new PluginSettingsStore({ persistConfig: false, filePath: memFile });
      await memStore.updatePluginSettings(demoPlugin, { count: 3 });
      expect(existsSync(memFile)).toBe(false);
      expect(memStore.resolveSettings(demoPlugin).count).toBe(3);
    } finally {
      rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  test("Built-in plugins (calc, corrector, cloud_llm, acg_preview) honor ctx.pluginSettings", async () => {
    const abort = new AbortController();

    // 1. calc: angleUnit=deg -> sin(90) === 1; showRadix=false -> omits HEX/BIN
    const calcTrans = calcPlugin.translators![0];
    const degCands = (await calcTrans.translate({
      ic: "t",
      program: "test",
      surroundingCtx: "",
      rawInput: "/calc sin(90)",
      segments: [
        {
          tag: "command",
          raw: "/calc sin(90)",
          expandedPinyin: "",
          displayPreedit: "/calc sin(90)",
          commandName: "calc",
          commandArgs: "sin(90)",
        },
      ],
      schemaId: "quanpin",
      typoTolerant: true,
      signal: abort.signal,
      platform: "linux",
      pluginSettings: { angleUnit: "deg", precision: 6, showRadix: false },
    })) as RenderState["candidates"];
    expect(degCands[0]?.text).toBe("1");
    expect(degCands.some((c) => c.id === "calc_hex")).toBe(false);

    // 2. corrector: enableTypoBadge=true attaches badge; enableTypoComment=false skips typo note
    const corrFilter = correctorPlugin.filters![0];
    const badged = corrFilter.filter(
      [{ id: "1", text: "曾今", comment: "", score: 100, source: "lexicon" }],
      {
        ic: "t",
        program: "test",
        surroundingCtx: "",
        rawInput: "cengjin",
        segments: [
          {
            tag: "pinyin",
            raw: "cengjin",
            expandedPinyin: "ceng'jin",
            displayPreedit: "ceng'jin",
            syllables: ["ceng", "jin"],
          },
        ],
        schemaId: "quanpin",
        typoTolerant: true,
        signal: abort.signal,
        pluginSettings: { enableTypoComment: true, enableTypoBadge: true },
      }
    ) as RenderState["candidates"];
    expect(badged[0]?.comment).toBe("→ 曾经");
    expect(badged[0]?.badges?.[0]?.text).toBe("正字");

    // 3. cloud_llm: resolveCloudLlmConfig reads pluginSettings
    const prevEnv = process.env.NEXIME_CLOUD_LLM_CONFIG;
    delete process.env.NEXIME_CLOUD_LLM_CONFIG;
    try {
      const resolvedLlm = resolveCloudLlmConfig({
        endpoint: "https://api.example.com/v1/chat/completions",
        apiKey: "sk-unit-test",
        model: "qwen-turbo",
        timeoutMs: 2500,
        hint: "单元测试",
      });
      expect(resolvedLlm).not.toBeNull();
      expect(resolvedLlm?.model).toBe("qwen-turbo");
      expect(resolvedLlm?.timeoutMs).toBe(2500);
      expect(resolvedLlm?.hint).toBe("单元测试");
    } finally {
      if (prevEnv !== undefined) process.env.NEXIME_CLOUD_LLM_CONFIG = prevEnv;
    }

    // 4. acg_preview: honors accentColor & showQuote=false and declares settingsPanel
    expect(acgPreviewPlugin.settingsPanel?.html).toContain("NeximePluginSettingsApi");
    const acgCands = await acgPreviewPlugin.translators![0].translate({
      ic: "t",
      program: "test",
      surroundingCtx: "",
      rawInput: "/wiki 香风智乃",
      segments: [
        {
          tag: "command",
          raw: "/wiki 香风智乃",
          expandedPinyin: "",
          displayPreedit: "/wiki 香风智乃",
          commandName: "wiki",
          commandArgs: "香风智乃",
        },
      ],
      schemaId: "quanpin",
      typoTolerant: true,
      signal: abort.signal,
      pluginSettings: { showQuote: false, showTags: true, accentColor: "#ec4899" },
    });
    expect(acgCands[0]?.rich?.html).not.toContain("nx-acg-quote");
  });

  test("NeximeServer /settings, /api/settings, /api/plugins/*, disable/enable, and portable bundler E2E", async () => {
    const tmpDir = `/tmp/nexime-xplat-e2e-${process.pid}-${Date.now()}`;
    const userPluginsDir = path.join(tmpDir, "user-plugins");
    const srcDir = path.join(tmpDir, "plugin-src");
    const sockPath = path.join(tmpDir, "nexime.sock");
    const cfgPath = path.join(tmpDir, "config.json");
    mkdirSync(userPluginsDir, { recursive: true });
    mkdirSync(srcDir, { recursive: true });

    const prevConfigEnv = process.env.NEXIME_CONFIG_PATH;
    process.env.NEXIME_CONFIG_PATH = cfgPath;

    const userDict = new UserDictTranslator(path.join(tmpDir, "user_dict.sqlite"));
    const lexicon = new SqliteLexiconTranslator();
    const qwenDaemon = new QwenDaemonTranslator({
      socketPath: path.join(tmpDir, "nonexistent-qwen.sock"),
    });
    const pluginHost = new PluginHost({
      userDir: userPluginsDir,
      persistConfig: true,
      settingsFilePath: path.join(tmpDir, "plugin_settings.json"),
    });
    const pipeline = new NeximePipeline({
      pluginHost,
      userDict,
      lexicon,
      qwenDaemon,
      defaultSchemaId: "microsoft",
      persistConfig: true,
    });
    const server = new NeximeServer({
      unixSocketPath: sockPath,
      host: "127.0.0.1",
      port: 0,
      pipeline,
    });

    await server.start();
    const baseUrl = `http://127.0.0.1:${server.port}`;

    try {
      // 1. GET /settings serves HTML
      const settingsHtmlResp = await fetch(`${baseUrl}/settings`);
      expect(settingsHtmlResp.status).toBe(200);
      expect(settingsHtmlResp.headers.get("content-type")).toContain("text/html");
      const htmlBody = await settingsHtmlResp.text();
      expect(htmlBody).toContain("Nexime");

      // 2. GET & POST /api/settings updates core preferences and persists config.json
      const initSettings = (await (await fetch(`${baseUrl}/api/settings`)).json()) as {
        platform: string;
        schemaId: string;
        schemas: Array<{ id: string }>;
        typoTolerant: boolean;
        pageSize: number;
        layout: string;
        uiScale: number;
        qwenDevice: string;
      };
      expect(initSettings.platform).toBe("linux");
      expect(initSettings.qwenDevice).toBe("cpu");
      expect(initSettings.schemas.some((s) => s.id === "chiboard")).toBe(true);

      const updatedSettings = (await (
        await fetch(`${baseUrl}/api/settings`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            schemaId: "xiaohe",
            typoTolerant: false,
            pageSize: 8,
            layout: "vertical",
            uiScale: 1.15,
            qwenDevice: "gpu",
          }),
        })
      ).json()) as typeof initSettings;
      expect(updatedSettings.schemaId).toBe("xiaohe");
      expect(updatedSettings.typoTolerant).toBe(false);
      expect(updatedSettings.pageSize).toBe(8);
      expect(updatedSettings.layout).toBe("vertical");
      expect(updatedSettings.uiScale).toBe(1.15);
      expect(updatedSettings.qwenDevice).toBe("gpu");
      const badDevice = await fetch(`${baseUrl}/api/settings`, {
        method: "POST",
        body: JSON.stringify({ qwenDevice: "cuda" }),
      });
      expect(badDevice.status).toBe(400);

      const savedCfgDisk = JSON.parse(readFileSync(cfgPath, "utf8")) as {
        schemaId: string;
        pageSize: number;
        layout: string;
        qwenDevice: string;
      };
      expect(savedCfgDisk.schemaId).toBe("xiaohe");
      expect(savedCfgDisk.pageSize).toBe(8);
      expect(savedCfgDisk.layout).toBe("vertical");
      expect(savedCfgDisk.qwenDevice).toBe("gpu");
      expect(loadUserConfig().qwenDevice).toBe("gpu");

      // 3. /settings and /plugins slash commands expose the shared settings URL
      const slashSettings = pipeline.simulateInput({ ic: "ic_slash", input: "/settings" });
      expect(slashSettings.candidates[0]?.text).toBe(`${baseUrl}/settings`);

      // 4. GET /api/plugins & POST /api/plugins/toggle disables & re-enables `calc`
      const pluginsList = (await (await fetch(`${baseUrl}/api/plugins`)).json()) as {
        platform: string;
        plugins: PluginDiagnosticInfo[];
      };
      expect(pluginsList.platform).toBe("linux");
      const calcDiag = pluginsList.plugins.find((p) => p.id === "calc");
      expect(calcDiag?.enabled).toBe(true);
      expect(calcDiag?.settingsSchema.length).toBeGreaterThanOrEqual(3);

      await fetch(`${baseUrl}/api/plugins/toggle`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: "calc", enabled: false }),
      });
      const disabledCalcState = pipeline.simulateInput({ ic: "ic_calc", input: "/calc 2+3" });
      expect(disabledCalcState.candidates.some((c) => c.source === "calc")).toBe(false);

      await fetch(`${baseUrl}/api/plugins/toggle`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: "calc", enabled: true }),
      });
      const enabledCalcState = pipeline.simulateInput({ ic: "ic_calc", input: "/calc 2+3" });
      expect(enabledCalcState.candidates[0]?.text).toBe("5");

      // 5. Bundle a TypeScript @nexime/sdk plugin into a zero-import portable .nexplugin.js and install via /api/plugins/install
      const tsPluginEntry = path.join(srcDir, "portable_snippet.ts");
      const bundledOut = path.join(srcDir, "portable_snippet.nexplugin.js");
      writeFileSync(
        tsPluginEntry,
        `import { definePlugin } from "@nexime/sdk";
let lastGreeting = "Hello Cross-Platform";
export default definePlugin({
  id: "portable_snippet",
  name: "Portable Snippet",
  version: "1.2.0",
  platforms: ["linux", "windows", "android"],
  triggers: ["/snip"],
  settings: [
    { key: "greeting", label: "Greeting", type: "string", default: "Hello Cross-Platform" },
    { key: "times", label: "Repeat", type: "number", default: 1, min: 1, max: 4 }
  ],
  onSettingsChange(s) {
    lastGreeting = String(s.greeting || "");
  },
  translators: [{
    name: "snip_t",
    mode: "sync",
    priority: 95,
    translate(ctx) {
      if (!ctx.rawInput.startsWith("/snip")) return [];
      const n = Number(ctx.pluginSettings?.times ?? 1);
      const msg = Array(n).fill(String(ctx.pluginSettings?.greeting ?? lastGreeting)).join(" | ");
      return [{
        id: "snip_1",
        text: msg,
        comment: String(ctx.platform || ""),
        score: 240,
        source: "portable_snippet"
      }];
    }
  }]
});\n`,
        "utf8"
      );

      const bundleRes = await bundlePortablePlugin(tsPluginEntry, bundledOut);
      expect(existsSync(bundleRes.outPath)).toBe(true);
      expect(bundleRes.code).not.toMatch(/^\s*import\s+/m);
      expect(bundleRes.code).not.toMatch(/^\s*export\s+/m);

      const installResp = (await (
        await fetch(`${baseUrl}/api/plugins/install`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            fileName: "portable_snippet.nexplugin.js",
            code: bundleRes.code,
          }),
        })
      ).json()) as { ok: boolean; plugin: PluginDiagnosticInfo };
      expect(installResp.ok).toBe(true);
      expect(installResp.plugin.id).toBe("portable_snippet");
      expect(installResp.plugin.triggers).toEqual(["/snip"]);

      const snipDefault = pipeline.simulateInput({ ic: "ic_snip", input: "/snip" });
      expect(snipDefault.candidates[0]?.text).toBe("Hello Cross-Platform");
      expect(snipDefault.candidates[0]?.comment).toBe("linux");

      // Update portable plugin settings via /api/plugins/settings
      const savePlgSettings = (await (
        await fetch(`${baseUrl}/api/plugins/settings`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            id: "portable_snippet",
            values: { greeting: "Write Once Run Everywhere", times: 2 },
          }),
        })
      ).json()) as { ok: boolean; values: Record<string, PluginSettingValue> };
      expect(savePlgSettings.ok).toBe(true);

      const snipUpdated = pipeline.simulateInput({ ic: "ic_snip", input: "/snip" });
      expect(snipUpdated.candidates[0]?.text).toBe(
        "Write Once Run Everywhere | Write Once Run Everywhere"
      );

      // Remove user plugin via /api/plugins/remove
      const removeResp = (await (
        await fetch(`${baseUrl}/api/plugins/remove`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id: "portable_snippet" }),
        })
      ).json()) as { ok: boolean; removed: boolean };
      expect(removeResp.ok).toBe(true);
      expect(removeResp.removed).toBe(true);
      expect(pluginHost.getPluginById("portable_snippet")).toBeUndefined();

      const conn = await JsonLineSocketClient.connect(sockPath);
      try {
        expect(await conn.request({ type: "get_fcitx_settings" })).toMatchObject({
          type: "fcitx_settings_snapshot",
          fcitxSettings: {
            schemaId: "xiaohe", typoTolerant: false, pageSize: 8,
            layout: "vertical", uiScale: 1.15, qwenDevice: "gpu",
            qwenEnabled: true, asyncPlugins: true,
          },
        });
        expect(pipeline.sessions.fcitxManaged).toBe(false);
        const settings = {
          schemaId: "quanpin", typoTolerant: true, outputScript: "traditional",
          pageSize: 7, layout: "horizontal", uiScale: 1.2,
          cloudPinyin: { enabled: false, provider: "bing" },
          qwenEnabled: false, qwenDevice: "cpu", asyncPlugins: false, llmSuggest: false,
        };
        expect(await conn.request({ type: "fcitx_settings", fcitxSettings: { ...settings, pageSize: 1 } }))
          .toEqual({ type: "error", error: "invalid_fcitx_settings" });
        expect(await conn.request({ type: "fcitx_settings", fcitxSettings: settings }))
          .toEqual({ type: "fcitx_settings_ack" });
        expect(await conn.request({ type: "get_fcitx_settings" }))
          .toEqual({ type: "fcitx_settings_snapshot", fcitxSettings: settings });
        const native = await (await fetch(`${baseUrl}/api/settings`)).json();
        expect(native).toMatchObject({ fcitxManaged: true, cloudPinyin: settings.cloudPinyin, schemaId: "quanpin", qwenDevice: "cpu" });
        const webOverride = await fetch(`${baseUrl}/api/settings`, {
          method: "POST", body: JSON.stringify({ qwenDevice: "gpu" }),
        });
        expect(webOverride.status).toBe(409);
        expect(loadUserConfig().qwenDevice).toBe("gpu");

        await conn.request({ type: "key_event", source: "fcitx5", ic: "fcitx-settings-test", key: "Shift", sym: 65505 });
        const nativeHelp = pipeline.simulateInput({ ic: "fcitx-settings-test", input: "/settings" });
        expect(nativeHelp.candidates[0]?.text).toContain("Fcitx5");
        expect(nativeHelp.candidates.some((candidate) => candidate.text.includes("http"))).toBe(false);
        expect(pipeline.simulateInput({ ic: "playground-settings-test", input: "/settings" }).candidates[0]?.text)
          .toContain("/settings");
      } finally {
        conn.close();
      }
    } finally {
      if (prevConfigEnv === undefined) delete process.env.NEXIME_CONFIG_PATH;
      else process.env.NEXIME_CONFIG_PATH = prevConfigEnv;
      await server.stop();
      rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  test("CrossPlatformSettingsClient auto-detects window.NeximeNativeSettingsBridge (Android WebView contract)", async () => {
    const calls: string[] = [];
    const gWin = globalThis as unknown as {
      window?: { NeximeNativeSettingsBridge?: Record<string, (...args: unknown[]) => string> };
    };
    const prevWin = gWin.window;

    gWin.window = {
      NeximeNativeSettingsBridge: {
        getCoreSettingsJson: () => {
          calls.push("getCoreSettingsJson");
          return JSON.stringify({
            platform: "android",
            schemaId: "chiboard",
            typoTolerant: true,
            pageSize: 5,
            layout: "horizontal",
            uiScale: 1.0,
          });
        },
        saveCoreSettingsJson: (json: unknown) => {
          calls.push(`saveCoreSettingsJson:${String(json)}`);
          const patch = JSON.parse(String(json)) as Record<string, unknown>;
          return JSON.stringify({
            ok: true,
            platform: "android",
            schemaId: patch.schemaId ?? "chiboard",
            typoTolerant: true,
            pageSize: 5,
            layout: "horizontal",
            uiScale: 1.0,
          });
        },
        getPluginsJson: () => {
          calls.push("getPluginsJson");
          return JSON.stringify({
            platform: "android",
            plugins: [
              {
                id: "quick_memo",
                name: "Quick Memo",
                version: "1.0.0",
                origin: "user",
                enabled: true,
                settings: [{ key: "signature", label: "Sig", type: "string", default: "Hi Android" }],
                settingsValues: { signature: "Hi Android" },
              },
            ],
          });
        },
        setPluginEnabled: (id: unknown, enabled: unknown) => {
          calls.push(`setPluginEnabled:${String(id)}:${String(enabled)}`);
          return JSON.stringify({ ok: true });
        },
        savePluginSettingsJson: (id: unknown, valuesJson: unknown) => {
          calls.push(`savePluginSettingsJson:${String(id)}:${String(valuesJson)}`);
          return JSON.stringify({ ok: true, values: JSON.parse(String(valuesJson)) });
        },
        installPluginJs: (fileName: unknown, _code: unknown) => {
          calls.push(`installPluginJs:${String(fileName)}`);
          return JSON.stringify({
            ok: true,
            plugin: { id: "installed_android", name: "Installed Android", origin: "user" },
          });
        },
        removePlugin: (id: unknown) => {
          calls.push(`removePlugin:${String(id)}`);
          return JSON.stringify({ ok: true });
        },
      },
    };

    try {
      const client = new CrossPlatformSettingsClient();
      expect(client.isNativeBridge()).toBe(true);

      const core = await client.getCoreSettings();
      expect(core.platform).toBe("android");
      expect(core.schemaId).toBe("chiboard");
      expect(core.schemas.length).toBe(9);

      const updatedCore = await client.saveCoreSettings({ schemaId: "xiaohe" });
      expect(updatedCore.schemaId).toBe("xiaohe");

      const plg = await client.getPlugins();
      expect(plg.platform).toBe("android");
      expect(plg.plugins[0]?.id).toBe("quick_memo");
      expect(plg.plugins[0]?.settingsSchema[0]?.key).toBe("signature");

      await client.setPluginEnabled("quick_memo", false);
      const savedVals = await client.savePluginSettings("quick_memo", { signature: "Updated!" });
      expect(savedVals.signature).toBe("Updated!");

      const installed = await client.installPlugin("demo.nexplugin.js", "definePlugin({id:'x'})");
      expect(installed?.id).toBe("installed_android");

      await client.removePlugin("installed_android");
      expect(calls).toEqual([
        "getCoreSettingsJson",
        'saveCoreSettingsJson:{"schemaId":"xiaohe"}',
        "getPluginsJson",
        "setPluginEnabled:quick_memo:false",
        'savePluginSettingsJson:quick_memo:{"signature":"Updated!"}',
        "installPluginJs:demo.nexplugin.js",
        "removePlugin:installed_android",
      ]);
    } finally {
      if (prevWin === undefined) delete gWin.window;
      else gWin.window = prevWin;
    }
  });
});
