import { useIsolatedEnvironment } from "./isolated_environment";
import { describe, expect, test } from "bun:test";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { NeximePipeline } from "../src/pipeline";
import { expandInputBySchema, hasSchema } from "../src/schemas";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";

useIsolatedEnvironment();

describe("Chiboard (全拼音2汉字) continuous whole-sentence mode", () => {
  test("schema registry & expandInputBySchema preserve raw continuous input", () => {
    expect(hasSchema("chiboard")).toBe(true);
    const exp = expandInputBySchema("woxiangchifan, api 2026.", "chiboard");
    expect(exp.expandedPinyin).toBe("woxiangchifan, api 2026.");
    expect(exp.displayPreedit).toBe("woxiangchifan, api 2026.");
  });

  test("composing inline punctuation, Shift+Space separator, and Enter whole-sentence commit", async () => {
    const tmpSock = path.join(os.tmpdir(), `nexime_cb_test_${process.pid}_${Date.now()}.sock`);
    let lastReq: Record<string, unknown> | null = null;
    const srv = net.createServer((conn) => {
      conn.setEncoding("utf8");
      let buf = "";
      conn.on("data", (chunk) => {
        buf += chunk;
        const nl = buf.indexOf("\n");
        if (nl !== -1) {
          const parsed = JSON.parse(buf.slice(0, nl));
          if (parsed.op === "predict") {
            lastReq = parsed;
            conn.write(
              JSON.stringify({
                ok: true,
                candidates: ["我想用flatpak测试一下，看看效果。"],
                segments: ["<py:w>", "<py:o>"],
                ms: 12.5,
              }) + "\n"
            );
          } else {
            conn.write('{"ok":true}\n');
          }
          conn.end();
        }
      });
    });
    await new Promise<void>((resolve) => srv.listen(tmpSock, resolve));

    try {
      const qwen = new QwenDaemonTranslator({ socketPath: tmpSock, debounceMs: 5 });
      const pipe = new NeximePipeline({
        defaultSchemaId: "chiboard",
        persistConfig: false,
        qwenDaemon: qwen,
      });

      const ic = "cb_ic";
      for (const ch of "woxiangyongflatpakceshiyixia,kankanxiaoguo.") {
        pipe.handleKeyEvent({
          ic,
          program: "kitty",
          seq: 1,
          sym: ch.charCodeAt(0),
          key: ch,
          states: 0,
          isRelease: false,
          ctx: "刚才群里聊到，",
          cursor: { x: 0, y: 0, w: 2, h: 20, scale: 1, display: "wayland:" },
        });
      }

      await new Promise((r) => setTimeout(r, 40));
      expect(lastReq).not.toBeNull();
      expect(lastReq?.scheme).toBe("chiboard");
      expect(lastReq?.hybrid).toBe(false);
      expect(lastReq?.py).toBe("woxiangyongflatpakceshiyixia,kankanxiaoguo.");

      expect(pipe.handleKeyEvent({
        ic,
        program: "kitty",
        seq: 2,
        sym: 65364,
        key: "Down",
        states: 0,
        isRelease: false,
        ctx: "刚才群里聊到，",
        cursor: { x: 0, y: 0, w: 2, h: 20, scale: 1, display: "wayland:" },
      }).asyncCursor).toBe(0);
      // Down then Enter commits the AI sentence, including Latin text and Chinese punctuation.
      const reply = pipe.handleKeyEvent({
        ic,
        program: "kitty",
        seq: 3,
        sym: 65293,
        key: "Return",
        states: 0,
        isRelease: false,
        ctx: "刚才群里聊到，",
        cursor: { x: 0, y: 0, w: 2, h: 20, scale: 1, display: "wayland:" },
      });
      expect(reply.handled).toBe(true);
      expect(reply.commit).toBe("我想用flatpak测试一下，看看效果。");
    } finally {
      srv.close();
      try {
        fs.unlinkSync(tmpSock);
      } catch {
        // ignore
      }
    }
  });
});
