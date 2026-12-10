import type { RenderState } from "@nexime/sdk";
import { PanelRenderer, type PanelClientEvent } from "./renderer";

declare global {
  interface Window {
    __NEXIME_APPLY_STATE__?: (state: RenderState) => void;
  }
}

function getWsUrl(): string {
  if (
    typeof window !== "undefined" &&
    (window.location.protocol === "http:" || window.location.protocol === "https:") &&
    window.location.host
  ) {
    const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
    return `${proto}//${window.location.host}/ws?role=overlay`;
  }
  return "ws://127.0.0.1:18990/ws?role=overlay";
}

function bootOverlayPanel(): void {
  let root = document.getElementById("panel-root");
  if (!root) {
    root = document.createElement("div");
    root.id = "panel-root";
    document.body.appendChild(root);
  }
  const panelRoot = root;

  let ws: WebSocket | null = null;
  let manualMode = false;
  let reconnectDelay = 250;
  let reconnectTimer: number | null = null;
  let rafId: number | null = null;
  let lastTitle = "";

  const finiteOr = (val: unknown, fallback: number): number =>
    typeof val === "number" && Number.isFinite(val) ? val : fallback;

  const sendEvent = (event: PanelClientEvent): void => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(event));
    }
  };

  let syncQueued = false;
  let localTitleSeq = 0;
  let lastGeomKey = "";
  let lastPlacement = "";
  const reportPlacement = (state: RenderState, above: boolean): void => {
    if (ws?.readyState !== WebSocket.OPEN) return;
    const message = JSON.stringify({ type: "overlay_placement", ic: state.ic, above });
    if (message !== lastPlacement) {
      ws.send(message);
      lastPlacement = message;
    }
  };

  const commitGeometryToTitle = (): void => {
    syncQueued = false;
    if (rafId !== null) {
      window.cancelAnimationFrame(rafId);
      rafId = null;
    }
    const padX = 3;
    const padY = 2;
    const state = renderer.getState();
    if (!state || !state.visible) {
      if (state) reportPlacement(state, false);
      const screen = typeof state?.anchor?.monitorName === "string" ? state.anchor.monitorName : "";
      const geomKey = `0:0:0:1:1:${screen}`;
      if (geomKey !== lastGeomKey) {
        lastGeomKey = geomKey;
        localTitleSeq += 1;
      }
      const hiddenTitle =
        "NEXIME:" +
        JSON.stringify({
          visible: false,
          x: 0,
          y: 0,
          w: 1,
          h: 1,
          seq: localTitleSeq,
          screen,
        });
      if (hiddenTitle !== lastTitle || document.title !== hiddenTitle) {
        lastTitle = hiddenTitle;
        document.title = hiddenTitle;
      }
      return;
    }

    const rect = panelRoot.getBoundingClientRect();
    const rawW = finiteOr(rect.width, 1);
    const rawH = finiteOr(rect.height, 1);
    const w = Math.max(1, Math.ceil(rawW));
    const h = Math.max(1, Math.ceil(rawH));

    const anchor = state.anchor ?? {
      x: 200,
      y: 200,
      cursorH: 24,
      screenW: 1920,
      screenH: 1080,
      scale: 1,
    };
    const rawScreenW = finiteOr(anchor.screenW, 1920);
    const rawScreenH = finiteOr(anchor.screenH, 1080);
    const screenW = rawScreenW > 0 ? rawScreenW : 1920;
    const screenH = rawScreenH > 0 ? rawScreenH : 1080;
    const rawCursorH = finiteOr(anchor.cursorH, 24);
    const cursorH = rawCursorH >= 0 ? rawCursorH : 24;
    const anchorX = finiteOr(anchor.x, 200);
    const anchorY = finiteOr(anchor.y, 200);

    const minX = Math.max(0, Math.min(8 - padX, screenW - w));
    const maxX = Math.max(minX, screenW - w - 8 + padX);
    const x = Math.max(minX, Math.min(Math.round(anchorX - padX), maxX));

    const minY = Math.max(0, Math.min(8 - padY, screenH - h));
    const maxY = Math.max(minY, screenH - h);
    let y = Math.round(anchorY - padY);
    const above = y + h - padY > screenH - 8;
    if (above) {
      y = Math.max(
        minY,
        Math.min(maxY, Math.round(anchorY - cursorH - 4 - h - 4 + padY))
      );
    } else {
      y = Math.max(minY, Math.min(maxY, y));
    }
    renderer.setAsyncRowAbove(above);
    reportPlacement(state, above);

    const screen = typeof anchor.monitorName === "string" ? anchor.monitorName : "";
    const geomKey = `1:${x}:${y}:${w}:${h}:${screen}`;
    if (geomKey !== lastGeomKey) {
      lastGeomKey = geomKey;
      localTitleSeq += 1;
    }

    const nextTitle =
      "NEXIME:" +
      JSON.stringify({
        visible: true,
        x,
        y,
        w,
        h,
        seq: localTitleSeq,
        screen,
      });

    if (nextTitle !== lastTitle || document.title !== nextTitle) {
      lastTitle = nextTitle;
      document.title = nextTitle;
    }
  };

  const scheduleGeometrySync = (): void => {
    if (syncQueued) return;
    syncQueued = true;
    // Note: when parked off-screen at (-64, -64) on Wayland Layer-Shell, compositors
    // suppress wl_surface.frame callbacks, which stalls requestAnimationFrame!
    // Use queueMicrotask for immediate synchronous-frame layout measurement plus rAF.
    queueMicrotask(commitGeometryToTitle);
    if (rafId === null) {
      rafId = window.requestAnimationFrame(commitGeometryToTitle);
    }
  };

  const renderer = new PanelRenderer({
    root: panelRoot,
    onEvent: sendEvent,
    onAfterRender: () => {
      scheduleGeometrySync();
    },
  });

  // Observe panel size mutations & async <img> loads inside #panel-root
  const ro = new ResizeObserver(() => {
    scheduleGeometrySync();
  });
  ro.observe(panelRoot);

  panelRoot.addEventListener(
    "load",
    () => {
      scheduleGeometrySync();
    },
    true
  );
  panelRoot.addEventListener(
    "error",
    () => {
      scheduleGeometrySync();
    },
    true
  );

  // Set initial hidden title immediately
  scheduleGeometrySync();

  window.__NEXIME_APPLY_STATE__ = (state: RenderState) => {
    manualMode = true;
    if (reconnectTimer !== null) {
      window.clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (ws) {
      const prev = ws;
      ws = null;
      try {
        prev.close();
      } catch {
        // Ignore close errors
      }
    }
    renderer.render(state);
  };

  const scheduleReconnect = (): void => {
    if (manualMode || reconnectTimer !== null) return;
    const wait = reconnectDelay;
    reconnectDelay = Math.min(2000, reconnectDelay * 2);
    reconnectTimer = window.setTimeout(() => {
      reconnectTimer = null;
      if (!manualMode) {
        connect();
      }
    }, wait);
  };

  const connect = (): void => {
    if (manualMode) return;
    let sock: WebSocket;
    try {
      sock = new WebSocket(getWsUrl());
      ws = sock;
    } catch {
      scheduleReconnect();
      return;
    }

    sock.addEventListener("open", () => {
      if (ws !== sock || manualMode) {
        try {
          sock.close();
        } catch {
          // Ignore
        }
        return;
      }
      reconnectDelay = 250;
      lastPlacement = "";
      sock.send(JSON.stringify({ type: "hello", role: "overlay" }));
    });

    sock.addEventListener("message", (ev: MessageEvent) => {
      if (ws !== sock || manualMode || typeof ev.data !== "string") return;
      try {
        const msg = JSON.parse(ev.data) as { type?: string; state?: RenderState };
        if (msg.type === "render" && msg.state) {
          renderer.render(msg.state);
        } else if (msg.state && typeof msg.state.visible === "boolean") {
          renderer.render(msg.state);
        }
      } catch {
        // Ignore malformed frames
      }
    });

    sock.addEventListener("close", () => {
      if (ws !== sock) return;
      ws = null;
      if (manualMode) return;
      const cur = renderer.getState();
      if (cur && cur.visible) {
        renderer.render({ ...cur, visible: false });
      }
      scheduleReconnect();
    });

    sock.addEventListener("error", () => {
      if (ws !== sock) return;
      try {
        sock.close();
      } catch {
        // Ignore close errors
      }
    });
  };

  connect();
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", bootOverlayPanel, { once: true });
} else {
  bootOverlayPanel();
}
