import {
  existsSync,
  mkdirSync,
  readdirSync,
  rmSync,
  statSync,
  watch,
  writeFileSync,
  type FSWatcher,
} from "node:fs";
import path from "node:path";
import type {
  NeximeFilter,
  NeximePlugin,
  NeximeProcessor,
  NeximeSegmentor,
  NeximeTranslator,
  PanelWidget,
  PluginActionContext,
  PluginSettingField,
  PluginSettingsPanel,
  PluginSettingValue,
  RichCandidate,
  TranslationContext,
} from "@nexime/sdk";
import { getUserPluginsDir } from "./paths";
import {
  copyImageToWaylandClipboard,
  ensureSdkResolverRegistered,
  ensureUserPluginSdkSymlink,
  getRuntimePlatform,
  isSupportedPluginFilename,
  sanitizeUserPluginFilename,
  withTimeout,
} from "./plugin_host_helpers";
import { PluginSettingsStore } from "./plugin_settings_store";
import acgPreviewPlugin from "./plugins/acg_preview";
import calcPlugin from "./plugins/calc";
import cloudLlmPlugin from "./plugins/cloud_llm";
import correctorPlugin from "./plugins/corrector";
import kaomojiPlugin from "./plugins/kaomoji";
import rimeToolsPlugin from "./plugins/rime_tools";
import schemaCmdPlugin from "./plugins/schema_cmd";
import stickersPlugin from "./plugins/stickers";
import widgetsPlugin from "./plugins/widgets";

export { copyImageToWaylandClipboard, getRuntimePlatform };

const BUILTIN_PLUGIN_ENTRIES: ReadonlyArray<{
  fileName: string;
  plugin: NeximePlugin;
}> = [
  { fileName: "acg_preview.ts", plugin: acgPreviewPlugin },
  { fileName: "calc.ts", plugin: calcPlugin },
  { fileName: "cloud_llm.ts", plugin: cloudLlmPlugin },
  { fileName: "corrector.ts", plugin: correctorPlugin },
  { fileName: "kaomoji.ts", plugin: kaomojiPlugin },
  { fileName: "rime_tools.ts", plugin: rimeToolsPlugin },
  { fileName: "schema_cmd.ts", plugin: schemaCmdPlugin },
  { fileName: "stickers.ts", plugin: stickersPlugin },
  { fileName: "widgets.ts", plugin: widgetsPlugin },
];

export const BUILTIN_PLUGINS: ReadonlyArray<NeximePlugin> =
  BUILTIN_PLUGIN_ENTRIES.map((entry) => entry.plugin);

export interface LoadedPluginRecord {
  id: string;
  name: string;
  version: string;
  description: string;
  filePath: string;
  origin: "builtin" | "user";
  loadedAt: number;
  reloadCount: number;
  error?: string;
  plugin: NeximePlugin;
}

export interface PluginDiagnosticInfo {
  id: string;
  name: string;
  version: string;
  description: string;
  author?: string;
  filePath: string;
  origin: "builtin" | "user";
  enabled: boolean;
  platforms: Array<"linux" | "windows" | "android">;
  triggers: string[];
  settingsSchema: PluginSettingField[];
  settingsValues: Record<string, PluginSettingValue>;
  settingsPanel?: PluginSettingsPanel;
  loadedAt: number;
  reloadCount: number;
  hooks: string[];
  error?: string;
}

let activeHostInstance: PluginHost | null = null;

export function getActivePluginDiagnostics(): PluginDiagnosticInfo[] {
  return activeHostInstance ? activeHostInstance.getDiagnostics() : [];
}

export function getTotalHotReloadCount(): number {
  return activeHostInstance ? activeHostInstance.totalHotReloads : 0;
}

export class PluginHost {
  private builtinDir: string;
  private customBuiltinDir: boolean;
  private userDir: string;
  readonly settingsStore: PluginSettingsStore;
  readonly hasExplicitPersistOption: boolean;
  readonly platform: "linux" | "windows" = getRuntimePlatform();

  private byFile = new Map<string, LoadedPluginRecord>();
  private watchers: FSWatcher[] = [];
  private debounceTimers = new Map<string, ReturnType<typeof setTimeout>>();
  private reloadChains = new Map<string, Promise<LoadedPluginRecord | null>>();
  private closed = false;
  public totalHotReloads = 0;
  public onReloadCallback?: (info: LoadedPluginRecord) => void;

  constructor(options?: {
    builtinDir?: string;
    userDir?: string;
    persistConfig?: boolean;
    settingsFilePath?: string;
    settingsStore?: PluginSettingsStore;
  }) {
    ensureSdkResolverRegistered();
    this.customBuiltinDir = Boolean(options?.builtinDir);
    this.builtinDir = path.resolve(
      options?.builtinDir || path.resolve(import.meta.dir, "plugins")
    );
    this.userDir = path.resolve(options?.userDir || getUserPluginsDir());
    this.hasExplicitPersistOption =
      options?.persistConfig !== undefined ||
      options?.settingsFilePath !== undefined ||
      options?.settingsStore !== undefined;
    this.settingsStore =
      options?.settingsStore ??
      new PluginSettingsStore({
        persistConfig: options?.persistConfig,
        filePath: options?.settingsFilePath,
      });
    activeHostInstance = this;
  }

  setPersistConfig(persist: boolean): void {
    this.settingsStore.setPersistConfig(persist);
  }

  getUserDir(): string {
    return this.userDir;
  }

  async init(): Promise<void> {
    this.closed = false;
    if (this.customBuiltinDir || !this.builtinDir.startsWith("/$bunfs")) {
      try {
        mkdirSync(this.builtinDir, { recursive: true });
      } catch {
        // ignore if read-only / bundled virtual fs
      }
    }
    try {
      mkdirSync(this.userDir, { recursive: true });
      ensureUserPluginSdkSymlink(this.userDir);
    } catch {
      // ignore if read-only user config dir
    }

    if (!this.customBuiltinDir) {
      await this.registerStaticBuiltins();
    }
    await this.scanDirectory(this.builtinDir, "builtin");
    await this.scanDirectory(this.userDir, "user");

    if (!this.closed) {
      this.watchDirectory(this.builtinDir, "builtin");
      this.watchDirectory(this.userDir, "user");
    }
  }

  private async registerStaticBuiltins(): Promise<void> {
    for (const { fileName, plugin } of BUILTIN_PLUGIN_ENTRIES) {
      if (this.closed) return;
      const filePath = path.resolve(this.builtinDir, fileName);
      if (this.byFile.has(filePath)) continue;
      try {
        if (plugin.onLoad) {
          await plugin.onLoad();
        }
        await this.settingsStore.syncLoadedPlugin(plugin);
        this.byFile.set(filePath, {
          id: plugin.id,
          name: plugin.name || plugin.id,
          version: plugin.version || "0.1.0",
          description: plugin.description || "",
          filePath,
          origin: "builtin",
          loadedAt: Date.now(),
          reloadCount: 0,
          plugin,
        });
      } catch (err) {
        console.error(`[PluginHost] Builtin plugin ${plugin.id} onLoad error:`, err);
      }
    }
  }

  private async scanDirectory(dir: string, origin: "builtin" | "user"): Promise<void> {
    if (!existsSync(dir)) return;
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (this.closed) return;
      if (entry.isFile() && isSupportedPluginFilename(entry.name)) {
        const fullPath = path.resolve(dir, entry.name);
        if (this.byFile.has(fullPath)) continue;
        await this.loadPluginFile(fullPath, origin, false);
      }
    }
  }

  private watchDirectory(dir: string, origin: "builtin" | "user"): void {
    if (!existsSync(dir)) return;
    try {
      const watcher = watch(dir, (_eventType, filename) => {
        if (
          this.closed ||
          !filename ||
          path.basename(filename) !== filename ||
          !isSupportedPluginFilename(filename)
        ) {
          return;
        }
        const fullPath = path.resolve(dir, filename);
        const existingTimer = this.debounceTimers.get(fullPath);
        if (existingTimer) clearTimeout(existingTimer);

        const timer = setTimeout(async () => {
          this.debounceTimers.delete(fullPath);
          if (this.closed) return;
          try {
            if (!existsSync(fullPath) || !statSync(fullPath).isFile()) {
              await this.unloadPluginFile(fullPath);
              return;
            }
          } catch {
            await this.unloadPluginFile(fullPath);
            return;
          }
          await this.loadPluginFile(fullPath, origin, true);
        }, 100);
        this.debounceTimers.set(fullPath, timer);
      });
      watcher.on?.("error", (err) => {
        console.error(`[PluginHost] Watcher error on ${dir}:`, err);
      });
      this.watchers.push(watcher);
    } catch (err) {
      console.error(`[PluginHost] Failed to watch ${dir}:`, err);
    }
  }

  async loadPluginFile(
    filePath: string,
    origin: "builtin" | "user",
    isHotReload: boolean
  ): Promise<LoadedPluginRecord | null> {
    const resolvedPath = path.resolve(filePath);
    const prior = this.reloadChains.get(resolvedPath) ?? Promise.resolve(null);
    const next = prior
      .catch(() => null)
      .then(() => this.loadPluginFileInner(resolvedPath, origin, isHotReload));
    this.reloadChains.set(resolvedPath, next);
    try {
      return await next;
    } finally {
      if (this.reloadChains.get(resolvedPath) === next) {
        this.reloadChains.delete(resolvedPath);
      }
    }
  }

  private async importPluginModule(filePath: string): Promise<NeximePlugin | undefined> {
    const g = globalThis as { __neximeRegisterPlugin?: (p: NeximePlugin) => void };
    const prevHook = g.__neximeRegisterPlugin;
    let captured: NeximePlugin | undefined;
    g.__neximeRegisterPlugin = (p: NeximePlugin) => {
      captured = p;
      prevHook?.(p);
    };
    try {
      const mod = await import(
        `${filePath}?t=${Date.now()}_${Math.random().toString(36).slice(2, 6)}`
      );
      return (mod?.default || mod?.plugin || captured) as NeximePlugin | undefined;
    } finally {
      if (prevHook === undefined) {
        delete g.__neximeRegisterPlugin;
      } else {
        g.__neximeRegisterPlugin = prevHook;
      }
    }
  }

  private async loadPluginFileInner(
    filePath: string,
    origin: "builtin" | "user",
    isHotReload: boolean
  ): Promise<LoadedPluginRecord | null> {
    if (this.closed) return null;
    const prev = this.byFile.get(filePath);
    const prevReloads = prev ? prev.reloadCount : 0;

    try {
      const plugin = await this.importPluginModule(filePath);
      if (
        !plugin ||
        typeof plugin !== "object" ||
        typeof plugin.id !== "string" ||
        plugin.id.trim().length === 0
      ) {
        throw new Error(
          `Plugin ${filePath} must export or register a NeximePlugin with a valid 'id'`
        );
      }

      if (plugin.onLoad) {
        await plugin.onLoad();
      }
      await this.settingsStore.syncLoadedPlugin(plugin);

      if (this.closed) {
        if (plugin.onUnload) {
          try {
            await plugin.onUnload();
          } catch {
            // ignore
          }
        }
        return null;
      }

      if (prev?.plugin?.onUnload) {
        try {
          await prev.plugin.onUnload();
        } catch (err) {
          console.error(`[PluginHost] onUnload error in ${prev.id}:`, err);
        }
      }

      for (const [otherPath, otherRec] of this.byFile.entries()) {
        if (otherPath !== filePath && otherRec.id === plugin.id && otherRec.origin === origin) {
          this.byFile.delete(otherPath);
          if (otherRec.plugin.onUnload) {
            try {
              await otherRec.plugin.onUnload();
            } catch (err) {
              console.error(`[PluginHost] onUnload error in ${otherRec.id}:`, err);
            }
          }
        }
      }

      const nextReloadCount = isHotReload ? prevReloads + 1 : prevReloads;
      if (isHotReload) {
        this.totalHotReloads++;
      }

      const rec: LoadedPluginRecord = {
        id: plugin.id,
        name: plugin.name || plugin.id,
        version: plugin.version || "0.1.0",
        description: plugin.description || "",
        filePath,
        origin,
        loadedAt: Date.now(),
        reloadCount: nextReloadCount,
        plugin,
      };
      this.byFile.set(filePath, rec);
      if (isHotReload && !this.closed) {
        this.onReloadCallback?.(rec);
      }
      return rec;
    } catch (err) {
      const errMsg = err instanceof Error ? err.message : String(err);
      console.error(`[PluginHost] Failed to load plugin ${filePath}:`, errMsg);
      if (prev) {
        prev.error = errMsg;
        return prev;
      }
      return null;
    }
  }

  private async unloadPluginFile(filePath: string): Promise<void> {
    const resolvedPath = path.resolve(filePath);
    const prev = this.byFile.get(resolvedPath);
    if (!prev) return;
    this.byFile.delete(resolvedPath);
    if (prev.plugin.onUnload) {
      try {
        await prev.plugin.onUnload();
      } catch (err) {
        console.error(`[PluginHost] onUnload error in ${prev.id}:`, err);
      }
    }
  }

  private findRecordById(pluginId: string): LoadedPluginRecord | undefined {
    for (const r of this.byFile.values()) {
      if (r.id === pluginId) return r;
    }
    return undefined;
  }

  isPluginEnabled(pluginId: string): boolean {
    const rec = this.findRecordById(pluginId);
    if (!rec) return false;
    return this.settingsStore.isPluginEnabled(rec.plugin);
  }

  setPluginEnabled(pluginId: string, enabled: boolean): boolean {
    const rec = this.findRecordById(pluginId);
    if (!rec) return false;
    const next = this.settingsStore.setPluginEnabled(rec.plugin, enabled);
    if (!this.closed) {
      this.onReloadCallback?.(rec);
    }
    return next;
  }

  getPluginSettings(pluginId: string): Record<string, PluginSettingValue> {
    const rec = this.findRecordById(pluginId);
    if (!rec) return {};
    return this.settingsStore.resolveSettings(rec.plugin);
  }

  async updatePluginSettings(
    pluginId: string,
    values: Record<string, unknown>
  ): Promise<Record<string, PluginSettingValue> | null> {
    const rec = this.findRecordById(pluginId);
    if (!rec) return null;
    const resolved = await this.settingsStore.updatePluginSettings(rec.plugin, values);
    if (!this.closed) {
      this.onReloadCallback?.(rec);
    }
    return resolved;
  }

  async installUserPlugin(fileName: string, sourceCode: string): Promise<PluginDiagnosticInfo> {
    if (!sourceCode || typeof sourceCode !== "string" || sourceCode.trim().length === 0) {
      throw new Error("Plugin source code cannot be empty");
    }
    const safeName = sanitizeUserPluginFilename(fileName);
    mkdirSync(this.userDir, { recursive: true });
    ensureUserPluginSdkSymlink(this.userDir);

    const targetPath = path.resolve(this.userDir, safeName);
    if (!targetPath.startsWith(this.userDir + path.sep)) {
      throw new Error("Plugin path escaped user plugins directory");
    }
    const existedBefore = existsSync(targetPath);
    const existingDebounce = this.debounceTimers.get(targetPath);
    if (existingDebounce) {
      clearTimeout(existingDebounce);
      this.debounceTimers.delete(targetPath);
    }

    writeFileSync(targetPath, sourceCode, "utf8");
    const rec = await this.loadPluginFile(targetPath, "user", true);
    if (!rec || rec.error) {
      if (!existedBefore) {
        try {
          rmSync(targetPath, { force: true });
        } catch {
          // ignore
        }
      }
      throw new Error(rec?.error || `Failed to load installed plugin ${safeName}`);
    }
    return this.buildDiagnosticInfo(rec);
  }

  async removeUserPlugin(pluginId: string): Promise<boolean> {
    let targetRec: LoadedPluginRecord | undefined;
    for (const rec of this.byFile.values()) {
      if (rec.id === pluginId && rec.origin === "user") {
        targetRec = rec;
        break;
      }
    }
    if (!targetRec) return false;

    const existingDebounce = this.debounceTimers.get(targetRec.filePath);
    if (existingDebounce) {
      clearTimeout(existingDebounce);
      this.debounceTimers.delete(targetRec.filePath);
    }

    await this.unloadPluginFile(targetRec.filePath);
    try {
      if (existsSync(targetRec.filePath)) {
        rmSync(targetRec.filePath, { force: true });
      }
    } catch {
      // ignore
    }
    this.settingsStore.removePluginEntry(pluginId);
    if (!this.closed) {
      this.onReloadCallback?.(targetRec);
    }
    return true;
  }

  private buildPluginCtx(
    baseCtx: TranslationContext,
    plugin: NeximePlugin
  ): TranslationContext {
    return {
      ...baseCtx,
      platform: baseCtx.platform ?? this.platform,
      pluginSettings: this.settingsStore.resolveSettings(plugin),
    };
  }

  private buildDiagnosticInfo(r: LoadedPluginRecord): PluginDiagnosticInfo {
    const p = r.plugin;
    const hooks: string[] = [];
    if (p.processors?.length) hooks.push(`processors(${p.processors.length})`);
    if (p.segmentors?.length) hooks.push(`segmentors(${p.segmentors.length})`);
    if (p.translators?.length) {
      const modes = p.translators.map((t) => t.mode).join(",");
      hooks.push(`translators(${modes})`);
    }
    if (p.filters?.length) hooks.push("filters(" + p.filters.length + ")");
    if (p.widgets) hooks.push("widgets");
    if (p.onAction) hooks.push("onAction");
    return {
      id: r.id,
      name: r.name,
      version: r.version,
      description: r.description,
      author: p.author,
      filePath: r.filePath,
      origin: r.origin,
      enabled: this.settingsStore.isPluginEnabled(p),
      platforms: p.platforms ?? ["linux", "windows", "android"],
      triggers: p.triggers ?? [],
      settingsSchema: p.settings ?? [],
      settingsValues: this.settingsStore.resolveSettings(p),
      settingsPanel: p.settingsPanel,
      loadedAt: r.loadedAt,
      reloadCount: r.reloadCount,
      hooks,
      error: r.error,
    };
  }

  getPlugins(): NeximePlugin[] {
    return Array.from(this.byFile.values()).map((r) => r.plugin);
  }

  getPluginById(pluginId: string): NeximePlugin | undefined {
    return this.findRecordById(pluginId)?.plugin;
  }

  getDiagnosticById(pluginId: string): PluginDiagnosticInfo | undefined {
    const rec = this.findRecordById(pluginId);
    return rec ? this.buildDiagnosticInfo(rec) : undefined;
  }

  getDiagnostics(): PluginDiagnosticInfo[] {
    return Array.from(this.byFile.values()).map((r) => this.buildDiagnosticInfo(r));
  }

  private getEnabledRecords(): LoadedPluginRecord[] {
    const out: LoadedPluginRecord[] = [];
    for (const r of this.byFile.values()) {
      if (this.settingsStore.isPluginEnabled(r.plugin)) {
        out.push(r);
      }
    }
    return out;
  }

  getProcessors(): NeximeProcessor[] {
    const list: NeximeProcessor[] = [];
    for (const r of this.getEnabledRecords()) {
      if (r.plugin.processors) list.push(...r.plugin.processors);
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  getSegmentors(): NeximeSegmentor[] {
    const list: NeximeSegmentor[] = [];
    for (const r of this.getEnabledRecords()) {
      if (r.plugin.segmentors) list.push(...r.plugin.segmentors);
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  private getSyncTranslatorEntries(): Array<{ plugin: NeximePlugin; translator: NeximeTranslator }> {
    const list: Array<{ plugin: NeximePlugin; translator: NeximeTranslator }> = [];
    for (const r of this.getEnabledRecords()) {
      for (const t of r.plugin.translators ?? []) {
        if (t.mode === "sync") list.push({ plugin: r.plugin, translator: t });
      }
    }
    return list.sort((a, b) => (b.translator.priority ?? 50) - (a.translator.priority ?? 50));
  }

  private getAsyncTranslatorEntries(): Array<{ plugin: NeximePlugin; translator: NeximeTranslator }> {
    const list: Array<{ plugin: NeximePlugin; translator: NeximeTranslator }> = [];
    for (const r of this.getEnabledRecords()) {
      for (const t of r.plugin.translators ?? []) {
        if (t.mode === "async") list.push({ plugin: r.plugin, translator: t });
      }
    }
    return list.sort((a, b) => (b.translator.priority ?? 50) - (a.translator.priority ?? 50));
  }

  private getFilterEntries(): Array<{ plugin: NeximePlugin; filter: NeximeFilter }> {
    const list: Array<{ plugin: NeximePlugin; filter: NeximeFilter }> = [];
    for (const r of this.getEnabledRecords()) {
      for (const f of r.plugin.filters ?? []) {
        list.push({ plugin: r.plugin, filter: f });
      }
    }
    return list.sort((a, b) => (b.filter.priority ?? 50) - (a.filter.priority ?? 50));
  }

  getSyncTranslators(): NeximeTranslator[] {
    return this.getSyncTranslatorEntries().map((e) => e.translator);
  }

  getAsyncTranslators(): NeximeTranslator[] {
    return this.getAsyncTranslatorEntries().map((e) => e.translator);
  }

  getFilters(): NeximeFilter[] {
    return this.getFilterEntries().map((e) => e.filter);
  }

  runSyncTranslators(ctx: TranslationContext): RichCandidate[] {
    const out: RichCandidate[] = [];
    for (const { plugin, translator } of this.getSyncTranslatorEntries()) {
      try {
        const res = translator.translate(this.buildPluginCtx(ctx, plugin));
        if (Array.isArray(res)) {
          out.push(...res);
        }
      } catch (err) {
        console.error(`[PluginHost] Sync translator ${translator.name} error:`, err);
      }
    }
    return out;
  }

  async runAsyncTranslators(ctx: TranslationContext): Promise<RichCandidate[]> {
    if (ctx.signal.aborted) return [];
    const entries = this.getAsyncTranslatorEntries();
    if (entries.length === 0) return [];
    const results = await Promise.all(
      entries.map(({ plugin, translator }) => {
        const timeout = translator.timeoutMs ?? 350;
        try {
          const p = Promise.resolve(translator.translate(this.buildPluginCtx(ctx, plugin))).then(
            (val) => (Array.isArray(val) ? val : ([] as RichCandidate[]))
          );
          return withTimeout(p, timeout, [] as RichCandidate[], ctx.signal);
        } catch (err) {
          console.error(`[PluginHost] Async translator ${translator.name} threw:`, err);
          return Promise.resolve([] as RichCandidate[]);
        }
      })
    );
    if (ctx.signal.aborted) return [];
    return results.flat();
  }

  runSyncFilters(candidates: RichCandidate[], ctx: TranslationContext): RichCandidate[] {
    let current = candidates;
    for (const { plugin, filter } of this.getFilterEntries()) {
      try {
        const res = filter.filter(current, this.buildPluginCtx(ctx, plugin));
        if (Array.isArray(res)) {
          current = res;
        }
      } catch (err) {
        console.error(`[PluginHost] Sync filter ${filter.name} error:`, err);
      }
    }
    return current;
  }

  async runAllFiltersAsync(
    candidates: RichCandidate[],
    ctx: TranslationContext
  ): Promise<RichCandidate[]> {
    let current = candidates;
    for (const { plugin, filter } of this.getFilterEntries()) {
      if (ctx.signal.aborted) break;
      try {
        const res = filter.filter(current, this.buildPluginCtx(ctx, plugin));
        if (Array.isArray(res)) {
          current = res;
        } else if (res && typeof (res as Promise<RichCandidate[]>).then === "function") {
          const awaited = await withTimeout(res, 350, current, ctx.signal);
          if (Array.isArray(awaited)) {
            current = awaited;
          }
        }
      } catch (err) {
        console.error(`[PluginHost] Async filter ${filter.name} error:`, err);
      }
    }
    return current;
  }

  collectWidgets(ctx: TranslationContext, candidates: RichCandidate[]): PanelWidget[] {
    const widgets: PanelWidget[] = [];
    for (const r of this.getEnabledRecords()) {
      if (r.plugin.widgets) {
        try {
          const w = r.plugin.widgets(this.buildPluginCtx(ctx, r.plugin), candidates);
          if (Array.isArray(w)) widgets.push(...w);
        } catch (err) {
          console.error(`[PluginHost] widgets() error in ${r.id}:`, err);
        }
      }
    }
    return widgets;
  }

  async executeAction(pluginId: string, actionCtx: PluginActionContext): Promise<void> {
    const rec = this.findRecordById(pluginId);
    if (!rec || !this.settingsStore.isPluginEnabled(rec.plugin) || !rec.plugin.onAction) return;
    const enrichedCtx: PluginActionContext = {
      ...actionCtx,
      platform: actionCtx.platform ?? this.platform,
      pluginSettings: this.settingsStore.resolveSettings(rec.plugin),
    };
    try {
      await withTimeout(Promise.resolve(rec.plugin.onAction(enrichedCtx)), 1000, undefined);
    } catch (err) {
      console.error(`[PluginHost] onAction error in ${pluginId}:`, err);
    }
  }

  close(): void {
    this.closed = true;
    for (const timer of this.debounceTimers.values()) {
      clearTimeout(timer);
    }
    this.debounceTimers.clear();
    for (const w of this.watchers) {
      try {
        w.close();
      } catch {
        // ignore
      }
    }
    this.watchers = [];
    for (const rec of this.byFile.values()) {
      if (rec.plugin.onUnload) {
        Promise.resolve()
          .then(() => rec.plugin.onUnload!())
          .catch((err) => {
            console.error(`[PluginHost] onUnload error in ${rec.id}:`, err);
          });
      }
    }
    this.byFile.clear();
    if (activeHostInstance === this) {
      activeHostInstance = null;
    }
  }
}
