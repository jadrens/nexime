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
#include <sys/time.h>
#include <unistd.h>
#endif

#include "server/settings_http_server.hpp"
#include "server/embedded_settings_html.hpp"

#include <algorithm>
#include <cctype>
#include <cstring>
#include <fstream>
#include <sstream>
#include <system_error>
#include <vector>

#include <nlohmann/json.hpp>

#include "common/utf8_win.hpp"
#include "engine/schemas.hpp"

namespace nexime::server {

namespace {

using nlohmann::json;

constexpr size_t kMaxHeaderBytes = 16 * 1024;
constexpr size_t kMaxBodyBytes = 2 * 1024 * 1024;

#ifdef _WIN32
using SockType = SOCKET;
void close_sock(SockType s) {
    if (s != INVALID_SOCKET) {
        shutdown(s, SD_BOTH);
        closesocket(s);
    }
}
void set_sock_timeout_ms(SockType s, int ms) {
    DWORD tv = static_cast<DWORD>(ms);
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&tv), sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&tv), sizeof(tv));
}
#else
using SockType = int;
constexpr int INVALID_SOCKET = -1;
void close_sock(SockType s) {
    if (s >= 0) {
        ::shutdown(s, SHUT_RDWR);
        ::close(s);
    }
}
void set_sock_timeout_ms(SockType s, int ms) {
    struct timeval tv{};
    tv.tv_sec = ms / 1000;
    tv.tv_usec = (ms % 1000) * 1000;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}
#endif

std::string to_lower_str(std::string_view sv) {
    std::string out;
    out.reserve(sv.size());
    for (unsigned char c : sv) {
        out.push_back(c >= 'A' && c <= 'Z' ? static_cast<char>(c + 32) : static_cast<char>(c));
    }
    return out;
}

std::string status_reason(int status) {
    switch (status) {
        case 200: return "OK";
        case 204: return "No Content";
        case 400: return "Bad Request";
        case 404: return "Not Found";
        case 405: return "Method Not Allowed";
        case 413: return "Payload Too Large";
        default: return "Internal Server Error";
    }
}

std::string guess_mime_type(const std::filesystem::path &p) {
    std::string ext = to_lower_str(util::path_to_utf8(p.extension()));
    if (ext == ".html" || ext == ".htm") return "text/html; charset=utf-8";
    if (ext == ".js" || ext == ".mjs") return "application/javascript; charset=utf-8";
    if (ext == ".css") return "text/css; charset=utf-8";
    if (ext == ".json") return "application/json; charset=utf-8";
    if (ext == ".svg") return "image/svg+xml";
    if (ext == ".png") return "image/png";
    if (ext == ".ico") return "image/x-icon";
    if (ext == ".woff2") return "font/woff2";
    return "application/octet-stream";
}

bool read_file_bytes(const std::filesystem::path &p, std::string &out) {
    std::error_code ec;
    if (p.empty() || !std::filesystem::exists(p, ec) || !std::filesystem::is_regular_file(p, ec)) {
        return false;
    }
    std::ifstream ifs(p, std::ios::binary);
    if (!ifs.is_open()) return false;
    std::ostringstream ss;
    ss << ifs.rdbuf();
    out = ss.str();
    return true;
}

bool send_all_bytes(SockType sock, const std::string &buf) {
    size_t sent_total = 0;
    while (sent_total < buf.size()) {
        int chunk = static_cast<int>(std::min<size_t>(buf.size() - sent_total, 65536));
#ifdef _WIN32
        int n = ::send(sock, buf.data() + sent_total, chunk, 0);
#else
        ssize_t n = ::send(sock, buf.data() + sent_total, static_cast<size_t>(chunk), MSG_NOSIGNAL);
#endif
        if (n <= 0) return false;
        sent_total += static_cast<size_t>(n);
    }
    return true;
}

HttpResponse json_reply(int status, const json &payload) {
    HttpResponse r;
    r.status = status;
    r.content_type = "application/json; charset=utf-8";
    r.body = payload.dump();
    return r;
}

} // namespace

SettingsHttpServer::SettingsHttpServer(
    engine::NeximeEngine &engine,
    std::filesystem::path data_dir,
    std::filesystem::path config_dir)
    : engine_(engine),
      data_dir_(data_dir.empty() ? util::get_local_data_dir() : std::move(data_dir)),
      config_dir_(config_dir.empty() ? util::get_config_dir() : std::move(config_dir)) {
#ifdef _WIN32
    exe_dir_ = util::get_exe_dir();
#endif
}

SettingsHttpServer::~SettingsHttpServer() {
    stop();
}

bool SettingsHttpServer::start(uint16_t preferred_port) {
    if (running_.load()) return true;

#ifdef _WIN32
    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        return false;
    }
    wsa_started_ = true;
#endif

    auto try_bind_loopback = [](uint16_t candidate_port, SockType &out_sock, int &out_port) -> bool {
        SockType s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (s == INVALID_SOCKET) return false;

#ifdef _WIN32
        BOOL excl = TRUE;
        setsockopt(s, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, reinterpret_cast<const char *>(&excl), sizeof(excl));
#else
        if (candidate_port > 0) {
            int yes = 1;
            setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
        }
#endif

        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK); // Strictly 127.0.0.1!
        addr.sin_port = htons(candidate_port);

        if (::bind(s, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr)) != 0 ||
            ::listen(s, 16) != 0) {
            close_sock(s);
            return false;
        }

        sockaddr_in bound{};
#ifdef _WIN32
        int len = sizeof(bound);
#else
        socklen_t len = sizeof(bound);
#endif
        if (::getsockname(s, reinterpret_cast<sockaddr *>(&bound), &len) != 0) {
            close_sock(s);
            return false;
        }
        out_sock = s;
        out_port = static_cast<int>(ntohs(bound.sin_port));
        return out_port > 0;
    };

    SockType sock = INVALID_SOCKET;
    int bound_port = 0;
    bool ok = false;
    if (preferred_port > 0) {
        ok = try_bind_loopback(preferred_port, sock, bound_port);
    }
    if (!ok) {
        ok = try_bind_loopback(0, sock, bound_port);
    }
    if (!ok && preferred_port == 0) {
        ok = try_bind_loopback(18991, sock, bound_port);
    }
    if (!ok) {
#ifdef _WIN32
        if (wsa_started_) {
            WSACleanup();
            wsa_started_ = false;
        }
#endif
        return false;
    }

    listen_sock_ = static_cast<uintptr_t>(sock);
    port_.store(bound_port);
    running_.store(true);
    accept_thread_ = std::thread(&SettingsHttpServer::accept_loop, this);
    return true;
}

void SettingsHttpServer::stop() {
    bool expected = true;
    if (!running_.compare_exchange_strong(expected, false)) {
        return;
    }

    const int cur_port = port_.load();
    const uintptr_t raw = listen_sock_;
    listen_sock_ = kInvalidSock;

    // Wake up blocking accept() via quick loopback connect + close
    if (cur_port > 0) {
        SockType wake = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (wake != INVALID_SOCKET) {
            sockaddr_in addr{};
            addr.sin_family = AF_INET;
            addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            addr.sin_port = htons(static_cast<uint16_t>(cur_port));
            set_sock_timeout_ms(wake, 100);
            (void)::connect(wake, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr));
            close_sock(wake);
        }
    }
    if (raw != kInvalidSock) {
        close_sock(static_cast<SockType>(raw));
    }

    if (accept_thread_.joinable()) {
        accept_thread_.join();
    }
    port_.store(0);

#ifdef _WIN32
    if (wsa_started_) {
        WSACleanup();
        wsa_started_ = false;
    }
#endif
}

void SettingsHttpServer::accept_loop() {
    while (running_.load()) {
        const uintptr_t raw = listen_sock_;
        if (raw == kInvalidSock) break;
        SockType ls = static_cast<SockType>(raw);

        sockaddr_in peer{};
#ifdef _WIN32
        int plen = sizeof(peer);
#else
        socklen_t plen = sizeof(peer);
#endif
        SockType client = ::accept(ls, reinterpret_cast<sockaddr *>(&peer), &plen);
        if (client == INVALID_SOCKET) {
            if (!running_.load()) break;
            continue;
        }
        if (!running_.load()) {
            close_sock(client);
            break;
        }
        handle_client(static_cast<uintptr_t>(client));
    }
}

void SettingsHttpServer::handle_client(uintptr_t client_raw) {
    SockType client = static_cast<SockType>(client_raw);
    set_sock_timeout_ms(client, 3000);

    std::string buf;
    buf.reserve(4096);
    size_t header_end = std::string::npos;

    while (buf.size() < kMaxHeaderBytes) {
        char tmp[4096];
#ifdef _WIN32
        int n = ::recv(client, tmp, sizeof(tmp), 0);
#else
        ssize_t n = ::recv(client, tmp, sizeof(tmp), 0);
#endif
        if (n <= 0) break;
        buf.append(tmp, static_cast<size_t>(n));
        header_end = buf.find("\r\n\r\n");
        if (header_end != std::string::npos) break;
    }

    if (header_end == std::string::npos) {
        close_sock(client);
        return;
    }

    std::string header_block = buf.substr(0, header_end);
    std::istringstream hss(header_block);
    std::string req_line;
    if (!std::getline(hss, req_line)) {
        close_sock(client);
        return;
    }
    if (!req_line.empty() && req_line.back() == '\r') req_line.pop_back();

    std::istringstream rl(req_line);
    HttpRequest req;
    std::string http_ver;
    rl >> req.method >> req.path >> http_ver;
    if (req.method.empty() || req.path.empty()) {
        close_sock(client);
        return;
    }

    size_t content_len = 0;
    bool bad_len = false;
    std::string hline;
    while (std::getline(hss, hline)) {
        if (!hline.empty() && hline.back() == '\r') hline.pop_back();
        auto colon = hline.find(':');
        if (colon == std::string::npos) continue;
        std::string key = to_lower_str(hline.substr(0, colon));
        if (key == "content-length") {
            std::string val = hline.substr(colon + 1);
            try {
                unsigned long long parsed = std::stoull(val);
                if (parsed > kMaxBodyBytes) {
                    bad_len = true;
                } else {
                    content_len = static_cast<size_t>(parsed);
                }
            } catch (...) {
                bad_len = true;
            }
        }
    }

    HttpResponse resp;
    if (bad_len) {
        resp = json_reply(413, {{"ok", false}, {"error", "Payload too large"}});
    } else {
        req.body = buf.substr(header_end + 4);
        while (req.body.size() < content_len) {
            char tmp[4096];
            size_t want = std::min<size_t>(sizeof(tmp), content_len - req.body.size());
#ifdef _WIN32
            int n = ::recv(client, tmp, static_cast<int>(want), 0);
#else
            ssize_t n = ::recv(client, tmp, want, 0);
#endif
            if (n <= 0) break;
            req.body.append(tmp, static_cast<size_t>(n));
        }
        if (req.body.size() > content_len) {
            req.body.resize(content_len);
        }
        resp = handle_request(req);
    }

    std::ostringstream out;
    out << "HTTP/1.1 " << resp.status << " " << status_reason(resp.status) << "\r\n"
        << "Content-Type: " << resp.content_type << "\r\n"
        << "Content-Length: " << resp.body.size() << "\r\n"
        << "Access-Control-Allow-Origin: *\r\n"
        << "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
        << "Access-Control-Allow-Headers: Content-Type\r\n"
        << "Cache-Control: no-store, no-cache, must-revalidate\r\n"
        << "Connection: close\r\n\r\n";
    std::string wire = out.str() + resp.body;
    send_all_bytes(client, wire);
    close_sock(client);
}

std::string SettingsHttpServer::load_settings_html() const {
    const std::vector<std::filesystem::path> candidates = {
        data_dir_ / "ui" / "settings.html",
        config_dir_ / "ui" / "settings.html",
        exe_dir_ / "ui" / "settings.html",
    };
    std::string html;
    for (const auto &p : candidates) {
        if (!p.empty() && read_file_bytes(p, html) && !html.empty()) {
            return html;
        }
    }
    return std::string(kEmbeddedSettingsHtml);
}

bool SettingsHttpServer::try_load_static_ui_asset(
    const std::string &rel_path,
    std::string &out_body,
    std::string &out_mime) const {
    if (rel_path.empty() || rel_path.find("..") != std::string::npos ||
        rel_path.find('\\') != std::string::npos || rel_path.find(':') != std::string::npos ||
        rel_path.find('\0') != std::string::npos) {
        return false;
    }
    std::string stripped = rel_path;
    while (!stripped.empty() && stripped.front() == '/') stripped.erase(stripped.begin());
    if (stripped.rfind("ui/", 0) == 0) stripped.erase(0, 3);
    if (stripped.empty()) return false;

    const std::vector<std::filesystem::path> ui_roots = {
        data_dir_ / "ui",
        config_dir_ / "ui",
        exe_dir_ / "ui",
    };
    for (const auto &root : ui_roots) {
        if (root.empty()) continue;
        auto norm_root = root.lexically_normal();
        auto candidate = (norm_root / util::path_from_utf8(stripped)).lexically_normal();
        auto root_str = util::path_to_utf8(norm_root);
        auto cand_str = util::path_to_utf8(candidate);
        if (cand_str.size() <= root_str.size() || cand_str.compare(0, root_str.size(), root_str) != 0) {
            continue;
        }
        if (read_file_bytes(candidate, out_body)) {
            out_mime = guess_mime_type(candidate);
            return true;
        }
    }
    return false;
}

json SettingsHttpServer::build_settings_json() const {
    const auto cfg = engine_.config();
    const auto st = engine_.status();

    json schemas_arr = json::array();
    for (const auto &sc : engine::all_schemas()) {
        schemas_arr.push_back({
            {"id", sc.id},
            {"name", sc.name},
            {"shortName", sc.short_name},
            {"isShuangpin", sc.is_shuangpin},
            {"usesSemicolon", sc.uses_semicolon},
        });
    }

    return {
        {"ok", true},
        {"platform", "windows"},
        {"schemaId", cfg.schema_id},
        {"schemas", std::move(schemas_arr)},
        {"typoTolerant", cfg.typo_tolerant},
        {"outputScript", cfg.output_script},
        {"pageSize", cfg.page_size},
        {"cloudPinyin", {{"enabled", cfg.cloud_pinyin.enabled}, {"provider", cfg.cloud_pinyin.provider}}},
        {"layout", cfg.layout},
        {"uiScale", cfg.ui_scale},
        {"theme", cfg.theme},
        {"aiEnabled", cfg.ai_enabled},
        {"aiAvailable", st.ai_available},
        {"llmSuggest", {
            {"enabled", cfg.llm_suggest.enabled},
            {"baseUrl", cfg.llm_suggest.base_url},
            {"apiKey", cfg.llm_suggest.api_key},
            {"model", cfg.llm_suggest.model},
            {"timeoutMs", cfg.llm_suggest.timeout_ms},
        }},
    };
}

HttpResponse SettingsHttpServer::handle_request(const HttpRequest &req) {
    if (req.method == "OPTIONS") {
        return {204, "text/plain; charset=utf-8", ""};
    }

    std::string pathname = req.path;
    if (auto q = pathname.find('?'); q != std::string::npos) {
        pathname.resize(q);
    }
    if (pathname.empty()) pathname = "/";

    // 1. Shared Settings & Plugin Center HTML Shell
    if (req.method == "GET" &&
        (pathname == "/" || pathname == "/settings" || pathname == "/settings.html")) {
        return {200, "text/html; charset=utf-8", load_settings_html()};
    }

    // 2. Settings REST API
    if (pathname == "/api/settings") {
        if (req.method == "GET") {
            return json_reply(200, build_settings_json());
        }
        if (req.method == "POST") {
            json body = json::parse(req.body, nullptr, false);
            if (body.is_discarded() || !body.is_object()) {
                return json_reply(400, {{"ok", false}, {"error", "Expected JSON object body"}});
            }
            engine_.apply_settings_patch(body);
            return json_reply(200, build_settings_json());
        }
        return json_reply(405, {{"ok", false}, {"error", "Method not allowed"}});
    }

    // 3. Plugins REST API
    if (pathname == "/api/plugins" && req.method == "GET") {
        return json_reply(200, engine_.plugins().to_plugins_response_json("windows"));
    }

    if (pathname == "/api/plugins/toggle" && req.method == "POST") {
        json body = json::parse(req.body, nullptr, false);
        if (body.is_discarded() || !body.is_object()) {
            return json_reply(400, {{"ok", false}, {"error", "Expected JSON object body"}});
        }
        std::string id = body.value("id", body.value("pluginId", std::string()));
        if (id.empty()) {
            return json_reply(400, {{"ok", false}, {"error", "Missing plugin 'id'"}});
        }
        auto existing = engine_.plugins().get_plugin(id);
        if (!existing.has_value()) {
            return json_reply(404, {{"ok", false}, {"error", "Plugin not found: " + id}});
        }
        bool next_enabled = body.contains("enabled") && body["enabled"].is_boolean()
                                ? body["enabled"].get<bool>()
                                : !existing->enabled;
        engine_.plugins().set_plugin_enabled(id, next_enabled);
        json resp = engine_.plugins().to_plugins_response_json("windows");
        resp["id"] = id;
        resp["enabled"] = next_enabled;
        return json_reply(200, resp);
    }

    if (pathname == "/api/plugins/settings" && req.method == "POST") {
        json body = json::parse(req.body, nullptr, false);
        if (body.is_discarded() || !body.is_object()) {
            return json_reply(400, {{"ok", false}, {"error", "Expected JSON object body"}});
        }
        std::string id = body.value("id", body.value("pluginId", std::string()));
        const json *vals = nullptr;
        if (body.contains("values") && body["values"].is_object()) vals = &body["values"];
        else if (body.contains("settings") && body["settings"].is_object()) vals = &body["settings"];
        if (id.empty() || !vals) {
            return json_reply(400, {{"ok", false}, {"error", "Expected { id, values }"}});
        }
        std::string err;
        if (!engine_.plugins().update_plugin_settings(id, *vals, &err)) {
            int code = (err.rfind("Unknown plugin", 0) == 0) ? 404 : 400;
            return json_reply(code, {{"ok", false}, {"error", err}});
        }
        auto updated = engine_.plugins().get_plugin(id);
        json resp = engine_.plugins().to_plugins_response_json("windows");
        resp["id"] = id;
        if (updated.has_value()) {
            resp["settingsValues"] = updated->settings_values;
            resp["plugin"] = engine::PluginManager::serialize_plugin_info(*updated);
        }
        return json_reply(200, resp);
    }

    if (pathname == "/api/plugins/install" && req.method == "POST") {
        json body = json::parse(req.body, nullptr, false);
        if (body.is_discarded() || !body.is_object()) {
            return json_reply(400, {{"ok", false}, {"error", "Expected JSON object body"}});
        }
        std::string fname = body.value("fileName", body.value("filename", std::string()));
        std::string code = body.value("code", body.value("source", std::string()));
        engine::PluginDiagnosticInfo installed;
        std::string err;
        if (!engine_.plugins().install_plugin(fname, code, &installed, &err)) {
            return json_reply(400, {{"ok", false}, {"error", err}});
        }
        json resp = engine_.plugins().to_plugins_response_json("windows");
        resp["plugin"] = engine::PluginManager::serialize_plugin_info(installed);
        return json_reply(200, resp);
    }

    if (pathname == "/api/plugins/remove" && req.method == "POST") {
        json body = json::parse(req.body, nullptr, false);
        if (body.is_discarded() || !body.is_object()) {
            return json_reply(400, {{"ok", false}, {"error", "Expected JSON object body"}});
        }
        std::string id = body.value("id", body.value("pluginId", std::string()));
        if (id.empty()) {
            return json_reply(400, {{"ok", false}, {"error", "Missing plugin 'id'"}});
        }
        std::string err;
        if (!engine_.plugins().remove_plugin(id, &err)) {
            int code = (err.rfind("Plugin not found", 0) == 0) ? 404 : 400;
            return json_reply(code, {{"ok", false}, {"error", err}});
        }
        json resp = engine_.plugins().to_plugins_response_json("windows");
        resp["id"] = id;
        return json_reply(200, resp);
    }

    // 4. Companion static UI assets (e.g., settings.js, settings.css under ui/)
    if (req.method == "GET") {
        std::string asset_body, asset_mime;
        if (try_load_static_ui_asset(pathname, asset_body, asset_mime)) {
            return {200, asset_mime, std::move(asset_body)};
        }
    }

    return json_reply(404, {{"ok", false}, {"error", "Not found: " + pathname}});
}

} // namespace nexime::server
