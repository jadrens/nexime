export * from "./types";
import type { NeximePlugin } from "./types";

/**
 * Define a cross-platform Nexime plugin.
 *
 * Works identically in:
 * - Bun / Node ESM (`export default definePlugin(...)`)
 * - QuickJS / Android WebView / Windows Desktop IIFE (`definePlugin(...)` invoking `globalThis.__neximeRegisterPlugin`)
 */
export function definePlugin(plugin: NeximePlugin): NeximePlugin {
  const g = globalThis as { __neximeRegisterPlugin?: (p: NeximePlugin) => void };
  if (typeof g.__neximeRegisterPlugin === "function") {
    try {
      g.__neximeRegisterPlugin(plugin);
    } catch {
      // Host registration callback errors should not break module evaluation
    }
  }
  return plugin;
}
