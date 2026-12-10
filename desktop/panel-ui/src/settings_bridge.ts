import type {
  LayoutMode,
  NeximePlatform,
  PluginSettingField,
  PluginSettingsPanel,
  PluginSettingValue,
} from "@nexime/sdk";

export interface SchemaItem {
  id: string;
  name: string;
  shortName: string;
  type: "quanpin" | "shuangpin" | "chiboard" | "wubi";
  description: string;
}

export type OutputScriptMode = "simplified" | "traditional";
export const CLOUD_PINYIN_PROVIDERS = ["auto", "baidu", "bing", "google"] as const;
export type CloudPinyinProvider = typeof CLOUD_PINYIN_PROVIDERS[number];

export interface CoreSettingsState {
  platform: NeximePlatform;
  fcitxManaged?: boolean;
  schemaId: string;
  schemas: SchemaItem[];
  typoTolerant: boolean;
  outputScript: OutputScriptMode;
  pageSize: number;
  layout: LayoutMode;
  uiScale: number;
  cloudPinyin?: { enabled: boolean; provider: CloudPinyinProvider };
  qwenDevice?: "cpu" | "gpu";
}

export interface PluginItemState {
  id: string;
  name: string;
  version: string;
  description: string;
  author?: string;
  filePath?: string;
  origin: "builtin" | "user";
  enabled: boolean;
  platforms: NeximePlatform[];
  triggers: string[];
  settingsSchema: PluginSettingField[];
  settingsValues: Record<string, PluginSettingValue>;
  settingsPanel?: PluginSettingsPanel;
  reloadCount: number;
  hooks: string[];
  error?: string;
}

export interface PluginsListState {
  platform: NeximePlatform;
  totalHotReloads: number;
  plugins: PluginItemState[];
}

/**
 * Native bridge injected on Android WebView (`@JavascriptInterface` as `window.NeximeNativeSettingsBridge`)
 * or desktop native host containers. When absent, automatically falls back to HTTP `fetch("/api/...")`.
 */
export interface NeximeNativeSettingsBridge {
  getCoreSettingsJson(): string;
  saveCoreSettingsJson(json: string): string;
  getPluginsJson(): string;
  setPluginEnabled(pluginId: string, enabled: boolean): string;
  savePluginSettingsJson(pluginId: string, valuesJson: string): string;
  installPluginJs(fileName: string, code: string): string;
  removePlugin(pluginId: string): string;
}

export interface NeximePluginSettingsApi {
  pluginId: string;
  get(key: string): PluginSettingValue | undefined;
  set(key: string, value: PluginSettingValue): void;
  getAll(): Record<string, PluginSettingValue>;
  save(): Promise<void>;
}

declare global {
  interface Window {
    NeximeNativeSettingsBridge?: NeximeNativeSettingsBridge;
    NeximePluginSettingsApi?: NeximePluginSettingsApi;
  }
}

export const DEFAULT_SCHEMAS: SchemaItem[] = [
  {
    id: "microsoft",
    name: "微软双拼",
    shortName: "微拼",
    type: "shuangpin",
    description: "微软双拼方案（; 键为 ing，y=ü/uai，o 引导零声母）",
  },
  {
    id: "xiaohe",
    name: "小鹤双拼",
    shortName: "小鹤",
    type: "shuangpin",
    description: "小鹤双拼方案（双字母零声母 aa/ah/ai/an/ao/ee/ei/en/er/oo/ou）",
  },
  {
    id: "ziranma",
    name: "自然码双拼",
    shortName: "自然",
    type: "shuangpin",
    description: "经典自然码双拼方案（兼容双写与 o 引导零声母）",
  },
  {
    id: "sogou",
    name: "搜狗双拼",
    shortName: "搜狗",
    type: "shuangpin",
    description: "搜狗双拼方案（; 键为 ing，y=ü/uai，o 引导零声母）",
  },
  {
    id: "moqi",
    name: "墨奇双拼",
    shortName: "墨奇",
    type: "shuangpin",
    description: "墨奇音形双拼（鹤形声韵布局 + [ / ` 辅助码筛选）",
  },
  {
    id: "quanpin",
    name: "全拼",
    shortName: "全拼",
    type: "quanpin",
    description: "标准汉语拼音输入方案（支持简拼、模糊音与邻键纠错）",
  },
  {
    id: "chiboard",
    name: "全拼整句 (驰笔实验)",
    shortName: "整句",
    type: "chiboard",
    description: "连续整句流式拼音转换模式（支持中英数混输与整句语境纠错）",
  },
  {
    id: "wubi86",
    name: "五笔86 (极点)",
    shortName: "五笔",
    type: "wubi",
    description: "内核默认内置王码/极点五笔86字词方案（纯本地高速查表，支持 z 键拼音反查）",
  },
  {
    id: "wubi_pinyin",
    name: "五笔拼音混输",
    shortName: "五拼",
    type: "wubi",
    description: "内核默认内置五笔86优先 + 全拼自动混输候选",
  },
];

export const PORTABLE_PLUGIN_STARTER_JS = `// 跨平台便携插件模板 (.nexplugin.js) — 零外部依赖，Linux / Windows / Android 通用！
(function () {
  function definePlugin(plugin) {
    if (typeof globalThis.__neximeRegisterPlugin === "function") {
      globalThis.__neximeRegisterPlugin(plugin);
    }
    return plugin;
  }

  definePlugin({
    id: "quick_memo",
    name: "跨端快捷便签 (Quick Memo)",
    version: "1.0.0",
    author: "Nexime User",
    platforms: ["linux", "windows", "android"],
    triggers: ["/memo"],
    description: "输入 /memo 快速输出跨平台同步的自定义签名与常用语芯片",
    settings: [
      {
        key: "signature",
        label: "常用签名文本",
        description: "输入 /memo 时出现在第 1 顺位的候选内容",
        group: "便签内容",
        type: "string",
        default: "Best regards from Nexime!",
        placeholder: "输入你的常用邮箱、地址或回复语…",
      },
      {
        key: "prefix",
        label: "前缀装饰",
        group: "便签内容",
        type: "select",
        default: "✨ ",
        options: [
          { label: "星光 ✨", value: "✨ " },
          { label: "火箭 🚀", value: "🚀 " },
          { label: "便签 📌", value: "📌 " },
          { label: "无前缀", value: "" },
        ],
      },
      {
        key: "bangCount",
        label: "末尾感叹号数量",
        group: "便签内容",
        type: "number",
        default: 1,
        min: 0,
        max: 5,
        step: 1,
      },
      {
        key: "upperCase",
        label: "自动转为大写字母",
        group: "便签内容",
        type: "boolean",
        default: false,
      },
    ],
    translators: [
      {
        name: "quick_memo_translator",
        mode: "sync",
        priority: 92,
        translate(ctx) {
          if (!ctx.rawInput || !ctx.rawInput.startsWith("/memo")) return [];
          const cfg = ctx.pluginSettings || {};
          const prefix = typeof cfg.prefix === "string" ? cfg.prefix : "✨ ";
          const rawSig = typeof cfg.signature === "string" ? cfg.signature : "Hello Nexime";
          const body = cfg.upperCase ? rawSig.toUpperCase() : rawSig;
          const bangs = "!".repeat(Math.max(0, Math.min(5, Number(cfg.bangCount ?? 1))));
          return [
            {
              id: "quick_memo_primary",
              text: prefix + body + bangs,
              comment: "跨端便签 · " + (ctx.platform || "universal"),
              badges: [{ text: "MEMO", tone: "accent" }],
              score: 215,
              source: "quick_memo",
            },
          ];
        },
      },
    ],
  });
})();
`;

function getNativeBridge(): NeximeNativeSettingsBridge | null {
  if (typeof window !== "undefined" && window.NeximeNativeSettingsBridge) {
    return window.NeximeNativeSettingsBridge;
  }
  return null;
}

function getHttpApiBase(): string {
  if (typeof window !== "undefined") {
    const qOrigin = new URLSearchParams(window.location.search).get("origin");
    if (qOrigin && /^https?:\/\//i.test(qOrigin)) {
      return qOrigin.replace(/\/+$/, "");
    }
    if (
      (window.location.protocol === "http:" || window.location.protocol === "https:") &&
      window.location.host
    ) {
      return window.location.origin.replace(/\/+$/, "");
    }
  }
  return "http://127.0.0.1:18990";
}

function parseBridgeResponse(rawJson: string): Record<string, unknown> {
  if (!rawJson || !rawJson.trim()) return { ok: true };
  const parsed: unknown = JSON.parse(rawJson);
  if (Array.isArray(parsed)) {
    return { ok: true, plugins: parsed };
  }
  if (!parsed || typeof parsed !== "object") {
    return { ok: true };
  }
  const obj = parsed as Record<string, unknown>;
  if (obj.ok === false) {
    throw new Error(typeof obj.error === "string" ? obj.error : "Native bridge call failed");
  }
  return obj;
}

function normalizePlatform(raw: unknown, fallback: NeximePlatform): NeximePlatform {
  if (raw === "android" || raw === "windows" || raw === "linux") return raw;
  return fallback;
}

function normalizeCoreSettings(
  raw: Record<string, unknown>,
  defaultPlatform: NeximePlatform
): CoreSettingsState {
  const rawSchemas = Array.isArray(raw.schemas) ? raw.schemas : [];
  const schemas: SchemaItem[] =
    rawSchemas.length > 0
      ? rawSchemas.map((s) => {
          const item = s as Record<string, unknown>;
          return {
            id: String(item.id || "microsoft"),
            name: String(item.name || item.id || "微软双拼"),
            shortName: String(item.shortName || item.name || "双拼"),
            type:
              item.type === "quanpin" || item.type === "chiboard" || item.type === "wubi"
                ? item.type
                : "shuangpin",
            description: String(item.description || ""),
          };
        })
      : DEFAULT_SCHEMAS;

  const layoutRaw = String(raw.layout || "horizontal");
  const layout: LayoutMode =
    layoutRaw === "vertical" || layoutRaw === "grid" ? layoutRaw : "horizontal";
  const pageSizeNum = Number(raw.pageSize);
  const scaleNum = Number(raw.uiScale);

  const outputScript: OutputScriptMode =
    raw.outputScript === "traditional" ? "traditional" : "simplified";
  const cloud = raw.cloudPinyin && typeof raw.cloudPinyin === "object" && !Array.isArray(raw.cloudPinyin)
    ? raw.cloudPinyin as Partial<NonNullable<CoreSettingsState["cloudPinyin"]>>
    : undefined;
  const provider = CLOUD_PINYIN_PROVIDERS.find((value) => value === cloud?.provider) ?? "auto";

  return {
    platform: normalizePlatform(raw.platform, defaultPlatform),
    schemaId: typeof raw.schemaId === "string" && raw.schemaId ? raw.schemaId : "microsoft",
    schemas,
    typoTolerant: typeof raw.typoTolerant === "boolean" ? raw.typoTolerant : true,
    outputScript,
    pageSize: Number.isFinite(pageSizeNum) ? Math.min(10, Math.max(3, Math.round(pageSizeNum))) : 6,
    layout,
    uiScale: Number.isFinite(scaleNum) ? Math.min(1.5, Math.max(0.75, scaleNum)) : 1.0,
    cloudPinyin: cloud ? { enabled: cloud.enabled !== false, provider } : undefined,
    fcitxManaged: raw.fcitxManaged === true,
    qwenDevice: raw.qwenDevice === "gpu" || raw.qwenDevice === "cpu" ? raw.qwenDevice : undefined,
  };
}

function normalizePluginItem(raw: Record<string, unknown>): PluginItemState {
  const rawSchema = Array.isArray(raw.settingsSchema)
    ? raw.settingsSchema
    : Array.isArray(raw.settings)
      ? raw.settings
      : [];
  const settingsSchema = rawSchema as PluginSettingField[];
  const rawValues =
    raw.settingsValues && typeof raw.settingsValues === "object" && !Array.isArray(raw.settingsValues)
      ? (raw.settingsValues as Record<string, PluginSettingValue>)
      : {};
  const mergedValues: Record<string, PluginSettingValue> = {};
  for (const f of settingsSchema) {
    if (f?.key) {
      mergedValues[f.key] =
        rawValues[f.key] !== undefined ? rawValues[f.key] : f.default;
    }
  }
  for (const [k, v] of Object.entries(rawValues)) {
    if (mergedValues[k] === undefined) {
      mergedValues[k] = v;
    }
  }

  const rawPlatforms = Array.isArray(raw.platforms) ? raw.platforms : [];
  const platforms: NeximePlatform[] =
    rawPlatforms.length > 0
      ? rawPlatforms.filter(
          (p): p is NeximePlatform => p === "linux" || p === "windows" || p === "android"
        )
      : ["linux", "windows", "android"];

  return {
    id: String(raw.id || ""),
    name: String(raw.name || raw.id || "Unnamed Plugin"),
    version: String(raw.version || "1.0.0"),
    description: String(raw.description || ""),
    author: typeof raw.author === "string" ? raw.author : undefined,
    filePath: typeof raw.filePath === "string" ? raw.filePath : undefined,
    origin: raw.origin === "user" ? "user" : "builtin",
    enabled: raw.enabled !== false,
    platforms,
    triggers: Array.isArray(raw.triggers) ? raw.triggers.map(String) : [],
    settingsSchema,
    settingsValues: mergedValues,
    settingsPanel:
      raw.settingsPanel &&
      typeof raw.settingsPanel === "object" &&
      typeof (raw.settingsPanel as { html?: unknown }).html === "string"
        ? (raw.settingsPanel as PluginSettingsPanel)
        : undefined,
    reloadCount: Number(raw.reloadCount) || 0,
    hooks: Array.isArray(raw.hooks) ? raw.hooks.map(String) : [],
    error: typeof raw.error === "string" && raw.error ? raw.error : undefined,
  };
}

export class CrossPlatformSettingsClient {
  isNativeBridge(): boolean {
    return getNativeBridge() !== null;
  }

  private async httpJson(
    endpoint: string,
    method: "GET" | "POST" = "GET",
    body?: Record<string, unknown>
  ): Promise<Record<string, unknown>> {
    const resp = await fetch(`${getHttpApiBase()}${endpoint}`, {
      method,
      headers: body ? { "Content-Type": "application/json" } : undefined,
      body: body ? JSON.stringify(body) : undefined,
    });
    const data = (await resp.json().catch(() => ({}))) as Record<string, unknown>;
    if (!resp.ok || data.ok === false) {
      throw new Error(
        typeof data.error === "string" ? data.error : `HTTP ${resp.status} on ${endpoint}`
      );
    }
    return data;
  }

  async getCoreSettings(): Promise<CoreSettingsState> {
    const native = getNativeBridge();
    if (native) {
      const obj = parseBridgeResponse(native.getCoreSettingsJson());
      return normalizeCoreSettings(obj, "android");
    }
    const obj = await this.httpJson("/api/settings", "GET");
    return normalizeCoreSettings(obj, "linux");
  }

  async saveCoreSettings(
    patch: Partial<Omit<CoreSettingsState, "platform" | "schemas">>
  ): Promise<CoreSettingsState> {
    const native = getNativeBridge();
    if (native) {
      const obj = parseBridgeResponse(native.saveCoreSettingsJson(JSON.stringify(patch)));
      if (typeof obj.schemaId === "string") {
        return normalizeCoreSettings(obj, "android");
      }
      return this.getCoreSettings();
    }
    const obj = await this.httpJson("/api/settings", "POST", patch as Record<string, unknown>);
    return normalizeCoreSettings(obj, "linux");
  }

  async getPlugins(): Promise<PluginsListState> {
    const native = getNativeBridge();
    if (native) {
      const obj = parseBridgeResponse(native.getPluginsJson());
      const rawList = Array.isArray(obj.plugins) ? obj.plugins : [];
      return {
        platform: normalizePlatform(obj.platform, "android"),
        totalHotReloads: Number(obj.totalHotReloads) || 0,
        plugins: rawList
          .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === "object"))
          .map(normalizePluginItem),
      };
    }
    const obj = await this.httpJson("/api/plugins", "GET");
    const rawList = Array.isArray(obj.plugins) ? obj.plugins : [];
    return {
      platform: normalizePlatform(obj.platform, "linux"),
      totalHotReloads: Number(obj.totalHotReloads) || 0,
      plugins: rawList
        .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === "object"))
        .map(normalizePluginItem),
    };
  }

  async setPluginEnabled(pluginId: string, enabled: boolean): Promise<void> {
    const native = getNativeBridge();
    if (native) {
      parseBridgeResponse(native.setPluginEnabled(pluginId, enabled));
      return;
    }
    await this.httpJson("/api/plugins/toggle", "POST", { id: pluginId, enabled });
  }

  async savePluginSettings(
    pluginId: string,
    values: Record<string, PluginSettingValue>
  ): Promise<Record<string, PluginSettingValue>> {
    const native = getNativeBridge();
    if (native) {
      const obj = parseBridgeResponse(
        native.savePluginSettingsJson(pluginId, JSON.stringify(values))
      );
      if (obj.values && typeof obj.values === "object" && !Array.isArray(obj.values)) {
        return obj.values as Record<string, PluginSettingValue>;
      }
      return values;
    }
    const obj = await this.httpJson("/api/plugins/settings", "POST", { id: pluginId, values });
    return (obj.values as Record<string, PluginSettingValue>) ?? values;
  }

  async installPlugin(fileName: string, code: string): Promise<PluginItemState | null> {
    const native = getNativeBridge();
    if (native) {
      const obj = parseBridgeResponse(native.installPluginJs(fileName, code));
      return obj.plugin && typeof obj.plugin === "object"
        ? normalizePluginItem(obj.plugin as Record<string, unknown>)
        : null;
    }
    const obj = await this.httpJson("/api/plugins/install", "POST", { fileName, code });
    return obj.plugin && typeof obj.plugin === "object"
      ? normalizePluginItem(obj.plugin as Record<string, unknown>)
      : null;
  }

  async removePlugin(pluginId: string): Promise<void> {
    const native = getNativeBridge();
    if (native) {
      parseBridgeResponse(native.removePlugin(pluginId));
      return;
    }
    await this.httpJson("/api/plugins/remove", "POST", { id: pluginId });
  }
}
