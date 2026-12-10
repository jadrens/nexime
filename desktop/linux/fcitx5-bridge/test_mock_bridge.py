#!/usr/bin/env python3
"""
Verification & End-to-End Mock Protocol Test for fcitx5-bridge (libnexime.so).

Checks:
1. Shared library exists, `nm -D` exports `fcitx_addon_factory_instance_nexime`
   and `fcitx_addon_factory_instance`.
2. `ldd -r` resolves all symbols cleanly with zero undefined references.
3. Descriptor files `data/nexime-addon.conf` and `data/nexime-im.conf`.
4. Live headless `fcitx::Instance` + `NeximeEngine` end-to-end protocol test
   over Connection A (sync command socket) and Connection B (async event stream):
   - Overlay mode (`useOverlay=true` -> `customInputPanelCallback` hides ClassicUI
     while inline `clientPreedit` renders).
   - Async `state_update` (`useOverlay=false` -> ClassicUI `CommonCandidateList`
     fallback + `seq` monotonicity guard).
   - ClassicUI mouse candidate selection (`select_candidate` -> commit + `rolling_ctx_`).
   - External WebView click (`commit` push -> commit + UI clear + `rolling_ctx_`).
   - `deactivate` / `reset` lifecycle.
   - Auto-reconnect across daemon restart & instant non-blocking pass-through when offline.
"""

from __future__ import annotations

import ctypes
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD_DIR = ROOT / "build"
LIB_PATH = BUILD_DIR / "libnexime.so"
HARNESS_PATH = BUILD_DIR / "test_nexime_headless"
MOCK_SELECT_REPLY_SEQ = 200
CORE_SETTINGS = {
    "schemaId": "xiaohe",
    "typoTolerant": False,
    "outputScript": "traditional",
    "layout": "vertical",
    "pageSize": 8,
    "uiScale": 1.15,
    "cloudPinyin": {"enabled": False, "provider": "auto"},
    "qwenEnabled": False,
    "qwenDevice": "gpu",
    "asyncPlugins": False,
    "llmSuggest": True,
}


class MockNeximeDaemon:
    def __init__(self, sock_path: Path) -> None:
        self.sock_path = sock_path
        self.server_sock: socket.socket | None = None
        self.running = False
        self.accept_thread: threading.Thread | None = None
        self.lock = threading.Lock()
        self.cmd_requests: list[dict] = []
        self.all_clients: list[socket.socket] = []
        self.event_clients: list[socket.socket] = []
        self.subscribed_event = threading.Event()
        self.next_reply_override: dict | None = None
        self.next_key_delay = 0.0

    def start(self) -> None:
        if self.sock_path.exists():
            self.sock_path.unlink()
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(str(self.sock_path))
        srv.listen(8)
        srv.settimeout(0.1)
        self.server_sock = srv
        self.running = True
        self.accept_thread = threading.Thread(target=self._accept_loop, daemon=True)
        self.accept_thread.start()

    def stop(self) -> None:
        self.running = False
        if self.server_sock is not None:
            try:
                self.server_sock.close()
            except OSError:
                pass
            self.server_sock = None
        with self.lock:
            for c in self.all_clients:
                try:
                    c.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    c.close()
                except OSError:
                    pass
            self.all_clients.clear()
            self.event_clients.clear()
        if self.accept_thread is not None:
            self.accept_thread.join(timeout=1.0)
        if self.sock_path.exists():
            try:
                self.sock_path.unlink()
            except OSError:
                pass

    def push_event(self, payload: dict) -> None:
        raw = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
        with self.lock:
            alive: list[socket.socket] = []
            for c in self.event_clients:
                try:
                    c.sendall(raw)
                    alive.append(c)
                except OSError:
                    try:
                        c.close()
                    except OSError:
                        pass
            self.event_clients = alive

    def _accept_loop(self) -> None:
        assert self.server_sock is not None
        while self.running:
            try:
                conn, _ = self.server_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            with self.lock:
                self.all_clients.append(conn)
            t = threading.Thread(target=self._client_loop, args=(conn,), daemon=True)
            t.start()

    def _client_loop(self, conn: socket.socket) -> None:
        buf = b""
        is_event_sub = False
        try:
            while self.running:
                chunk = conn.recv(4096)
                if not chunk:
                    break
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    if not line.strip():
                        continue
                    msg = json.loads(line.decode("utf-8"))
                    mtype = msg.get("type")
                    if mtype == "subscribe_events":
                        is_event_sub = True
                        conn.sendall(b'{"type":"subscribed"}\n')
                        with self.lock:
                            self.event_clients.append(conn)
                        self.subscribed_event.set()
                        break
                    if mtype == "get_fcitx_settings":
                        with self.lock:
                            self.cmd_requests.append(msg)
                        reply = {"type": "fcitx_settings_snapshot", "fcitxSettings": CORE_SETTINGS}
                        conn.sendall((json.dumps(reply) + "\n").encode("utf-8"))
                        continue
                    if mtype == "fcitx_settings":
                        with self.lock:
                            self.cmd_requests.append(msg)
                        conn.sendall(b'{"type":"fcitx_settings_ack"}\n')
                        continue
                    with self.lock:
                        self.cmd_requests.append(msg)
                        override = self.next_reply_override
                        self.next_reply_override = None
                        delay = self.next_key_delay if mtype == "key_event" else 0
                        if mtype == "key_event":
                            self.next_key_delay = 0
                    if delay:
                        time.sleep(delay)
                    reply = override if override is not None else self._default_reply(msg)
                    conn.sendall((json.dumps(reply, ensure_ascii=False) + "\n").encode("utf-8"))
                if is_event_sub:
                    while self.running:
                        time.sleep(0.05)
                    break
        except OSError:
            pass
        finally:
            if not is_event_sub:
                try:
                    conn.close()
                except OSError:
                    pass

    @staticmethod
    def _default_reply(msg: dict) -> dict:
        mtype = msg.get("type")
        if mtype == "key_event":
            k = msg.get("key", "")
            seq = msg.get("seq", 1)
            return {
                "type": "key_reply",
                "ic": msg.get("ic", ""),
                "seq": seq,
                "handled": True,
                "commit": "",
                "preedit": k,
                "auxUp": f"{k} [小鹤]",
                "subMode": "中",
                "useOverlay": True,
                "pageSize": 5,
                "cursorInPage": 0,
                "candidates": [{"id": "c0", "text": "下", "comment": ""}],
            }
        if mtype == "select_candidate":
            return {
                "type": "key_reply",
                "ic": msg.get("ic", ""),
                "seq": MOCK_SELECT_REPLY_SEQ,
                "handled": True,
                "commit": "香风智乃",
                "preedit": "",
                "auxUp": "",
                "subMode": "中",
                "useOverlay": False,
                "pageSize": 5,
                "cursorInPage": 0,
                "candidates": [],
            }
        if mtype == "reset":
            return {
                "type": "ack",
                "commit": "残余编码" if msg.get("reason") in ("focus_out", "switch_im") else "",
            }
        return {"type": "ack"}


def verify_binary_and_configs() -> None:
    print("=== 1. Binary, Symbol & Descriptor Verification ===")
    assert LIB_PATH.exists(), f"Missing {LIB_PATH}"

    nm_out = subprocess.check_output(["nm", "-D", str(LIB_PATH)], text=True)
    factory_lines = [ln for ln in nm_out.splitlines() if "fcitx_addon_factory" in ln]
    for ln in factory_lines:
        print("  [nm -D]", ln)
    symbols = {ln.split()[-1] for ln in factory_lines}
    assert "fcitx_addon_factory_instance_nexime" in symbols, "Missing fcitx_addon_factory_instance_nexime"
    assert "fcitx_addon_factory_instance" in symbols, "Missing fcitx_addon_factory_instance"

    ldd_out = subprocess.check_output(
        ["ldd", "-r", str(LIB_PATH)], stderr=subprocess.STDOUT, text=True
    )
    for ln in ldd_out.splitlines():
        print("  [ldd -r]", ln)
    assert "undefined symbol" not in ldd_out, f"Undefined symbols in ldd -r:\n{ldd_out}"
    assert "not found" not in ldd_out, f"Missing shared libs in ldd -r:\n{ldd_out}"

    ctypes.CDLL(str(LIB_PATH))
    print("  [dlopen] ctypes.CDLL loaded libnexime.so cleanly")

    addon_conf = (ROOT / "data" / "nexime-addon.conf").read_text(encoding="utf-8")
    im_conf = (ROOT / "data" / "nexime-im.conf").read_text(encoding="utf-8")
    for required in (
        "Name=Nexime",
        "Name[zh_CN]=千韵 Nexime",
        "Library=libnexime",
        "0=core:5.0.14",
        "OptionalDependencies=wayland;waylandim",
        "0=wayland",
        "1=waylandim",
    ):
        assert required in addon_conf, f"Missing {required} in nexime-addon.conf"
    for required in ("Name=Nexime", "Label=韵", "Addon=nexime", "LangCode=zh_CN"):
        assert required in im_conf, f"Missing {required} in nexime-im.conf"
    print("  [conf] data/nexime-addon.conf and data/nexime-im.conf verified")


def verify_headless_e2e() -> None:
    print("\n=== 2. Headless fcitx::Instance + Mock Socket E2E Verification ===")
    assert HARNESS_PATH.exists(), f"Missing {HARNESS_PATH}"

    tmpdir = Path(tempfile.mkdtemp(prefix="nexime-bridge-test-"))
    try:
        sock_path = tmpdir / "nexime.sock"
        daemon = MockNeximeDaemon(sock_path)
        daemon.start()

        env = os.environ.copy()
        env["XDG_RUNTIME_DIR"] = str(tmpdir)
        env["XDG_CONFIG_HOME"] = str(tmpdir / "config")
        fcitx_config = Path(env["XDG_CONFIG_HOME"]) / "fcitx5"
        fcitx_config.mkdir(parents=True)
        (fcitx_config / "config").write_text(
            "[Behavior]\nShowInputMethodInformation=False\n"
            "ShowFirstInputMethodInformation=False\n",
            encoding="utf-8",
        )
        native_config = fcitx_config / "conf" / "nexime.conf"
        native_config.parent.mkdir()
        native_config.write_text(
            f"# Nexime Core Unix Socket\nSocketPath={sock_path}\n"
            "# Force ClassicUI popup even when WebView overlay is connected\n"
            "# ForceClassicUI=False\n",
            encoding="utf-8",
        )

        proc = subprocess.Popen(
            [str(HARNESS_PATH)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
        )
        assert proc.stdin is not None and proc.stdout is not None

        def send_op(payload: dict) -> dict:
            proc.stdin.write(json.dumps(payload) + "\n")
            proc.stdin.flush()
            line = proc.stdout.readline()
            assert line, f"Harness exited unexpectedly: {proc.stderr.read() if proc.stderr else ''}"
            return json.loads(line)

        ready = json.loads(proc.stdout.readline())
        ic_uuid = ready["uuid"]
        assert len(ic_uuid) == 32
        print(f"  [harness] Ready with IC UUID = {ic_uuid}")

        assert daemon.subscribed_event.wait(timeout=2.0), "Connection B did not subscribe"
        print("  [Conn B] Subscribed with {'type': 'subscribe_events'}")

        assert daemon.cmd_requests[0] == {"type": "get_fcitx_settings"}
        assert daemon.cmd_requests[1]["fcitxSettings"] == CORE_SETTINGS
        imported = native_config.read_text(encoding="utf-8").splitlines()
        assert {
            "Schema=xiaohe", "TypoTolerant=False", "OutputScript=traditional",
            "Layout=vertical", "PageSize=8", "UiScale=115",
            "CloudPinyin=False", "QwenEnabled=False",
            "QwenDevice=gpu", "AsyncPlugins=False", "LlmSuggest=True",
            f"SocketPath={sock_path}",
        }.issubset(imported), imported
        assert {"CloudProvider=auto_", "# CloudProvider=auto_"}.intersection(imported), imported
        assert "CloudPinyin=False" in (fcitx_config / "conf" / "nexime.conf").read_text()
        assert send_op({"op": "cloud_toggle"}) == {"cloudPinyin": True}
        assert daemon.cmd_requests[-1]["fcitxSettings"]["cloudPinyin"]["enabled"] is True
        assert "CloudPinyin=True" in (fcitx_config / "conf" / "nexime.conf").read_text()
        assert send_op({"op": "cloud_toggle"}) == {"cloudPinyin": False}
        print("  [config] Migrated legacy-only config before startup sync; status toggle persisted")

        # 1. Keystroke 'x' with useOverlay=True -> Overlay suppression check
        daemon.next_key_delay = 0.12
        st1 = send_op({"op": "key", "key": "x"})
        assert st1["filtered"] is True, "Delayed first pinyin key leaked to the application"
        assert st1["clientPreedit"] == "x"
        if st1["hasCustomCallback"] is not None:
            assert st1["hasCustomCallback"] is True, "CustomInputPanelCallback must be set when useOverlay=True"
        assert st1["hasCandidateList"] is False, "ClassicUI candidateList must NOT be populated when useOverlay=True"
        assert st1["auxUp"] == "", "ClassicUI auxUp must NOT be populated when useOverlay=True"

        req1 = daemon.cmd_requests[-1]
        assert req1["type"] == "key_event"
        assert req1["ic"] == ic_uuid
        assert req1["program"] == "kitty"
        assert req1["sym"] == ord("x")
        assert req1["key"] == "x"
        assert req1["cursor"]["x"] == 420 and req1["cursor"]["y"] == 360
        assert req1["cursor"]["w"] == 2 and req1["cursor"]["h"] == 24
        assert req1["cursor"]["frontend"] == "wayland"
        assert req1["cursor"]["relativeRect"] is False
        print("  [Conn A] key_event + Overlay suppression (ClassicUI hidden) OK")

        # 2. Async state_update with ClassicUI fallback (useOverlay=False) + stale seq rejection
        daemon.push_event({
            "type": "state_update",
            "ic": ic_uuid,
            "seq": req1["seq"],
            "preedit": "xiang'feng'zhi'nai",
            "auxUp": "xiangfengzhinai [AI·142ms]",
            "subMode": "中",
            "useOverlay": False,
            "pageSize": 5,
            "cursorInPage": 0,
            "candidates": [
                {"id": "c0", "text": "香风智乃", "comment": "AI"},
                {"id": "c1", "text": "向风", "comment": ""},
            ],
        })
        # Also push a stale seq=0 update right after — must be ignored!
        daemon.push_event({
            "type": "state_update",
            "ic": ic_uuid,
            "seq": 0,
            "preedit": "STALE_MUST_IGNORE",
            "auxUp": "STALE",
            "subMode": "En",
            "useOverlay": False,
            "pageSize": 5,
            "cursorInPage": 0,
            "candidates": [{"id": "s0", "text": "STALE", "comment": ""}],
        })
        st2 = send_op({"op": "pump", "ms": 80})
        assert st2["clientPreedit"] == "xiang'feng'zhi'nai"
        if st2["hasCustomCallback"] is not None:
            assert st2["hasCustomCallback"] is False, "CustomInputPanelCallback must be cleared when useOverlay=False"
        assert st2["hasCandidateList"] is True
        assert st2["auxUp"] == "xiangfengzhinai [AI·142ms]", st2
        assert st2["candidates"][0] == {"text": "香风智乃", "comment": "AI"}
        assert st2["subMode"] == "中"
        print("  [Conn B] state_update ClassicUI fallback + stale seq guard OK")

        # 3. ClassicUI mouse click candidate selection
        st3 = send_op({"op": "select_cand", "index": 0})
        assert st3["commits"] == ["香风智乃"]
        assert st3["clientPreedit"] == ""
        assert st3["hasCandidateList"] is False
        assert daemon.cmd_requests[-1] == {
            "type": "select_candidate",
            "ic": ic_uuid,
            "globalIndex": 0,
        }
        print("  [Conn A] ClassicUI NeximeCandidateWord::select -> select_candidate -> commit OK")

        cloud_state = {
            "type": "state_update", "ic": ic_uuid, "seq": MOCK_SELECT_REPLY_SEQ + 1,
            "preedit": "nihao", "useOverlay": False, "pageSize": 5,
            "candidates": [{"id": "local", "text": "你好"}],
            "reserveAsyncRow": True,
            "asyncCandidates": [{"id": "cloud_1_0", "text": "妮好", "globalIndex": 0}],
            "asyncCursor": -1,
        }
        daemon.push_event(dict(cloud_state, asyncCandidates=[]))
        placeholder = send_op({"op": "pump", "ms": 80})
        assert placeholder["auxDown"] == "…"
        assert placeholder["candidates"][0]["text"] == "你好"
        daemon.push_event(cloud_state)
        primary = send_op({"op": "pump", "ms": 80})
        assert primary["candidates"][0]["text"] == "你好"
        assert "异步 ↓" in primary["auxDown"]
        daemon.push_event(dict(cloud_state, asyncCursor=0))
        focused = send_op({"op": "pump", "ms": 80})
        assert focused["candidates"][0]["text"] == "妮好"
        assert "›1.妮好" in focused["auxDown"]
        assert focused["cursorIndex"] == 0
        print("  [Conn B] ClassicUI cloud row label and native async focus OK")

        for key, sym in (("Shift_L", 65505), ("Shift_R", 65506)):
            for is_release in (False, True):
                send_op({"op": "key", "key": key, "isRelease": is_release})
                request = daemon.cmd_requests[-1]
                assert request["sym"] == sym
                assert request["isRelease"] is is_release
                assert request["source"] == "fcitx5"
        print("  [Conn A] Both Shift keys forwarded on press and release with Fcitx source")

        # 4. Verify rolling_ctx_ is sent on next key_event
        _ = send_op({"op": "key", "key": "x"})
        assert daemon.cmd_requests[-1]["ctx"] == "香风智乃"
        print("  [Context] rolling_ctx_ ('香风智乃') forwarded in next key_event OK")

        # 5. External WebView partial-selection commit + state_update + unfocused guard
        last_seen_seq = daemon.cmd_requests[-1]["seq"]
        daemon.push_event({
            "type": "commit",
            "ic": ic_uuid,
            "text": "保登心爱",
        })
        daemon.push_event({
            "type": "state_update",
            "ic": ic_uuid,
            "seq": last_seen_seq + 1,
            "preedit": "xin'ai",
            "auxUp": "",
            "subMode": "中",
            "useOverlay": False,
            "pageSize": 5,
            "cursorInPage": 0,
            "candidates": [{"id": "p0", "text": "心爱", "comment": ""}],
        })
        st5 = send_op({"op": "pump", "ms": 80})
        assert st5["commits"] == ["香风智乃", "保登心爱"]
        assert st5["clientPreedit"] == "xin'ai", "Partial-selection state_update must not be dropped!"
        # Unfocused IC must reject external async commit
        _ = send_op({"op": "reset"})
        _ = send_op({"op": "set_focus", "focused": False})
        daemon.push_event({
            "type": "commit",
            "ic": ic_uuid,
            "text": "SHOULD_NOT_COMMIT_UNFOCUSED",
        })
        st5b = send_op({"op": "pump", "ms": 60})
        assert st5b["commits"] == ["香风智乃", "保登心爱"]
        _ = send_op({"op": "set_focus", "focused": True})
        print("  [Conn B] External WebView commit + partial-selection state_update + hasFocus() guard OK")

        # 6. Deactivate lifecycle (focus_out vs switch_im)
        st6 = send_op({"op": "deactivate", "event": "focus_out"})
        assert daemon.cmd_requests[-1] == {
            "type": "reset",
            "ic": ic_uuid,
            "reason": "focus_out",
            "seq": daemon.cmd_requests[-1]["seq"],
        }
        assert st6["commits"] == ["香风智乃", "保登心爱", "残余编码"]
        st6_sw = send_op({"op": "deactivate", "event": "switch_im"})
        assert daemon.cmd_requests[-1] == {
            "type": "reset",
            "ic": ic_uuid,
            "reason": "switch_im",
            "seq": daemon.cmd_requests[-1]["seq"],
        }
        assert st6_sw["commits"] == ["香风智乃", "保登心爱", "残余编码", "残余编码"]
        print("  [Lifecycle] deactivate -> reset(reason=focus_out & switch_im) + commit OK")

        # 7. Ordered typing and recovery across the reply deadline.
        start = len(daemon.cmd_requests)
        for letter, delay in (("n", 0.09), ("i", 0.16), ("h", 0.075)):
            daemon.next_key_delay = delay
            reply = send_op({"op": "key", "key": letter})
            assert reply["filtered"] and reply["clientPreedit"] == letter
        ordered = daemon.cmd_requests[start:]
        assert [r["key"] for r in ordered] == ["n", "i", "h"]
        assert [r["seq"] for r in ordered] == list(range(ordered[0]["seq"], ordered[0]["seq"] + 3))
        daemon.next_key_delay = 0.45
        delayed = send_op({"op": "key", "key": "semicolon"})
        assert delayed["filtered"] and delayed["clientPreedit"] == "h"
        failed_req = daemon.cmd_requests[-1]
        assert failed_req["key"] == "semicolon"
        stale = {"type": "state_update", "ic": ic_uuid, "seq": failed_req["seq"], "preedit": "STALE"}
        daemon.push_event(stale)
        assert send_op({"op": "pump", "ms": 170})["clientPreedit"] == "h"
        recovered = send_op({"op": "key", "key": "k"})
        assert recovered["filtered"] and recovered["clientPreedit"] == "k"
        reset_req, next_req = daemon.cmd_requests[-2:]
        assert (reset_req["type"], reset_req["reason"], reset_req["seq"]) == ("reset", "reset", failed_req["seq"])
        assert next_req["seq"] == failed_req["seq"] + 1
        assert sum(r.get("key") == "semicolon" for r in daemon.cmd_requests[start:]) == 1
        daemon.push_event(stale)
        assert send_op({"op": "pump", "ms": 80})["clientPreedit"] == "k"
        print("  [Latency] 75–160 ms keys stayed ordered; expired key stayed filtered and stale preedit was rejected")
        _ = send_op({"op": "reset"})

        # 8. Daemon restart auto-reconnect + offline clean fallback
        daemon.stop()
        t0 = time.monotonic()
        st_off = send_op({"op": "key", "key": "a"})
        dt_ms = (time.monotonic() - t0) * 1000.0
        assert st_off["filtered"] is False, "Unreachable daemon must let normal ASCII keys pass through"
        print(f"  [Offline] Unreachable daemon passed key through cleanly in {dt_ms:.1f}ms")

        daemon.subscribed_event.clear()
        daemon.start()
        st_re = send_op({"op": "key", "key": "n"})
        assert st_re["filtered"] is True and st_re["clientPreedit"] == "n"
        assert daemon.subscribed_event.wait(timeout=1.5), "Connection B did not auto-reconnect"
        print("  [Reconnect] Both Connection A and Connection B auto-reconnected cleanly")

        proc.stdin.write('{"op":"quit"}\n')
        proc.stdin.flush()
        rc = proc.wait(timeout=2.0)
        assert rc == 0, f"Harness exited with non-zero code {rc}"

        restart_at = len(daemon.cmd_requests)
        subprocess.run(
            [str(HARNESS_PATH)], input='{"op":"quit"}\n', capture_output=True,
            text=True, env=env, check=True, timeout=3.0,
        )
        first_request = daemon.cmd_requests[restart_at]
        assert first_request == {"type": "fcitx_settings", "fcitxSettings": CORE_SETTINGS}
        print("  [config] Restart read the native config without reimporting")
        daemon.stop()
    finally:
        shutil.rmtree(tmpdir, ignore_errors=True)


if __name__ == "__main__":
    verify_binary_and_configs()
    verify_headless_e2e()
    print("\nALL FCITX5-BRIDGE VERIFICATION CHECKS PASSED!")
    sys.exit(0)
