import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import type {
  NeximePlugin,
  PluginSettingField,
  PluginSettingValue,
} from "@nexime/sdk";
import { getPluginSettingsPath } from "./paths";

export interface StoredPluginSettingsEntry {
  enabled: boolean;
  values: Record<string, PluginSettingValue>;
}

export type StoredPluginSettingsMap = Record<string, StoredPluginSettingsEntry>;

function coerceFieldValue(
  field: PluginSettingField,
  raw: unknown
): PluginSettingValue {
  switch (field.type) {
    case "boolean": {
      if (typeof raw === "boolean") return raw;
      if (raw === "true" || raw === 1) return true;
      if (raw === "false" || raw === 0) return false;
      return typeof field.default === "boolean" ? field.default : Boolean(field.default);
    }
    case "number": {
      const num = typeof raw === "number" ? raw : Number(raw);
      const fallback = typeof field.default === "number" ? field.default : Number(field.default) || 0;
      if (!Number.isFinite(num)) return fallback;
      let clamped = num;
      if (typeof field.min === "number" && Number.isFinite(field.min) && clamped < field.min) {
        clamped = field.min;
      }
      if (typeof field.max === "number" && Number.isFinite(field.max) && clamped > field.max) {
        clamped = field.max;
      }
      return clamped;
    }
    case "select": {
      const str = typeof raw === "string" ? raw : raw !== undefined && raw !== null ? String(raw) : "";
      const fallback = String(field.default ?? "");
      if (field.options && field.options.length > 0) {
        const valid = field.options.some((o) => o.value === str);
        return valid ? str : fallback;
      }
      return str || fallback;
    }
    case "color": {
      const fallback = typeof field.default === "string" ? field.default : "#4f46e5";
      if (typeof raw !== "string") return fallback;
      const trimmed = raw.trim();
      if (/^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(trimmed)) {
        return trimmed.toLowerCase();
      }
      return fallback;
    }
    case "string":
    case "secret":
    case "textarea":
    default: {
      if (typeof raw === "string") return raw;
      if (typeof raw === "number" || typeof raw === "boolean") return String(raw);
      return typeof field.default === "string" ? field.default : String(field.default ?? "");
    }
  }
}

function isPrimitiveSettingValue(val: unknown): val is PluginSettingValue {
  return (
    typeof val === "boolean" ||
    typeof val === "string" ||
    (typeof val === "number" && Number.isFinite(val))
  );
}

export class PluginSettingsStore {
  private persistConfig: boolean;
  private filePath: string;
  private store: StoredPluginSettingsMap = {};

  constructor(options?: { persistConfig?: boolean; filePath?: string }) {
    this.persistConfig = options?.persistConfig !== false;
    this.filePath = options?.filePath || getPluginSettingsPath();
    if (this.persistConfig) {
      this.loadFromDisk();
    }
  }

  setPersistConfig(persist: boolean): void {
    const next = Boolean(persist);
    if (this.persistConfig === next) return;
    this.persistConfig = next;
    if (this.persistConfig) {
      this.loadFromDisk();
    }
  }

  isPersisting(): boolean {
    return this.persistConfig;
  }

  getFilePath(): string {
    return this.filePath;
  }

  private loadFromDisk(): void {
    try {
      if (!existsSync(this.filePath)) {
        return;
      }
      const raw = JSON.parse(readFileSync(this.filePath, "utf8")) as unknown;
      if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
        return;
      }
      const next: StoredPluginSettingsMap = {};
      for (const [pluginId, rawEntry] of Object.entries(raw as Record<string, unknown>)) {
        if (!pluginId || !rawEntry || typeof rawEntry !== "object" || Array.isArray(rawEntry)) {
          continue;
        }
        const entryObj = rawEntry as Record<string, unknown>;
        const enabled = typeof entryObj.enabled === "boolean" ? entryObj.enabled : true;
        const values: Record<string, PluginSettingValue> = {};
        if (entryObj.values && typeof entryObj.values === "object" && !Array.isArray(entryObj.values)) {
          for (const [k, v] of Object.entries(entryObj.values as Record<string, unknown>)) {
            if (isPrimitiveSettingValue(v)) {
              values[k] = v;
            }
          }
        }
        next[pluginId] = { enabled, values };
      }
      this.store = next;
    } catch {
      // Keep clean in-memory map if file is corrupted or unreadable
    }
  }

  private saveToDisk(): void {
    if (!this.persistConfig) return;
    try {
      mkdirSync(path.dirname(this.filePath), { recursive: true });
      writeFileSync(this.filePath, JSON.stringify(this.store, null, 2) + "\n", "utf8");
    } catch (err) {
      console.error("[PluginSettingsStore] Failed to persist plugin_settings.json:", err);
    }
  }

  hasSavedEntry(pluginId: string): boolean {
    return Object.prototype.hasOwnProperty.call(this.store, pluginId);
  }

  isPluginEnabled(pluginOrId: NeximePlugin | string, fallbackDefault = true): boolean {
    const id = typeof pluginOrId === "string" ? pluginOrId : pluginOrId.id;
    const defaultEnabled =
      typeof pluginOrId === "string"
        ? fallbackDefault
        : pluginOrId.defaultEnabled ?? fallbackDefault;
    const entry = this.store[id];
    return entry ? entry.enabled : defaultEnabled;
  }

  setPluginEnabled(pluginOrId: NeximePlugin | string, enabled: boolean): boolean {
    const id = typeof pluginOrId === "string" ? pluginOrId : pluginOrId.id;
    const nextEnabled = Boolean(enabled);
    const existing = this.store[id];
    this.store[id] = {
      enabled: nextEnabled,
      values: existing ? { ...existing.values } : {},
    };
    this.saveToDisk();
    return nextEnabled;
  }

  resolveSettings(plugin: NeximePlugin): Record<string, PluginSettingValue> {
    const entry = this.store[plugin.id];
    const savedValues = entry?.values ?? {};
    const resolved: Record<string, PluginSettingValue> = {};
    const schemaKeys = new Set<string>();

    for (const field of plugin.settings ?? []) {
      if (!field?.key) continue;
      schemaKeys.add(field.key);
      if (Object.prototype.hasOwnProperty.call(savedValues, field.key)) {
        resolved[field.key] = coerceFieldValue(field, savedValues[field.key]);
      } else {
        resolved[field.key] = coerceFieldValue(field, field.default);
      }
    }

    // Preserve extra primitive keys written by custom `settingsPanel` (`data-setting-key` / `NeximePluginSettingsApi`)
    for (const [k, v] of Object.entries(savedValues)) {
      if (!schemaKeys.has(k) && isPrimitiveSettingValue(v)) {
        resolved[k] = v;
      }
    }

    return resolved;
  }

  async updatePluginSettings(
    plugin: NeximePlugin,
    patchValues: Record<string, unknown>
  ): Promise<Record<string, PluginSettingValue>> {
    const existing = this.store[plugin.id];
    const enabled = existing ? existing.enabled : (plugin.defaultEnabled ?? true);
    const mergedRaw: Record<string, PluginSettingValue> = existing
      ? { ...existing.values }
      : {};

    const fieldMap = new Map<string, PluginSettingField>();
    for (const field of plugin.settings ?? []) {
      if (field?.key) {
        fieldMap.set(field.key, field);
      }
    }

    for (const [key, rawVal] of Object.entries(patchValues ?? {})) {
      if (!key) continue;
      const field = fieldMap.get(key);
      if (field) {
        mergedRaw[key] = coerceFieldValue(field, rawVal);
      } else if (isPrimitiveSettingValue(rawVal)) {
        mergedRaw[key] = rawVal;
      }
    }

    this.store[plugin.id] = {
      enabled,
      values: mergedRaw,
    };
    this.saveToDisk();

    const resolved = this.resolveSettings(plugin);
    if (plugin.onSettingsChange) {
      await plugin.onSettingsChange(resolved);
    }
    return resolved;
  }

  async syncLoadedPlugin(plugin: NeximePlugin): Promise<Record<string, PluginSettingValue>> {
    const resolved = this.resolveSettings(plugin);
    if (plugin.onSettingsChange && this.hasSavedEntry(plugin.id)) {
      try {
        await plugin.onSettingsChange(resolved);
      } catch (err) {
        console.error(`[PluginSettingsStore] onSettingsChange error in ${plugin.id}:`, err);
      }
    }
    return resolved;
  }

  removePluginEntry(pluginId: string): void {
    if (Object.prototype.hasOwnProperty.call(this.store, pluginId)) {
      delete this.store[pluginId];
      this.saveToDisk();
    }
  }
}
