#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <string>

#include <nlohmann/json.hpp>

#include "common/protocol.hpp"
#include "common/utf8_win.hpp"
#include "engine/chinese_script.hpp"
#include "engine/config.hpp"
#include "engine/pipeline.hpp"
#include "engine/plugin_manager.hpp"
#include "server/settings_http_server.hpp"

using nlohmann::json;
using namespace nexime;
using namespace nexime::engine;
using namespace nexime::server;

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                              \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected true: " << #cond << "\n";                          \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_EQ(a, b)                                                                \
    do {                                                                               \
        auto _va = (a);                                                                \
        auto _vb = (b);                                                                \
        if (!(_va == _vb)) {                                                           \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected " << #a << " == " << #b                            \
                      << " (got '" << _va << "' vs '" << _vb << "')\n";                \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

proto::KeyReply send_key(NeximeEngine &eng, uint32_t sym, const std::string &key = "") {
    static uint64_t seq = 1;
    proto::KeyEventRequest req;
    req.ic = "plugin_test_ic";
    req.program = "test_windows_plugins";
    req.seq = seq++;
    req.sym = sym;
    req.key = key;
    return eng.handle_key_event(req);
}

proto::KeyReply type_ascii(NeximeEngine &eng, const std::string &text) {
    proto::KeyReply last;
    for (char ch : text) {
        last = send_key(eng, static_cast<uint32_t>(static_cast<unsigned char>(ch)), std::string(1, ch));
    }
    return last;
}

bool has_cand_text(const proto::KeyReply &r, const std::string &text) {
    for (const auto &c : r.page_candidates) {
        if (c.text == text) return true;
    }
    return false;
}

void test_portable_js_discovery_and_persistence(const std::filesystem::path &temp_root) {
    std::cout << "[TEST] Portable .nexplugin.js discovery, schema extraction & plugin_settings.json persistence\n";
    auto data_dir = temp_root / "data_p1";
    auto cfg_dir = temp_root / "cfg_p1";
    std::error_code ec;
    std::filesystem::create_directories(data_dir / "plugins", ec);
    std::filesystem::create_directories(cfg_dir, ec);

    // Pre-drop a cross-platform @nexime/sdk portable plugin with JS comments, methods, settings & rules
    const char *portable_js = R"JS(
import { definePlugin } from "@nexime/sdk";

// Cross-platform portable note tagger
export default definePlugin({
  id: "pomodoro_note",
  name: "番茄钟快捷笔记",
  version: "1.3.0",
  description: "跨平台便携插件：在 Linux / Android / Windows 共享同一套 schema",
  triggers: ["/pomo", "pomonow"],
  platforms: ["linux", "android", "windows"],
  settings: [
    { key: "prefixTag", label: "前缀标签", description: "笔记标签", type: "string", default: "[POMO]" },
    { key: "minutes", label: "默认时长", description: "分钟", type: "number", defaultValue: 25, min: 5, max: 120 },
    { key: "style", label: "输出风格", type: "select", default: "compact", options: [
      { label: "紧凑", value: "compact" },
      { label: "详细", value: "verbose" },
    ]},
    { key: "enabledSound", label: "提示标记", type: "boolean", default: true },
  ],
  settingsPanel: {
    title: "番茄钟高级说明",
    html: "<div>支持 /pomo <主题></div>",
  },
  rules: [
    { prefix: "/pomo", template: "{{settings.prefixTag}} ({{settings.minutes}}m) {{args}}", comment: "番茄钟笔记", badge: "便携", score: 220 },
    { match: "pomonow", text: "{{settings.prefixTag}}-{{settings.minutes}}m", comment: "快捷词", score: 215 },
  ],
  translators: [
    { name: "pomodoro_js_hook", mode: "sync", translate(ctx) { return []; } },
  ],
});
)JS";

    {
        std::ofstream ofs(data_dir / "plugins" / "pomodoro.nexplugin.js", std::ios::binary);
        ofs << portable_js;
    }

    NeximeEngine eng;
    EXPECT_TRUE(eng.init(data_dir, cfg_dir));

    // Verify builtin + portable plugin discovery
    EXPECT_TRUE(eng.plugins().get_plugin("calc").has_value());
    EXPECT_TRUE(eng.plugins().get_plugin("rime_tools").has_value());
    EXPECT_TRUE(eng.plugins().get_plugin("quick_templates").has_value());

    auto pomo = eng.plugins().get_plugin("pomodoro_note");
    EXPECT_TRUE(pomo.has_value());
    if (pomo.has_value()) {
        EXPECT_EQ(pomo->origin, std::string("user"));
        EXPECT_EQ(pomo->version, std::string("1.3.0"));
        EXPECT_EQ(pomo->settings_schema.size(), static_cast<size_t>(4));
        EXPECT_EQ(pomo->settings_values.value("prefixTag", ""), std::string("[POMO]"));
        EXPECT_EQ(pomo->settings_values.value("minutes", 0), 25);
        EXPECT_TRUE(pomo->settings_panel.is_object());
    }

    // Verify portable rule execution inside NeximeEngine pipeline (`/pomo 写文档` & `pomonow`)
    auto r1 = type_ascii(eng, "/pomo focus");
    EXPECT_TRUE(r1.visible);
    EXPECT_TRUE(has_cand_text(r1, "[POMO] (25m) focus"));
    auto c1 = send_key(eng, proto::SYM_RETURN, "Return");
    EXPECT_EQ(c1.commit, std::string("[POMO] (25m) focus"));

    // Update portable plugin settings (including min/max clamping 999 -> 120) & built-in calc precision
    EXPECT_TRUE(eng.plugins().update_plugin_settings(
        "pomodoro_note", json({{"prefixTag", "[FOCUS]"}, {"minutes", 999}})));
    EXPECT_TRUE(eng.plugins().update_plugin_settings(
        "calc", json({{"precision", 3}, {"showHexBin", false}})));

    auto r2 = type_ascii(eng, "pomonow");
    EXPECT_TRUE(has_cand_text(r2, "[FOCUS]-120m"));
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    // Verify calc precision=3 (`=1/3` -> `0.333`) & showHexBin=false (`=255` omits `0xFF`)
    auto rc = type_ascii(eng, "=1/3");
    EXPECT_TRUE(has_cand_text(rc, "0.333"));
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    auto r255 = type_ascii(eng, "=255");
    EXPECT_TRUE(has_cand_text(r255, "255"));
    EXPECT_TRUE(!has_cand_text(r255, "0xFF"));
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    // Disable calc -> idle `=` should pass through (`handled == false`)
    EXPECT_TRUE(eng.plugins().set_plugin_enabled("calc", false));
    auto eq_pass = send_key(eng, '=', "=");
    EXPECT_TRUE(!eq_pass.handled);

    // `/settings` triggers open_settings_callback; `/plugins` lists plugins
    int open_count = 0;
    eng.set_open_settings_callback([&]() { ++open_count; });
    auto rs = type_ascii(eng, "/settings");
    EXPECT_TRUE(rs.visible);
    send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_EQ(open_count, 1);

    auto rp = type_ascii(eng, "/plugins");
    EXPECT_TRUE(rp.visible);
    EXPECT_TRUE(rp.total_candidates >= 4);
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    eng.shutdown();

    // Reload fresh engine from disk -> verify `plugin_settings.json` persisted enabled & values!
    EXPECT_TRUE(std::filesystem::exists(data_dir / "plugin_settings.json", ec));
    NeximeEngine eng2;
    EXPECT_TRUE(eng2.init(data_dir, cfg_dir));
    EXPECT_TRUE(!eng2.plugins().is_enabled("calc"));
    EXPECT_EQ(eng2.plugins().get_int_setting("calc", "precision", 10), 3);
    EXPECT_EQ(eng2.plugins().get_int_setting("pomodoro_note", "minutes", 25), 120);
    EXPECT_EQ(eng2.plugins().get_string_setting("pomodoro_note", "prefixTag", ""), std::string("[FOCUS]"));
    eng2.shutdown();
}

void test_http_server_routes_and_loopback_wire(const std::filesystem::path &temp_root) {
    std::cout << "[TEST] SettingsHttpServer REST API contract, path sanitization & 127.0.0.1 wire socket\n";
    auto data_dir = temp_root / "data_http";
    auto cfg_dir = temp_root / "cfg_http";
    std::error_code ec;
    std::filesystem::create_directories(data_dir, ec);
    std::filesystem::create_directories(cfg_dir, ec);

    NeximeEngine eng;
    EXPECT_TRUE(eng.init(data_dir, cfg_dir));
    SettingsHttpServer srv(eng, data_dir, cfg_dir);

    // 1. GET /settings -> embedded HTML fallback, then custom ui/settings.html override
    auto html_fb = srv.handle_request({"GET", "/settings", ""});
    EXPECT_EQ(html_fb.status, 200);
    EXPECT_TRUE(html_fb.body.find("/api/plugins") != std::string::npos);

    std::filesystem::create_directories(data_dir / "ui", ec);
    {
        std::ofstream ofs(data_dir / "ui" / "settings.html", std::ios::binary);
        ofs << "<!doctype html><title>Custom Shared Settings</title>";
    }
    auto html_disk = srv.handle_request({"GET", "/settings?tab=plugins", ""});
    EXPECT_EQ(html_disk.status, 200);
    EXPECT_TRUE(html_disk.body.find("Custom Shared Settings") != std::string::npos);

    // 2. GET /api/settings & POST /api/settings -> updates engine & saves config.json
    auto get_s = json::parse(srv.handle_request({"GET", "/api/settings", ""}).body);
    EXPECT_EQ(get_s.value("platform", ""), std::string("windows"));
    EXPECT_EQ(get_s.value("schemaId", ""), std::string("microsoft"));
    EXPECT_TRUE(get_s["schemas"].is_array() && get_s["schemas"].size() >= 6);
    EXPECT_TRUE(get_s["cloudPinyin"]["enabled"].get<bool>());
    EXPECT_EQ(get_s["cloudPinyin"]["provider"].get<std::string>(), std::string("auto"));

    auto post_s = srv.handle_request({
        "POST",
        "/api/settings",
        json({
            {"schemaId", "xiaohe"},
            {"typoTolerant", false},
            {"pageSize", 8},
            {"layout", "vertical"},
            {"uiScale", 1.12},
            {"cloudPinyin", {{"enabled", false}, {"provider", "google"}}},
        }).dump(),
    });
    EXPECT_EQ(post_s.status, 200);
    auto saved_cfg = load_config(cfg_dir / "config.json");
    EXPECT_EQ(saved_cfg.schema_id, std::string("xiaohe"));
    EXPECT_TRUE(!saved_cfg.typo_tolerant);
    EXPECT_EQ(saved_cfg.page_size, 8);
    EXPECT_EQ(saved_cfg.layout, std::string("vertical"));
    EXPECT_TRUE(std::fabs(saved_cfg.ui_scale - 1.12) < 0.01);
    EXPECT_TRUE(!saved_cfg.cloud_pinyin.enabled);
    EXPECT_EQ(saved_cfg.cloud_pinyin.provider, std::string("google"));

    // 3. GET /api/plugins + toggle + settings + install (with path traversal defense) + remove
    auto get_p = json::parse(srv.handle_request({"GET", "/api/plugins", ""}).body);
    EXPECT_EQ(get_p.value("platform", ""), std::string("windows"));
    EXPECT_TRUE(get_p["plugins"].is_array() && get_p["plugins"].size() >= 3);

    // Reject path traversal & executable extensions
    auto bad_trav = srv.handle_request({
        "POST",
        "/api/plugins/install",
        json({{"fileName", "../escape.js"}, {"code", "definePlugin({id:'x',name:'x'})"}}).dump(),
    });
    EXPECT_EQ(bad_trav.status, 400);

    auto bad_ext = srv.handle_request({
        "POST",
        "/api/plugins/install",
        json({{"fileName", "evil.exe"}, {"code", "definePlugin({id:'x',name:'x'})"}}).dump(),
    });
    EXPECT_EQ(bad_ext.status, 400);

    // Valid portable plugin install -> saved into data_dir / "plugins"
    const char *hello_plugin = R"JS(
import { definePlugin } from "@nexime/sdk";
export default definePlugin({
  id: "hello_cross",
  name: "跨平台问候插件",
  version: "2.0.0",
  triggers: ["/hi"],
  settings: [{ key: "greeting", label: "问候语", type: "string", default: "你好世界" }],
  rules: [{ prefix: "/hi", template: "{{settings.greeting}}!" }]
});
)JS";
    auto ok_inst = srv.handle_request({
        "POST",
        "/api/plugins/install",
        json({{"fileName", "hello_cross.nexplugin.js"}, {"code", hello_plugin}}).dump(),
    });
    EXPECT_EQ(ok_inst.status, 200);
    EXPECT_TRUE(std::filesystem::exists(data_dir / "plugins" / "hello_cross.nexplugin.js", ec));

    // Update installed plugin setting & toggle
    auto upd_res = srv.handle_request({
        "POST",
        "/api/plugins/settings",
        json({{"id", "hello_cross"}, {"values", {{"greeting", "跨平台成功"}}}}).dump(),
    });
    EXPECT_EQ(upd_res.status, 200);
    auto r_hi = type_ascii(eng, "/hi");
    EXPECT_TRUE(has_cand_text(r_hi, "跨平台成功!"));
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    auto tog_res = srv.handle_request({
        "POST",
        "/api/plugins/toggle",
        json({{"id", "hello_cross"}, {"enabled", false}}).dump(),
    });
    EXPECT_EQ(tog_res.status, 200);
    EXPECT_TRUE(!eng.plugins().is_enabled("hello_cross"));

    // Builtin cannot be removed; user plugin removes file cleanly
    auto rm_builtin = srv.handle_request({"POST", "/api/plugins/remove", R"({"id":"calc"})"});
    EXPECT_EQ(rm_builtin.status, 400);

    auto rm_user = srv.handle_request({"POST", "/api/plugins/remove", R"({"id":"hello_cross"})"});
    EXPECT_EQ(rm_user.status, 200);
    EXPECT_TRUE(!std::filesystem::exists(data_dir / "plugins" / "hello_cross.nexplugin.js", ec));

    // 4. Live loopback socket smoke check on 127.0.0.1:<ephemeral>
    EXPECT_TRUE(srv.start(0));
    EXPECT_TRUE(srv.port() > 0);
    {
#ifdef _WIN32
        SOCKET s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        EXPECT_TRUE(s != INVALID_SOCKET);
#else
        int s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        EXPECT_TRUE(s >= 0);
#endif
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = htons(static_cast<uint16_t>(srv.port()));
        EXPECT_EQ(::connect(s, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr)), 0);
        const std::string req = "GET /api/settings HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
        (void)::send(s, req.data(), static_cast<int>(req.size()), 0);
        std::string wire;
        char buf[2048];
        for (;;) {
            auto n = ::recv(s, buf, sizeof(buf), 0);
            if (n <= 0) break;
            wire.append(buf, static_cast<size_t>(n));
        }
#ifdef _WIN32
        closesocket(s);
#else
        ::close(s);
#endif
        EXPECT_TRUE(wire.find("200 OK") != std::string::npos);
        EXPECT_TRUE(wire.find("\"xiaohe\"") != std::string::npos);
    }
    srv.stop();
    eng.shutdown();
}

} // namespace

void test_centralized_chinese_script_conversion(const std::filesystem::path &temp_root) {
    EXPECT_TRUE(to_simplified_chinese("我們先把API的並發問題修復一下，然後部署到docker。") ==
                "我们先把API的并发问题修复一下，然后部署到docker。");
    EXPECT_TRUE(to_simplified_chinese("乾隆皇帝覺得天氣很乾燥，頭髮很長") ==
                "乾隆皇帝觉得天气很干燥，头发很长");
    EXPECT_TRUE(to_traditional_chinese("头发很长，理发店促进经济发展，皇后站在后面喝干杯") ==
                "頭髮很長，理髮店促進經濟發展，皇后站在後面喝乾杯");

    proto::CandidateItem rare_single;
    rare_single.id = "sc_0";
    rare_single.text = "鬱";
    rare_single.source = "single_chars";
    normalize_candidate_script(rare_single, "simplified");
    EXPECT_TRUE(rare_single.text == "鬱");

    proto::CandidateItem ai_mixed;
    ai_mixed.id = "ai_0";
    ai_mixed.text = "開發環境";
    ai_mixed.source = "qwen_daemon";
    normalize_candidate_script(ai_mixed, "simplified");
    EXPECT_TRUE(ai_mixed.text == "开发环境");
    normalize_candidate_script(ai_mixed, "traditional");
    EXPECT_TRUE(ai_mixed.text == "開發環境");

    auto data_dir = temp_root / "data_script";
    auto cfg_dir = temp_root / "cfg_script";
    std::error_code ec;
    std::filesystem::create_directories(data_dir, ec);
    std::filesystem::create_directories(cfg_dir, ec);

    NeximeEngine eng;
    EXPECT_TRUE(eng.init(data_dir, cfg_dir));
    auto patched = eng.apply_settings_patch({{"outputScript", "traditional"}});
    EXPECT_TRUE(patched.output_script == "traditional");
    auto reloaded = load_config(cfg_dir / "config.json");
    EXPECT_TRUE(reloaded.output_script == "traditional");
    eng.shutdown();
}

int main() {
    auto temp_root = std::filesystem::temp_directory_path() /
                     ("nexime_win_plugins_" +
                      std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    std::error_code ec;
    std::filesystem::create_directories(temp_root, ec);

    test_portable_js_discovery_and_persistence(temp_root);
    test_http_server_routes_and_loopback_wire(temp_root);
    test_centralized_chinese_script_conversion(temp_root);

    std::filesystem::remove_all(temp_root, ec);

    if (g_failures == 0) {
        std::cout << "\n[PASS] All Windows portable plugin & shared settings server tests passed!\n";
        return 0;
    }
    std::cerr << "\n[FAIL] " << g_failures << " assertion(s) failed.\n";
    return 1;
}
