#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#include <objbase.h>
#include <shellapi.h>

#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "common/protocol.hpp"
#include "common/utf8_win.hpp"
#include "engine/pipeline.hpp"
#include "server/candidate_window.hpp"
#include "server/pipe_server.hpp"
#include "server/settings_http_server.hpp"
#include "server/tray_icon.hpp"

namespace {

using json = nlohmann::json;

constexpr wchar_t kMsgWndClass[] = L"NeximeServerMessageWindow";

constexpr UINT WM_APP_UPDATE_UI = WM_APP + 1;
constexpr UINT WM_APP_HIDE_UI = WM_APP + 2;
constexpr UINT WM_APP_CONFIG_CHANGED = WM_APP + 3;
constexpr UINT WM_APP_QUIT = WM_APP + 4;
constexpr UINT WM_APP_TRAY = WM_APP + 5;
constexpr UINT WM_APP_OPEN_SETTINGS = WM_APP + 6;

struct AppContext {
    nexime::engine::NeximeEngine *engine = nullptr;
    nexime::server::PipeServer *pipe_server = nullptr;
    nexime::server::SettingsHttpServer *settings_http = nullptr;
    nexime::server::CandidateWindow *candidate_win = nullptr;
    nexime::server::TrayIcon *tray = nullptr;
    std::string last_sub_mode = "\u4E2D";
};

void enable_per_monitor_dpi_v2() {
    HMODULE user32 = GetModuleHandleW(L"user32.dll");
    if (!user32) return;
    using SetProcessDpiAwarenessContextFn = BOOL(WINAPI *)(DPI_AWARENESS_CONTEXT);
    auto fn = reinterpret_cast<SetProcessDpiAwarenessContextFn>(
        reinterpret_cast<void *>(GetProcAddress(user32, "SetProcessDpiAwarenessContext")));
    if (fn) {
        fn(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }
}

void ensure_cli_console() {
    HANDLE h_out = GetStdHandle(STD_OUTPUT_HANDLE);
    if (h_out == nullptr || h_out == INVALID_HANDLE_VALUE || GetFileType(h_out) == FILE_TYPE_UNKNOWN) {
        if (AttachConsole(ATTACH_PARENT_PROCESS)) {
            std::freopen("CONOUT$", "w", stdout);
            std::freopen("CONOUT$", "w", stderr);
        }
    }
    SetConsoleOutputCP(CP_UTF8);
}

std::vector<std::string> get_utf8_args() {
    std::vector<std::string> args;
    int argc = 0;
    LPWSTR *wargv = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (!wargv) return args;
    args.reserve(static_cast<size_t>(argc));
    for (int i = 0; i < argc; ++i) {
        args.push_back(nexime::util::wide_to_utf8(wargv[i]));
    }
    LocalFree(wargv);
    return args;
}

struct SimKey {
    uint32_t sym = 0;
    std::string key;
    uint32_t states = 0;
};

// Parse simulation key sequence; supports literal ASCII chars plus braced tokens:
// {space}, {enter}, {bs}, {esc}, {tab}, {left}, {right}, {up}, {down}, {pgup}, {pgdn}, {del}, {f4}
std::vector<SimKey> parse_sim_keys(const std::string &spec) {
    std::vector<SimKey> keys;
    size_t i = 0;
    while (i < spec.size()) {
        if (spec[i] == '{') {
            size_t close = spec.find('}', i + 1);
            if (close != std::string::npos) {
                std::string tok = spec.substr(i + 1, close - i - 1);
                SimKey sk{};
                if (tok == "space" || tok == "sp") {
                    sk.sym = nexime::proto::SYM_SPACE;
                    sk.key = " ";
                } else if (tok == "enter" || tok == "return" || tok == "ret") {
                    sk.sym = nexime::proto::SYM_RETURN;
                    sk.key = "Return";
                } else if (tok == "bs" || tok == "backspace") {
                    sk.sym = nexime::proto::SYM_BACKSPACE;
                    sk.key = "BackSpace";
                } else if (tok == "esc" || tok == "escape") {
                    sk.sym = nexime::proto::SYM_ESCAPE;
                    sk.key = "Escape";
                } else if (tok == "tab") {
                    sk.sym = nexime::proto::SYM_TAB;
                    sk.key = "Tab";
                } else if (tok == "left") {
                    sk.sym = nexime::proto::SYM_LEFT;
                    sk.key = "Left";
                } else if (tok == "right") {
                    sk.sym = nexime::proto::SYM_RIGHT;
                    sk.key = "Right";
                } else if (tok == "up") {
                    sk.sym = nexime::proto::SYM_UP;
                    sk.key = "Up";
                } else if (tok == "down") {
                    sk.sym = nexime::proto::SYM_DOWN;
                    sk.key = "Down";
                } else if (tok == "pgup") {
                    sk.sym = nexime::proto::SYM_PAGE_UP;
                    sk.key = "Page_Up";
                } else if (tok == "pgdn") {
                    sk.sym = nexime::proto::SYM_PAGE_DOWN;
                    sk.key = "Page_Down";
                } else if (tok == "del" || tok == "delete") {
                    sk.sym = nexime::proto::SYM_DELETE;
                    sk.key = "Delete";
                } else if (tok == "f4") {
                    sk.sym = nexime::proto::SYM_F4;
                    sk.key = "F4";
                } else if (tok.size() == 1) {
                    unsigned char ch = static_cast<unsigned char>(tok[0]);
                    sk.sym = ch;
                    sk.key = tok;
                }
                if (sk.sym != 0) keys.push_back(std::move(sk));
                i = close + 1;
                continue;
            }
        }
        unsigned char ch = static_cast<unsigned char>(spec[i]);
        SimKey sk{};
        if (ch == ' ') {
            sk.sym = nexime::proto::SYM_SPACE;
            sk.key = " ";
        } else if (ch == '\n' || ch == '\r') {
            sk.sym = nexime::proto::SYM_RETURN;
            sk.key = "Return";
        } else {
            sk.sym = ch;
            sk.key.assign(1, spec[i]);
            if (ch >= 'A' && ch <= 'Z') {
                sk.states = nexime::proto::MOD_SHIFT;
            }
        }
        keys.push_back(std::move(sk));
        ++i;
    }
    return keys;
}

int run_cli_status(uint32_t sid) {
    ensure_cli_console();
    std::string resp;
    if (nexime::server::PipeServer::send_command_request(sid, "{\"type\":\"status\"}", resp)) {
        std::cout << resp << "\n";
        return 0;
    }
    std::cout << json({{"ok", false}, {"running", false}}).dump() << "\n";
    return 1;
}

int run_cli_quit(uint32_t sid) {
    ensure_cli_console();
    std::string resp;
    if (nexime::server::PipeServer::send_command_request(sid, "{\"type\":\"quit\"}", resp)) {
        std::cout << resp << "\n";
        return 0;
    }
    std::cout << json({{"ok", false}, {"running", false}}).dump() << "\n";
    return 1;
}

int run_cli_simulate(
    uint32_t sid,
    const std::string &keys_spec,
    bool force_local,
    const std::string &schema_override,
    const std::string &ctx_text) {
    ensure_cli_console();

    const auto sim_keys = parse_sim_keys(keys_spec);
    const std::string sim_ic = "cli-simulate";

    // Try running server over Named Pipe first unless --local was requested.
    if (!force_local) {
        std::string ping_resp;
        if (nexime::server::PipeServer::send_command_request(sid, "{\"type\":\"ping\"}", ping_resp, 400)) {
            if (!schema_override.empty()) {
                std::string dummy;
                json set_req = {{"type", "set_schema"}, {"schemaId", schema_override}};
                nexime::server::PipeServer::send_command_request(sid, set_req.dump(), dummy);
            }

            std::string dummy_reset;
            nexime::server::PipeServer::send_command_request(
                sid, json({{"type", "reset"}, {"ic", sim_ic}, {"reason", "simulate_reset"}}).dump(), dummy_reset);

            json last_reply = json::object();
            std::string total_committed;
            uint64_t seq = 1;
            for (const auto &sk : sim_keys) {
                json req = {
                    {"type", "key_event"},
                    {"ic", sim_ic},
                    {"program", "nexime-cli"},
                    {"seq", seq++},
                    {"sym", sk.sym},
                    {"key", sk.key},
                    {"states", sk.states},
                    {"isRelease", false},
                    {"ctx", ctx_text},
                };
                std::string reply_str;
                if (!nexime::server::PipeServer::send_command_request(sid, req.dump(), reply_str)) {
                    break;
                }
                auto parsed = json::parse(reply_str, nullptr, false);
                if (!parsed.is_discarded()) {
                    last_reply = parsed;
                    std::string c = parsed.value("commit", std::string());
                    if (!c.empty()) total_committed += c;
                }
            }

            nexime::server::PipeServer::send_command_request(
                sid, json({{"type", "reset"}, {"ic", sim_ic}, {"reason", "simulate_reset"}}).dump(), dummy_reset);

            json out = {
                {"mode", "pipe"},
                {"keys", keys_spec},
                {"committed", total_committed},
                {"lastReply", last_reply},
            };
            std::cout << out.dump(2) << "\n";
            return 0;
        }
    }

    // Local headless engine fallback
    nexime::engine::NeximeEngine engine;
    engine.init(nexime::util::get_local_data_dir(), nexime::util::get_config_dir());
    if (!schema_override.empty()) {
        engine.set_schema(schema_override);
    }

    nexime::proto::KeyReply last_reply{};
    std::string total_committed;
    uint64_t seq = 1;
    for (const auto &sk : sim_keys) {
        nexime::proto::KeyEventRequest req;
        req.ic = sim_ic;
        req.program = "nexime-cli";
        req.seq = seq++;
        req.sym = sk.sym;
        req.key = sk.key;
        req.states = sk.states;
        req.is_release = false;
        req.ctx = ctx_text;

        last_reply = engine.handle_key_event(req);
        if (!last_reply.commit.empty()) {
            total_committed += last_reply.commit;
        }
    }

    auto last_json = json::parse(
        nexime::server::PipeServer::serialize_key_reply(last_reply, "key_reply"), nullptr, false);
    auto status_json = json::parse(
        nexime::server::PipeServer::serialize_status_snapshot(engine.status()), nullptr, false);

    json out = {
        {"mode", "local"},
        {"keys", keys_spec},
        {"committed", total_committed},
        {"lastReply", last_json},
        {"status", status_json},
    };
    std::cout << out.dump(2) << "\n";
    engine.shutdown();
    return 0;
}

LRESULT CALLBACK msg_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    AppContext *ctx = nullptr;
    if (msg == WM_NCCREATE) {
        auto *cs = reinterpret_cast<CREATESTRUCTW *>(lParam);
        ctx = static_cast<AppContext *>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(ctx));
    } else {
        ctx = reinterpret_cast<AppContext *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    }

    if (ctx && ctx->tray && ctx->tray->handle_message(msg, wParam, lParam)) {
        return 0;
    }

    switch (msg) {
    case WM_APP_UPDATE_UI: {
        std::unique_ptr<nexime::proto::KeyReply> reply(
            reinterpret_cast<nexime::proto::KeyReply *>(lParam));
        if (ctx && reply && ctx->engine) {
            const auto current = ctx->engine->active_state(reply->ic);
            if (!current) return 0;
            if (ctx->candidate_win) {
                ctx->candidate_win->update(*current);
            }
            if (ctx->tray && current->sub_mode != ctx->last_sub_mode) {
                ctx->last_sub_mode = current->sub_mode;
                ctx->tray->refresh();
            }
        }
        return 0;
    }

    case WM_APP_HIDE_UI:
        if (ctx && ctx->candidate_win) {
            ctx->candidate_win->hide();
        }
        return 0;

    case WM_APP_CONFIG_CHANGED:
        if (ctx && ctx->engine) {
            auto cfg = ctx->engine->config();
            if (ctx->candidate_win) {
                ctx->candidate_win->apply_config(cfg);
            }
            if (ctx->tray) {
                ctx->last_sub_mode = ctx->engine->is_english_mode() ? "En" : "\u4E2D";
                ctx->tray->refresh();
            }
        }
        return 0;

    case WM_APP_OPEN_SETTINGS:
        if (ctx && ctx->settings_http && ctx->settings_http->port() > 0) {
            nexime::server::open_shared_settings_window(ctx->settings_http->port());
        }
        return 0;

    case WM_APP_QUIT:
    case WM_CLOSE:
        PostQuitMessage(0);
        return 0;

    case WM_ENDSESSION:
        if (wParam) {
            PostQuitMessage(0);
        }
        return 0;

    default:
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

} // namespace

int main() {
    enable_per_monitor_dpi_v2();

    const DWORD sid = nexime::util::current_session_id();
    const auto args = get_utf8_args();

    // Handle CLI utility flags before acquiring daemon mutex or starting GUI.
    bool do_status = false;
    bool do_quit = false;
    bool do_simulate = false;
    bool do_open_settings = false;
    bool sim_local = false;
    std::string sim_keys;
    std::string sim_schema;
    std::string sim_ctx;

    for (size_t i = 1; i < args.size(); ++i) {
        const std::string &a = args[i];
        if (a == "--status") {
            do_status = true;
        } else if (a == "--quit") {
            do_quit = true;
        } else if (a == "--settings") {
            do_open_settings = true;
        } else if (a == "--simulate" && i + 1 < args.size()) {
            do_simulate = true;
            sim_keys = args[++i];
        } else if (a == "--local") {
            sim_local = true;
        } else if (a == "--schema" && i + 1 < args.size()) {
            sim_schema = args[++i];
        } else if (a == "--ctx" && i + 1 < args.size()) {
            sim_ctx = args[++i];
        }
    }

    if (do_status) {
        return run_cli_status(sid);
    }
    if (do_quit) {
        return run_cli_quit(sid);
    }
    if (do_simulate) {
        return run_cli_simulate(sid, sim_keys, sim_local, sim_schema, sim_ctx);
    }

    // Single-instance guard per Windows session.
    const std::wstring mutex_name = nexime::proto::single_instance_mutex_name(sid);
    HANDLE single_mutex = CreateMutexW(nullptr, TRUE, mutex_name.c_str());
    if (!single_mutex) {
        return 1;
    }
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        CloseHandle(single_mutex);
        return 0;
    }

    HRESULT com_hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

    HINSTANCE hinst = GetModuleHandleW(nullptr);
    const auto data_dir = nexime::util::get_local_data_dir();
    const auto config_dir = nexime::util::get_config_dir();

    nexime::engine::NeximeEngine engine;
    engine.init(data_dir, config_dir);

    nexime::server::PipeServer pipe_server(engine);
    nexime::server::SettingsHttpServer settings_http(engine, data_dir, config_dir);
    nexime::server::CandidateWindow candidate_win;
    nexime::server::TrayIcon tray;

    AppContext app_ctx{};
    app_ctx.engine = &engine;
    app_ctx.pipe_server = &pipe_server;
    app_ctx.settings_http = &settings_http;
    app_ctx.candidate_win = &candidate_win;
    app_ctx.tray = &tray;
    app_ctx.last_sub_mode = engine.is_english_mode() ? "En" : "\u4E2D";

    // Create hidden top-level message window (receives TaskbarCreated, WM_ENDSESSION, and WM_APP_* marshalling).
    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(wc);
    wc.lpfnWndProc = &msg_wnd_proc;
    wc.hInstance = hinst;
    wc.lpszClassName = kMsgWndClass;
    RegisterClassExW(&wc);

    HWND msg_hwnd = CreateWindowExW(
        0,
        kMsgWndClass,
        L"NeximeServerMessageWindow",
        WS_OVERLAPPED,
        0, 0, 0, 0,
        nullptr,
        nullptr,
        hinst,
        &app_ctx);

    if (!msg_hwnd) {
        engine.shutdown();
        if (SUCCEEDED(com_hr)) CoUninitialize();
        ReleaseMutex(single_mutex);
        CloseHandle(single_mutex);
        return 1;
    }

    auto post_ui_update = [msg_hwnd](const nexime::proto::KeyReply &reply) {
        auto *copy = new nexime::proto::KeyReply(reply);
        if (!PostMessageW(msg_hwnd, WM_APP_UPDATE_UI, 0, reinterpret_cast<LPARAM>(copy))) {
            delete copy;
        }
    };
    auto post_ui_hide = [msg_hwnd]() {
        PostMessageW(msg_hwnd, WM_APP_HIDE_UI, 0, 0);
    };
    auto post_config_changed = [msg_hwnd]() {
        PostMessageW(msg_hwnd, WM_APP_CONFIG_CHANGED, 0, 0);
    };
    auto post_quit = [msg_hwnd]() {
        PostMessageW(msg_hwnd, WM_APP_QUIT, 0, 0);
    };
    auto post_open_settings = [msg_hwnd]() {
        PostMessageW(msg_hwnd, WM_APP_OPEN_SETTINGS, 0, 0);
    };

    // Create native Direct2D/DirectWrite candidate window.
    candidate_win.create(hinst);
    candidate_win.apply_config(engine.config());

    candidate_win.set_select_callback([&](const std::string &ic, int index, const std::string &async_id) {
        if (ic.empty() || ic != engine.active_ic()) return;
        auto reply = async_id.empty() ? engine.handle_select_on_page(ic, index) :
            engine.handle_select_candidate(ic, index, async_id);
        if (!reply.handled) return;
        candidate_win.update(reply);
        if (!async_id.empty() && !reply.commit.empty()) {
            pipe_server.broadcast_commit(reply.ic, reply.commit);
        }
        pipe_server.broadcast_state_update(reply);
    });

    candidate_win.set_flip_page_callback([&](int delta) {
        std::string ic = engine.active_ic();
        if (ic.empty()) return;
        auto reply = engine.handle_flip_page(ic, delta);
        candidate_win.update(reply);
        pipe_server.broadcast_state_update(reply);
    });

    // Wire engine async & lifecycle callbacks.
    engine.set_async_state_callback([&pipe_server, post_ui_update](const nexime::proto::KeyReply &update) {
        pipe_server.broadcast_state_update(update);
        post_ui_update(update);
    });

    engine.set_external_commit_callback([&pipe_server](const std::string &ic, const std::string &text) {
        pipe_server.broadcast_commit(ic, text);
    });

    engine.set_config_changed_callback([post_config_changed](const nexime::engine::UserConfig &) {
        post_config_changed();
    });
    engine.set_open_settings_callback(post_open_settings);

    // Start local loopback Settings & Plugin Center HTTP server (127.0.0.1).
    settings_http.start(18991);

    // Wire Named Pipe server callbacks & start listeners.
    pipe_server.set_ui_update_callback(post_ui_update);
    pipe_server.set_ui_hide_callback(post_ui_hide);
    pipe_server.set_quit_callback(post_quit);
    pipe_server.start(sid);

    // Create system tray icon.
    tray.set_settings_port(settings_http.port());
    tray.create(msg_hwnd, WM_APP_TRAY, engine, data_dir, post_quit, post_open_settings);
    if (do_open_settings) {
        post_open_settings();
    }

    // Win32 UI message loop.
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    // Graceful shutdown in reverse dependency order.
    pipe_server.stop();
    settings_http.stop();
    tray.destroy();
    candidate_win.destroy();
    engine.shutdown();

    DestroyWindow(msg_hwnd);
    if (SUCCEEDED(com_hr)) {
        CoUninitialize();
    }
    ReleaseMutex(single_mutex);
    CloseHandle(single_mutex);
    return 0;
}
