import { plugin as registerBunPlugin } from "bun";
import {
  existsSync,
  lstatSync,
  mkdirSync,
  readdirSync,
  symlinkSync,
  watch,
  type FSWatcher,
} from "node:fs";
import path from "node:path";
import { getUserPluginsDir } from "./paths";
import type {
  NeximeFilter,
  NeximePlugin,
  NeximeProcessor,
  NeximeSegmentor,
  NeximeTranslator,
  PanelWidget,
  PluginActionContext,
  RichCandidate,
  TranslationContext,
} from "@nexime/sdk";
import acgPreviewPlugin from "./plugins/acg_preview";
import calcPlugin from "./plugins/calc";
import cloudLlmPlugin from "./plugins/cloud_llm";
import correctorPlugin from "./plugins/corrector";
import kaomojiPlugin from "./plugins/kaomoji";
import rimeToolsPlugin from "./plugins/rime_tools";
import schemaCmdPlugin from "./plugins/schema_cmd";
import stickersPlugin from "./plugins/stickers";
import widgetsPlugin from "./plugins/widgets";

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

// Ensure external user plugins in ~/.config/nexime/plugins/*.ts can `import { definePlugin } from "@nexime/sdk"`
const SDK_PACKAGE_DIR = path.resolve(import.meta.dir, "../../sdk");
const SDK_INDEX_PATH = path.resolve(SDK_PACKAGE_DIR, "src/index.ts");
let sdkPluginRegistered = false;
function ensureSdkResolverRegistered(): void {
  if (sdkPluginRegistered) return;
  sdkPluginRegistered = true;
  registerBunPlugin({
    name: "nexime-sdk-resolver",
    setup(build) {
      build.onResolve({ filter: /^@nexime\/sdk$/ }, () => ({
        path: SDK_INDEX_PATH,
      }));
    },
  });
}

function ensureUserPluginSdkSymlink(pluginDir: string): void {
  try {
    const scopeDir = path.join(pluginDir, "node_modules", "@nexime");
    mkdirSync(scopeDir, { recursive: true });
    const linkPath = path.join(scopeDir, "sdk");
    try {
      lstatSync(linkPath);
      return; // symlink or dir already exists
    } catch {
      // does not exist yet
    }
    symlinkSync(SDK_PACKAGE_DIR, linkPath, "dir");
  } catch {
    // ignore if read-only
  }
}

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
  filePath: string;
  origin: "builtin" | "user";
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

function withTimeout<T>(promise: Promise<T>, ms: number, fallback: T): Promise<T> {
  return new Promise((resolve) => {
    let done = false;
    const timer = setTimeout(() => {
      if (!done) {
        done = true;
        resolve(fallback);
      }
    }, ms);
    promise
      .then((val) => {
        if (!done) {
          done = true;
          clearTimeout(timer);
          resolve(val);
        }
      })
      .catch((err) => {
        console.error("[PluginHost] Async plugin error:", err);
        if (!done) {
          done = true;
          clearTimeout(timer);
          resolve(fallback);
        }
      });
  });
}

export async function copyImageToWaylandClipboard(
  imagePathOrDataUrl: string
): Promise<boolean> {
  try {
    if (imagePathOrDataUrl.startsWith("data:")) {
      const match = imagePathOrDataUrl.match(/^data:([^;]+);base64,(.+)$/);
      if (!match) return false;
      const mime = match[1];
      const bytes = Buffer.from(match[2], "base64");
      const proc = Bun.spawn(["wl-copy", "--type", mime], {
        stdin: bytes,
        stdout: "ignore",
        stderr: "ignore",
      });
      const code = await proc.exited;
      return code === 0;
    }

    if (!existsSync(imagePathOrDataUrl)) return false;
    const ext = path.extname(imagePathOrDataUrl).toLowerCase();
    // Prefer companion PNG if an SVG path was provided and a rendered PNG exists next to it
    let targetPath = imagePathOrDataUrl;
    if (ext === ".svg") {
      const pngCandidate = imagePathOrDataUrl.slice(0, -4) + ".png";
      if (existsSync(pngCandidate)) {
        targetPath = pngCandidate;
      }
    }
    const finalExt = path.extname(targetPath).toLowerCase();
    const mime =
      finalExt === ".png"
        ? "image/png"
        : finalExt === ".svg"
          ? "image/svg+xml"
          : finalExt === ".gif"
            ? "image/gif"
            : finalExt === ".webp"
              ? "image/webp"
              : "image/jpeg";

    const fileBytes = await Bun.file(targetPath).arrayBuffer();
    const proc = Bun.spawn(["wl-copy", "--type", mime], {
      stdin: new Uint8Array(fileBytes),
      stdout: "ignore",
      stderr: "ignore",
    });
    const code = await proc.exited;
    return code === 0;
  } catch (err) {
    console.error("[PluginHost] wl-copy failed:", err);
    return false;
  }
}

export class PluginHost {
  private builtinDir: string;
  private customBuiltinDir: boolean;
  private userDir: string;
  private byFile = new Map<string, LoadedPluginRecord>();
  private watchers: FSWatcher[] = [];
  private debounceTimers = new Map<string, ReturnType<typeof setTimeout>>();
  public totalHotReloads = 0;
  public onReloadCallback?: (info: LoadedPluginRecord) => void;

  constructor(options?: { builtinDir?: string; userDir?: string }) {
    ensureSdkResolverRegistered();
    this.customBuiltinDir = Boolean(options?.builtinDir);
    this.builtinDir = options?.builtinDir || path.resolve(import.meta.dir, "plugins");
    this.userDir = options?.userDir || getUserPluginsDir();
    activeHostInstance = this;
  }

  async init(): Promise<void> {
    if (this.customBuiltinDir || !this.builtinDir.startsWith("/$bunfs")) {
      try {
        mkdirSync(this.builtinDir, { recursive: true });
      } catch {
        // ignore if read-only / bundled virtual fs
      }
    }
    mkdirSync(this.userDir, { recursive: true });
    ensureUserPluginSdkSymlink(this.userDir);

    if (!this.customBuiltinDir) {
      await this.registerStaticBuiltins();
    }
    await this.scanDirectory(this.builtinDir, "builtin");
    await this.scanDirectory(this.userDir, "user");

    this.watchDirectory(this.builtinDir, "builtin");
    this.watchDirectory(this.userDir, "user");
  }

  private async registerStaticBuiltins(): Promise<void> {
    for (const { fileName, plugin } of BUILTIN_PLUGIN_ENTRIES) {
      const filePath = path.join(this.builtinDir, fileName);
      if (this.byFile.has(filePath)) continue;
      try {
        if (plugin.onLoad) {
          await plugin.onLoad();
        }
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
    const entries = readdirSync(dir, { withFileTypes: true });
    for (const entry of entries) {
      if (entry.isFile() && entry.name.endsWith(".ts") && !entry.name.endsWith(".d.ts")) {
        const fullPath = path.join(dir, entry.name);
        if (this.byFile.has(fullPath)) continue;
        await this.loadPluginFile(fullPath, origin, false);
      }
    }
  }

  private watchDirectory(dir: string, origin: "builtin" | "user"): void {
    if (!existsSync(dir)) return;
    try {
      const watcher = watch(dir, (_eventType, filename) => {
        if (!filename || !filename.endsWith(".ts") || filename.endsWith(".d.ts")) {
          return;
        }
        const fullPath = path.join(dir, filename);
        const existingTimer = this.debounceTimers.get(fullPath);
        if (existingTimer) clearTimeout(existingTimer);

        const timer = setTimeout(async () => {
          this.debounceTimers.delete(fullPath);
          if (!existsSync(fullPath)) {
            await this.unloadPluginFile(fullPath);
            return;
          }
          await this.loadPluginFile(fullPath, origin, true);
        }, 100);
        this.debounceTimers.set(fullPath, timer);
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
    const prev = this.byFile.get(filePath);
    const prevReloads = prev ? prev.reloadCount : 0;

    try {
      const mod = await import(`${filePath}?t=${Date.now()}_${Math.random().toString(36).slice(2, 6)}`);
      const plugin: NeximePlugin | undefined = mod.default || mod.plugin;
      if (!plugin || typeof plugin !== "object" || !plugin.id) {
        throw new Error(`Plugin ${filePath} must export default NeximePlugin with an 'id'`);
      }

      if (prev?.plugin?.onUnload) {
        try {
          await prev.plugin.onUnload();
        } catch (err) {
          console.error(`[PluginHost] onUnload error in ${prev.id}:`, err);
        }
      }

      if (plugin.onLoad) {
        await plugin.onLoad();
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
      if (isHotReload) {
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
    const prev = this.byFile.get(filePath);
    if (!prev) return;
    this.byFile.delete(filePath);
    if (prev.plugin.onUnload) {
      try {
        await prev.plugin.onUnload();
      } catch (err) {
        console.error(`[PluginHost] onUnload error in ${prev.id}:`, err);
      }
    }
  }

  getPlugins(): NeximePlugin[] {
    return Array.from(this.byFile.values()).map((r) => r.plugin);
  }

  getPluginById(pluginId: string): NeximePlugin | undefined {
    for (const r of this.byFile.values()) {
      if (r.id === pluginId) return r.plugin;
    }
    return undefined;
  }

  getDiagnostics(): PluginDiagnosticInfo[] {
    return Array.from(this.byFile.values()).map((r) => {
      const p = r.plugin;
      const hooks: string[] = [];
      if (p.processors?.length) hooks.push(`processors(${p.processors.length})`);
      if (p.segmentors?.length) hooks.push(`segmentors(${p.segmentors.length})`);
      if (p.translators?.length) {
        const modes = p.translators.map((t) => t.mode).join(",");
        hooks.push(`translators(${modes})`);
      }
      if (p.filters?.length) hooks.push(`filters(${p.filters.length})`);
      if (p.widgets) hooks.push("widgets");
      if (p.onAction) hooks.push("onAction");
      return {
        id: r.id,
        name: r.name,
        version: r.version,
        description: r.description,
        filePath: r.filePath,
        origin: r.origin,
        loadedAt: r.loadedAt,
        reloadCount: r.reloadCount,
        hooks,
        error: r.error,
      };
    });
  }

  getProcessors(): NeximeProcessor[] {
    const list: NeximeProcessor[] = [];
    for (const r of this.byFile.values()) {
      if (r.plugin.processors) list.push(...r.plugin.processors);
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  getSegmentors(): NeximeSegmentor[] {
    const list: NeximeSegmentor[] = [];
    for (const r of this.byFile.values()) {
      if (r.plugin.segmentors) list.push(...r.plugin.segmentors);
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  getSyncTranslators(): NeximeTranslator[] {
    const list: NeximeTranslator[] = [];
    for (const r of this.byFile.values()) {
      for (const t of r.plugin.translators ?? []) {
        if (t.mode === "sync") list.push(t);
      }
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  getAsyncTranslators(): NeximeTranslator[] {
    const list: NeximeTranslator[] = [];
    for (const r of this.byFile.values()) {
      for (const t of r.plugin.translators ?? []) {
        if (t.mode === "async") list.push(t);
      }
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  getFilters(): NeximeFilter[] {
    const list: NeximeFilter[] = [];
    for (const r of this.byFile.values()) {
      if (r.plugin.filters) list.push(...r.plugin.filters);
    }
    return list.sort((a, b) => (b.priority ?? 50) - (a.priority ?? 50));
  }

  runSyncTranslators(ctx: TranslationContext): RichCandidate[] {
    const out: RichCandidate[] = [];
    for (const t of this.getSyncTranslators()) {
      try {
        const res = t.translate(ctx);
        if (Array.isArray(res)) {
          out.push(...res);
        }
      } catch (err) {
        console.error(`[PluginHost] Sync translator ${t.name} error:`, err);
      }
    }
    return out;
  }

  async runAsyncTranslators(ctx: TranslationContext): Promise<RichCandidate[]> {
    const translators = this.getAsyncTranslators();
    if (translators.length === 0) return [];
    const results = await Promise.all(
      translators.map((t) => {
        const timeout = t.timeoutMs ?? 350;
        try {
          const p = Promise.resolve(t.translate(ctx));
          return withTimeout(p, timeout, [] as RichCandidate[]);
        } catch (err) {
          console.error(`[PluginHost] Async translator ${t.name} threw:`, err);
          return Promise.resolve([] as RichCandidate[]);
        }
      })
    );
    return results.flat();
  }

  runSyncFilters(candidates: RichCandidate[], ctx: TranslationContext): RichCandidate[] {
    let current = candidates;
    for (const f of this.getFilters()) {
      try {
        const res = f.filter(current, ctx);
        // Only apply synchronous filters in Phase 0; Promise-returning filters run in Phase 1
        if (Array.isArray(res)) {
          current = res;
        }
      } catch (err) {
        console.error(`[PluginHost] Sync filter ${f.name} error:`, err);
      }
    }
    return current;
  }

  async runAllFiltersAsync(
    candidates: RichCandidate[],
    ctx: TranslationContext
  ): Promise<RichCandidate[]> {
    let current = candidates;
    for (const f of this.getFilters()) {
      if (ctx.signal.aborted) break;
      try {
        const res = f.filter(current, ctx);
        if (Array.isArray(res)) {
          current = res;
        } else {
          current = await withTimeout(res, 350, current);
        }
      } catch (err) {
        console.error(`[PluginHost] Async filter ${f.name} error:`, err);
      }
    }
    return current;
  }

  collectWidgets(ctx: TranslationContext, candidates: RichCandidate[]): PanelWidget[] {
    const widgets: PanelWidget[] = [];
    for (const r of this.byFile.values()) {
      if (r.plugin.widgets) {
        try {
          const w = r.plugin.widgets(ctx, candidates);
          if (Array.isArray(w)) widgets.push(...w);
        } catch (err) {
          console.error(`[PluginHost] widgets() error in ${r.id}:`, err);
        }
      }
    }
    return widgets;
  }

  async executeAction(pluginId: string, actionCtx: PluginActionContext): Promise<void> {
    const plugin = this.getPluginById(pluginId);
    if (!plugin?.onAction) return;
    try {
      await withTimeout(Promise.resolve(plugin.onAction(actionCtx)), 1000, undefined);
    } catch (err) {
      console.error(`[PluginHost] onAction error in ${pluginId}:`, err);
    }
  }

  close(): void {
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
  }
}
