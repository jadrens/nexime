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
  let reconnectDelay = 250;
  let reconnectTimer: number | null = null;
  let rafId: number | null = null;
  let lastTitle = "";

  const sendEvent = (event: PanelClientEvent): void => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(event));
    }
  };

  let syncQueued = false;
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
      const hiddenTitle =
        "NEXIME:" +
        JSON.stringify({
          visible: false,
          x: 0,
          y: 0,
          w: 1,
          h: 1,
          seq: state?.seq ?? 0,
          screen: state?.anchor?.monitorName || "",
        });
      if (hiddenTitle !== lastTitle) {
        lastTitle = hiddenTitle;
        document.title = hiddenTitle;
      }
      return;
    }

    const rect = panelRoot.getBoundingClientRect();
    const w = Math.max(1, Math.ceil(rect.width));
    const h = Math.max(1, Math.ceil(rect.height));

    const anchor = state.anchor ?? {
      x: 200,
      y: 200,
      cursorH: 24,
      screenW: 1920,
      screenH: 1080,
      scale: 1,
    };
    const screenW = anchor.screenW > 0 ? anchor.screenW : 1920;
    const screenH = anchor.screenH > 0 ? anchor.screenH : 1080;
    const cursorH = anchor.cursorH >= 0 ? anchor.cursorH : 24;

    let y = Math.round(anchor.y - padY);
    if (y + h - padY > screenH - 8) {
      y = Math.max(
        8 - padY,
        Math.round(anchor.y - cursorH - 4 - h - 4 + padY)
      );
    } else {
      y = Math.max(8 - padY, y);
    }
    const x = Math.max(
      8 - padX,
      Math.min(Math.round(anchor.x - padX), screenW - w - 8 + padX)
    );

    const nextTitle =
      "NEXIME:" +
      JSON.stringify({
        visible: Boolean(state.visible),
        x,
        y,
        w,
        h,
        seq: state.seq ?? 0,
        screen: anchor.monitorName || "",
      });

    if (nextTitle !== lastTitle) {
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
    renderer.render(state);
  };

  const scheduleReconnect = (): void => {
    if (reconnectTimer !== null) return;
    const wait = reconnectDelay;
    reconnectDelay = Math.min(2000, reconnectDelay * 2);
    reconnectTimer = window.setTimeout(() => {
      reconnectTimer = null;
      connect();
    }, wait);
  };

  const connect = (): void => {
    try {
      ws = new WebSocket(getWsUrl());
    } catch {
      scheduleReconnect();
      return;
    }

    ws.addEventListener("open", () => {
      reconnectDelay = 250;
      ws?.send(JSON.stringify({ type: "hello", role: "overlay" }));
    });

    ws.addEventListener("message", (ev: MessageEvent) => {
      if (typeof ev.data !== "string") return;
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

    ws.addEventListener("close", () => {
      ws = null;
      const cur = renderer.getState();
      if (cur && cur.visible) {
        renderer.render({ ...cur, visible: false });
      }
      scheduleReconnect();
    });

    ws.addEventListener("error", () => {
      try {
        ws?.close();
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
