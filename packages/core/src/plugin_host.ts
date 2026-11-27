import { plugin as registerBunPlugin } from "bun";
import {
  existsSync,
  lstatSync,
  mkdirSync,
  readdirSync,
  statSync,
  symlinkSync,
  unlinkSync,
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
      const st = lstatSync(linkPath);
      if (st.isSymbolicLink() && !existsSync(linkPath)) {
        unlinkSync(linkPath);
      } else {
        return; // valid symlink or dir already exists
      }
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

function withTimeout<T>(
  promise: Promise<T>,
  ms: number,
  fallback: T,
  signal?: AbortSignal
): Promise<T> {
  if (signal?.aborted) {
    promise.catch(() => {});
    return Promise.resolve(fallback);
  }
  return new Promise((resolve) => {
    let done = false;
    const finish = (val: T) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (signal) {
        signal.removeEventListener("abort", onAbort);
      }
      resolve(val);
    };
    const onAbort = () => finish(fallback);
    if (signal) {
      signal.addEventListener("abort", onAbort, { once: true });
    }
    const timer = setTimeout(() => finish(fallback), Math.max(1, ms));
    promise
      .then((val) => finish(val))
      .catch((err) => {
        console.error("[PluginHost] Async plugin error:", err);
        finish(fallback);
      });
  });
}

const ALLOWED_IMAGE_MIME_BY_EXT: Record<string, string> = {
  ".png": "image/png",
  ".svg": "image/svg+xml",
  ".gif": "image/gif",
  ".webp": "image/webp",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
};

const MAX_CLIPBOARD_IMAGE_BYTES = 20 * 1024 * 1024;
const WL_COPY_TIMEOUT_MS = 2000;

async function runWlCopyWithTimeout(
  mime: string,
  bytes: Uint8Array,
  timeoutMs = WL_COPY_TIMEOUT_MS
): Promise<boolean> {
  if (bytes.byteLength === 0 || bytes.byteLength > MAX_CLIPBOARD_IMAGE_BYTES) {
    return false;
  }
  const proc = Bun.spawn(["wl-copy", "--type", mime], {
    stdin: bytes,
    stdout: "ignore",
    stderr: "ignore",
  });
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    try {
      proc.kill();
    } catch {
      // ignore
    }
  }, timeoutMs);
  try {
    const code = await proc.exited;
    return !timedOut && code === 0;
  } finally {
    clearTimeout(timer);
  }
}

export async function copyImageToWaylandClipboard(
  imagePathOrDataUrl: string
): Promise<boolean> {
  try {
    if (!imagePathOrDataUrl || typeof imagePathOrDataUrl !== "string") {
      return false;
    }

    if (imagePathOrDataUrl.startsWith("data:")) {
      if (imagePathOrDataUrl.length > Math.ceil(MAX_CLIPBOARD_IMAGE_BYTES * 1.4)) {
        return false;
      }
      const match = imagePathOrDataUrl.match(/^data:(image\/[a-zA-Z0-9.+-]+);base64,([\s\S]+)$/);
      if (!match) return false;
      const mime = match[1].toLowerCase();
      const bytes = Buffer.from(match[2], "base64");
      return await runWlCopyWithTimeout(mime, bytes);
    }

    if (imagePathOrDataUrl.includes("\0")) return false;
    const resolvedTarget = path.resolve(imagePathOrDataUrl);
    if (!existsSync(resolvedTarget)) return false;

    const ext = path.extname(resolvedTarget).toLowerCase();
    if (!ALLOWED_IMAGE_MIME_BY_EXT[ext]) return false;

    // Prefer companion PNG if an SVG path was provided and a valid non-symlink rendered PNG exists next to it
    let targetPath = resolvedTarget;
    if (ext === ".svg") {
      const pngCandidate = resolvedTarget.slice(0, -4) + ".png";
      try {
        const pngLstat = lstatSync(pngCandidate);
        if (!pngLstat.isSymbolicLink() && pngLstat.isFile() && pngLstat.size > 0) {
          targetPath = pngCandidate;
        }
      } catch {
        // companion PNG absent
      }
    }

    const st = statSync(targetPath);
    if (!st.isFile() || st.size <= 0 || st.size > MAX_CLIPBOARD_IMAGE_BYTES) {
      return false;
    }

    const finalExt = path.extname(targetPath).toLowerCase();
    const mime = ALLOWED_IMAGE_MIME_BY_EXT[finalExt];
    if (!mime) return false;

    const fileBytes = await Bun.file(targetPath).arrayBuffer();
    return await runWlCopyWithTimeout(mime, new Uint8Array(fileBytes));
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
  private reloadChains = new Map<string, Promise<LoadedPluginRecord | null>>();
  private closed = false;
  public totalHotReloads = 0;
  public onReloadCallback?: (info: LoadedPluginRecord) => void;

  constructor(options?: { builtinDir?: string; userDir?: string }) {
    ensureSdkResolverRegistered();
    this.customBuiltinDir = Boolean(options?.builtinDir);
    this.builtinDir = path.resolve(
      options?.builtinDir || path.resolve(import.meta.dir, "plugins")
    );
    this.userDir = path.resolve(options?.userDir || getUserPluginsDir());
    activeHostInstance = this;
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
      if (entry.isFile() && entry.name.endsWith(".ts") && !entry.name.endsWith(".d.ts")) {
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
          !filename.endsWith(".ts") ||
          filename.endsWith(".d.ts")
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

  private async loadPluginFileInner(
    filePath: string,
    origin: "builtin" | "user",
    isHotReload: boolean
  ): Promise<LoadedPluginRecord | null> {
    if (this.closed) return null;
    const prev = this.byFile.get(filePath);
    const prevReloads = prev ? prev.reloadCount : 0;

    try {
      const mod = await import(`${filePath}?t=${Date.now()}_${Math.random().toString(36).slice(2, 6)}`);
      const plugin: NeximePlugin | undefined = mod.default || mod.plugin;
      if (
        !plugin ||
        typeof plugin !== "object" ||
        typeof plugin.id !== "string" ||
        plugin.id.trim().length === 0
      ) {
        throw new Error(`Plugin ${filePath} must export default NeximePlugin with an 'id'`);
      }

      if (plugin.onLoad) {
        await plugin.onLoad();
      }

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

      // Evict any duplicate plugin ID from another user file (e.g., renamed plugin file)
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
    if (ctx.signal.aborted) return [];
    const translators = this.getAsyncTranslators();
    if (translators.length === 0) return [];
    const results = await Promise.all(
      translators.map((t) => {
        const timeout = t.timeoutMs ?? 350;
        try {
          const p = Promise.resolve(t.translate(ctx)).then((val) =>
            Array.isArray(val) ? val : ([] as RichCandidate[])
          );
          return withTimeout(p, timeout, [] as RichCandidate[], ctx.signal);
        } catch (err) {
          console.error(`[PluginHost] Async translator ${t.name} threw:`, err);
          return Promise.resolve([] as RichCandidate[]);
        }
      })
    );
    if (ctx.signal.aborted) return [];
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
        } else if (res && typeof (res as Promise<RichCandidate[]>).then === "function") {
          const awaited = await withTimeout(res, 350, current, ctx.signal);
          if (Array.isArray(awaited)) {
            current = awaited;
          }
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
