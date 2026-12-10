import { plugin as registerBunPlugin } from "bun";
import { existsSync, lstatSync, mkdirSync, statSync, symlinkSync, unlinkSync } from "node:fs";
import path from "node:path";

export function getRuntimePlatform(): "linux" | "windows" {
  return process.platform === "win32" ? "windows" : "linux";
}

export function isSupportedPluginFilename(name: string): boolean {
  if (!name || name.startsWith(".") || name.endsWith(".d.ts")) return false;
  const lower = name.toLowerCase();
  return lower.endsWith(".ts") || lower.endsWith(".js") || lower.endsWith(".mjs");
}

export function sanitizeUserPluginFilename(rawName: string): string {
  const base = path.basename(String(rawName || "").trim()).replace(/[^a-zA-Z0-9._-]/g, "_");
  if (!base || base === "." || base === "..") {
    throw new Error("Invalid plugin fileName");
  }
  if (base.endsWith(".d.ts")) {
    throw new Error("Declaration files (.d.ts) cannot be installed as plugins");
  }
  const lower = base.toLowerCase();
  if (lower.endsWith(".ts") || lower.endsWith(".js") || lower.endsWith(".mjs")) {
    return base;
  }
  return `${base}.nexplugin.js`;
}

// Ensure external user plugins in ~/.config/nexime/plugins/*.ts can `import { definePlugin } from "@nexime/sdk"`
const SDK_PACKAGE_DIR = path.resolve(import.meta.dir, "../../../package/sdk");
const SDK_INDEX_PATH = path.resolve(SDK_PACKAGE_DIR, "src/index.ts");
let sdkPluginRegistered = false;

export function ensureSdkResolverRegistered(): void {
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

export function ensureUserPluginSdkSymlink(pluginDir: string): void {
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

export function withTimeout<T>(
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
