import { existsSync, readdirSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import type { KeyInputEvent, RenderState } from "@nexime/sdk";

interface HyprMonitor {
  id: number;
  name: string;
  width: number;
  height: number;
  x: number;
  y: number;
  scale: number;
  focused?: boolean;
}

interface HyprActiveWindow {
  address?: string;
  at?: [number, number];
  size?: [number, number];
  monitor?: number;
  xwayland?: boolean;
}

interface CachedHyprGeometry {
  ts: number;
  cursorX: number;
  cursorY: number;
  activeWindow: HyprActiveWindow | null;
  monitors: HyprMonitor[];
}

export class HyprlandCursorResolver {
  private socketPath: string | null = null;
  private cache: CachedHyprGeometry | null = null;
  private refreshing = false;
  private pendingNotify = false;
  private readonly ttlMs = 50;
  public onCacheRefreshed?: () => void;

  constructor(options?: { onCacheRefreshed?: () => void }) {
    this.onCacheRefreshed = options?.onCacheRefreshed;
    this.socketPath = this.discoverSocketPath();
    void this.refreshCache(false);
  }

  private discoverSocketPath(): string | null {
    const xdg = process.env.XDG_RUNTIME_DIR || `/run/user/${process.getuid?.() ?? 1000}`;
    const hyprDir = path.join(xdg, "hypr");
    if (!existsSync(hyprDir)) return null;

    const sig = process.env.HYPRLAND_INSTANCE_SIGNATURE;
    if (sig) {
      const p = path.join(hyprDir, sig, ".socket.sock");
      if (existsSync(p)) return p;
    }

    try {
      const entries = readdirSync(hyprDir, { withFileTypes: true });
      for (const e of entries) {
        if (e.isDirectory()) {
          const candidate = path.join(hyprDir, e.name, ".socket.sock");
          if (existsSync(candidate)) return candidate;
        }
      }
    } catch {
      // Ignore permission or read errors
    }
    return null;
  }

  private queryHyprSocket(cmd: string, timeoutMs = 35): Promise<string> {
    return new Promise((resolve, reject) => {
      if (!this.socketPath) {
        reject(new Error("No Hyprland socket"));
        return;
      }
      const chunks: Buffer[] = [];
      let settled = false;
      const sock = net.createConnection(this.socketPath);

      const timer = setTimeout(() => {
        if (!settled) {
          settled = true;
          sock.destroy();
          reject(new Error("Hyprland socket timeout"));
        }
      }, timeoutMs);

      sock.on("connect", () => {
        sock.write(cmd);
      });
      sock.on("data", (chunk) => {
        chunks.push(Buffer.from(chunk));
      });
      sock.on("end", () => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          resolve(Buffer.concat(chunks).toString("utf8"));
        }
      });
      sock.on("error", (err) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          reject(err);
        }
      });
    });
  }

  async refreshCache(notify = false): Promise<void> {
    if (notify) {
      this.pendingNotify = true;
    }
    if (this.refreshing) return;
    if (!this.socketPath) {
      this.socketPath = this.discoverSocketPath();
      if (!this.socketPath) {
        this.pendingNotify = false;
        return;
      }
    }

    this.refreshing = true;
    let updated = false;
    try {
      const [cursorRaw, winRaw, monRaw] = await Promise.all([
        this.queryHyprSocket("cursorpos"),
        this.queryHyprSocket("j/activewindow"),
        this.queryHyprSocket("j/monitors"),
      ]);

      let cursorX = 0;
      let cursorY = 0;
      const parts = cursorRaw.trim().split(",");
      if (parts.length >= 2) {
        cursorX = Number.parseFloat(parts[0].trim()) || 0;
        cursorY = Number.parseFloat(parts[1].trim()) || 0;
      }

      let activeWindow: HyprActiveWindow | null = null;
      try {
        const parsedWin = JSON.parse(winRaw);
        if (parsedWin && typeof parsedWin === "object" && Array.isArray(parsedWin.at)) {
          activeWindow = parsedWin;
        }
      } catch {
        activeWindow = null;
      }

      let monitors: HyprMonitor[] = [];
      try {
        const parsedMon = JSON.parse(monRaw);
        if (Array.isArray(parsedMon)) {
          monitors = parsedMon;
        }
      } catch {
        monitors = [];
      }

      this.cache = {
        ts: performance.now(),
        cursorX,
        cursorY,
        activeWindow,
        monitors,
      };
      updated = true;
    } catch {
      // Keep stale cache if any
    } finally {
      const shouldFire = updated && this.pendingNotify;
      this.pendingNotify = false;
      this.refreshing = false;
      if (shouldFire) {
        this.onCacheRefreshed?.();
      }
    }
  }

  /**
   * Synchronous < 0.01ms anchor resolution for Phase 0 (triggers background refresh if > 50ms old).
   */
  resolveSync(cursor: KeyInputEvent["cursor"]): RenderState["anchor"] {
    if (!this.cache || performance.now() - this.cache.ts > this.ttlMs) {
      void this.refreshCache(true);
    }
    return this.computeAnchor(cursor, this.cache);
  }

  /**
   * Fresh async anchor resolution for Phase 1.
   */
  async resolveAsync(cursor: KeyInputEvent["cursor"]): Promise<RenderState["anchor"]> {
    if (!this.cache || performance.now() - this.cache.ts > this.ttlMs) {
      await this.refreshCache(false);
    }
    return this.computeAnchor(cursor, this.cache);
  }

  private computeAnchor(
    cursor: KeyInputEvent["cursor"],
    geom: CachedHyprGeometry | null
  ): RenderState["anchor"] {
    const rawScale = cursor?.scale && cursor.scale > 0 ? cursor.scale : 1;

    // 1. Exact monitor-relative coordinates from fcitx5-bridge wayland_v2 popup probe
    if (cursor?.monitorRelative === true) {
      const cx = cursor.x ?? 0;
      const cy = cursor.y ?? 0;
      const ch = cursor.h || 24;
      if (!geom || geom.monitors.length === 0) {
        return {
          x: Math.round(cx),
          y: Math.round(cy + ch + 4),
          cursorH: ch,
          screenW: 1920,
          screenH: 1080,
          scale: rawScale,
          monitorName: cursor.monitor || undefined,
        };
      }

      const mon =
        (cursor.monitor
          ? geom.monitors.find((m) => m.name === cursor.monitor)
          : undefined) ??
        geom.monitors.find((m) => m.focused) ??
        geom.monitors[0];

      const scale = mon.scale && mon.scale > 0 ? mon.scale : rawScale;
      return {
        x: Math.round(cx),
        y: Math.round(cy + ch + 4),
        cursorH: ch,
        screenW: Math.round(mon.width / scale),
        screenH: Math.round(mon.height / scale),
        scale,
        monitorName: mon.name,
      };
    }

    // 2. Non-monitorRelative coordinates (divide physical/scaled coords by rawScale)
    const scaledX = (cursor?.x ?? 400) / rawScale;
    const scaledY = (cursor?.y ?? 320) / rawScale;
    const cursorH =
      cursor?.h && cursor.h > 0 ? Math.max(1, Math.round(cursor.h / rawScale)) : 24;

    if (!geom || geom.monitors.length === 0) {
      return {
        x: Math.max(0, Math.round(scaledX)),
        y: Math.max(0, Math.round(scaledY + cursorH + 4)),
        cursorH,
        screenW: 1920,
        screenH: 1080,
        scale: rawScale,
        monitorName: cursor?.monitor || undefined,
      };
    }

    const win = geom.activeWindow;
    let globalX = cursor ? (cursor.x ?? 0) / rawScale : 0;
    let globalY = cursor ? (cursor.y ?? 0) / rawScale : 0;

    if (globalX === 0 && globalY === 0) {
      globalX = geom.cursorX;
      globalY = geom.cursorY;
    } else if (win && Array.isArray(win.at)) {
      const shouldAddWinOffset =
        cursor?.relativeRect === true ||
        (cursor?.relativeRect === undefined && !win.xwayland);
      if (shouldAddWinOffset) {
        const [winX, winY] = win.at;
        if (cursor?.relativeRect === true || !Array.isArray(win.size)) {
          globalX = winX + globalX;
          globalY = winY + globalY;
        } else {
          const [winW, winH] = win.size;
          if (globalX >= 0 && globalX <= winW && globalY >= 0 && globalY <= winH) {
            globalX = winX + globalX;
            globalY = winY + globalY;
          }
        }
      }
    }

    // Match monitor containing global (x, y) or active window's monitor
    const mon =
      (cursor?.monitor
        ? geom.monitors.find((m) => m.name === cursor.monitor)
        : undefined) ??
      geom.monitors.find((m) => {
        const lw = m.width / (m.scale || 1);
        const lh = m.height / (m.scale || 1);
        return globalX >= m.x && globalX < m.x + lw && globalY >= m.y && globalY < m.y + lh;
      }) ??
      (win?.monitor !== undefined
        ? geom.monitors.find((m) => m.id === win.monitor)
        : undefined) ??
      geom.monitors.find((m) => m.focused) ??
      geom.monitors[0];

    const scale = mon.scale && mon.scale > 0 ? mon.scale : rawScale;
    const screenW = Math.round(mon.width / scale);
    const screenH = Math.round(mon.height / scale);
    const localX = Math.max(0, Math.round(globalX - mon.x));
    const localY = Math.max(0, Math.round(globalY - mon.y + cursorH + 4));

    return {
      x: localX,
      y: localY,
      cursorH,
      screenW,
      screenH,
      scale,
      monitorName: mon.name,
    };
  }
}
