#include "tsf/ipc_client.hpp"

#include <shlobj.h>

#include <algorithm>
#include <filesystem>
#include <utility>

#include <nlohmann/json.hpp>

#include "common/utf8_win.hpp"

namespace nexime::tsf {

using json = nlohmann::json;

namespace {

constexpr DWORD kCmdWriteTimeoutMs = 40;
constexpr DWORD kCmdReadTimeoutMs  = 80;
constexpr DWORD kPipeBusyWaitMs    = 25;
constexpr uint64_t kLaunchThrottleMs = 4000;
constexpr size_t kMaxLineBytes     = 512 * 1024;

// TokenIsAppContainer == 29 (defined in Windows 8+ SDK; define fallback for older MinGW headers)
constexpr TOKEN_INFORMATION_CLASS kTokenIsAppContainer = static_cast<TOKEN_INFORMATION_CLASS>(29);

void parse_reply_object(const json &j, proto::KeyReply &out) {
    out.ic = j.value("ic", std::string());
    out.seq = j.value("seq", static_cast<uint64_t>(0));
    out.handled = j.value("handled", false);
    out.commit = j.value("commit", std::string());
    out.preedit = j.value("preedit", std::string());
    out.aux_up = j.contains("auxUp") ? j.value("auxUp", std::string())
                                     : j.value("aux_up", std::string());
    if (j.contains("subMode")) {
        out.sub_mode = j.value("subMode", std::string("\u4E2D"));
    } else if (j.contains("sub_mode")) {
        out.sub_mode = j.value("sub_mode", std::string("\u4E2D"));
    }
    out.visible = j.value("visible", false);
    out.ai_refined = j.contains("aiRefined") ? j.value("aiRefined", false)
                                             : j.value("ai_refined", false);
    out.ai_latency_ms = j.contains("aiLatencyMs") ? j.value("aiLatencyMs", 0.0)
                                                  : j.value("ai_latency_ms", 0.0);
    out.page = j.value("page", 0);
    out.total_pages = j.contains("totalPages") ? j.value("totalPages", 0)
                                               : j.value("total_pages", 0);
    out.page_size = j.contains("pageSize") ? j.value("pageSize", 6)
                                           : j.value("page_size", 6);
    out.cursor_in_page = j.contains("cursorInPage") ? j.value("cursorInPage", 0)
                                                    : j.value("cursor_in_page", 0);
    out.total_candidates = j.contains("totalCandidates") ? j.value("totalCandidates", 0)
                                                         : j.value("total_candidates", 0);
    auto read_candidates = [&](const char *key, std::vector<proto::CandidateItem> &items) {
        items.clear();
        const auto found = j.find(key);
        if (found == j.end() || !found->is_array()) return;
        for (const auto &c : *found) {
            if (!c.is_object()) continue;
            proto::CandidateItem item;
            item.id = c.value("id", std::string());
            item.text = c.value("text", std::string());
            item.comment = c.value("comment", std::string());
            item.badge = c.value("badge", std::string());
            item.source = c.value("source", std::string());
            item.score = c.value("score", 0.0);
            item.consumed_syllables = c.contains("consumedSyllables")
                ? c.value("consumedSyllables", 0)
                : c.value("consumed_syllables", 0);
            item.action = c.value("action", std::string());
            items.push_back(std::move(item));
        }
    };
    read_candidates("candidates", out.page_candidates);
    read_candidates("asyncCandidates", out.async_candidates);
    out.async_cursor = j.value("asyncCursor", -1);
}

} // namespace

IpcClient::IpcClient() {
    session_id_ = util::current_session_id();
    cmd_pipe_name_ = proto::cmd_pipe_name(session_id_);
    evt_pipe_name_ = proto::evt_pipe_name(session_id_);
    cmd_io_event_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    evt_stop_event_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
}

IpcClient::~IpcClient() {
    stop_event_listener();
    disconnect_cmd();
    if (cmd_io_event_) {
        CloseHandle(cmd_io_event_);
        cmd_io_event_ = nullptr;
    }
    if (evt_stop_event_) {
        CloseHandle(evt_stop_event_);
        evt_stop_event_ = nullptr;
    }
}

void IpcClient::disconnect_cmd() {
    std::lock_guard<std::mutex> lock(cmd_mu_);
    close_cmd_locked();
}

void IpcClient::close_cmd_locked() {
    if (cmd_pipe_ != INVALID_HANDLE_VALUE) {
        CancelIoEx(cmd_pipe_, nullptr);
        CloseHandle(cmd_pipe_);
        cmd_pipe_ = INVALID_HANDLE_VALUE;
    }
    cmd_read_buf_.clear();
}

bool IpcClient::ensure_cmd_connected_locked() {
    if (cmd_pipe_ != INVALID_HANDLE_VALUE) {
        return true;
    }

    for (int attempt = 0; attempt < 2; ++attempt) {
        HANDLE h = CreateFileW(
            cmd_pipe_name_.c_str(),
            GENERIC_READ | GENERIC_WRITE,
            0,
            nullptr,
            OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED,
            nullptr);
        if (h != INVALID_HANDLE_VALUE) {
            cmd_pipe_ = h;
            cmd_read_buf_.clear();
            return true;
        }

        const DWORD err = GetLastError();
        if (err == ERROR_PIPE_BUSY && attempt == 0) {
            if (!WaitNamedPipeW(cmd_pipe_name_.c_str(), kPipeBusyWaitMs)) {
                return false;
            }
            continue;
        }
        if (err == ERROR_FILE_NOT_FOUND) {
            try_launch_server();
        }
        return false;
    }
    return false;
}

bool IpcClient::write_overlapped(HANDLE pipe, HANDLE io_evt, const std::string &data, DWORD timeout_ms) {
    if (pipe == INVALID_HANDLE_VALUE || !io_evt) return false;

    const char *ptr = data.data();
    size_t remaining = data.size();
    const uint64_t deadline = GetTickCount64() + timeout_ms;

    while (remaining > 0) {
        ResetEvent(io_evt);
        OVERLAPPED ov{};
        ov.hEvent = io_evt;

        DWORD to_write = static_cast<DWORD>(std::min<size_t>(remaining, 65536));
        DWORD written = 0;
        BOOL ok = WriteFile(pipe, ptr, to_write, &written, &ov);
        if (!ok) {
            DWORD err = GetLastError();
            if (err != ERROR_IO_PENDING) {
                return false;
            }
            uint64_t now = GetTickCount64();
            DWORD wait_ms = (now < deadline) ? static_cast<DWORD>(deadline - now) : 0;
            DWORD wr = WaitForSingleObject(io_evt, wait_ms);
            if (wr != WAIT_OBJECT_0) {
                CancelIoEx(pipe, &ov);
                GetOverlappedResult(pipe, &ov, &written, TRUE);
                return false;
            }
            if (!GetOverlappedResult(pipe, &ov, &written, FALSE)) {
                return false;
            }
        }
        if (written == 0) {
            return false;
        }
        ptr += written;
        remaining -= written;
    }
    return true;
}

bool IpcClient::read_line_overlapped(
    HANDLE pipe,
    HANDLE io_evt,
    HANDLE stop_evt,
    std::string &buffer,
    std::string &out_line,
    DWORD timeout_ms) {
    if (pipe == INVALID_HANDLE_VALUE || !io_evt) return false;

    const bool has_timeout = (timeout_ms != INFINITE);
    const uint64_t deadline = has_timeout ? (GetTickCount64() + timeout_ms) : 0;

    for (;;) {
        size_t nl = buffer.find('\n');
        if (nl != std::string::npos) {
            out_line = buffer.substr(0, nl);
            buffer.erase(0, nl + 1);
            if (!out_line.empty() && out_line.back() == '\r') {
                out_line.pop_back();
            }
            return true;
        }

        if (buffer.size() > kMaxLineBytes) {
            buffer.clear();
            return false;
        }

        ResetEvent(io_evt);
        OVERLAPPED ov{};
        ov.hEvent = io_evt;

        char chunk[4096];
        DWORD bytes_read = 0;
        BOOL ok = ReadFile(pipe, chunk, sizeof(chunk), &bytes_read, &ov);
        if (!ok) {
            DWORD err = GetLastError();
            if (err != ERROR_IO_PENDING) {
                return false;
            }

            DWORD wait_ms = INFINITE;
            if (has_timeout) {
                uint64_t now = GetTickCount64();
                wait_ms = (now < deadline) ? static_cast<DWORD>(deadline - now) : 0;
            }

            DWORD wr = WAIT_FAILED;
            if (stop_evt) {
                HANDLE handles[2] = {stop_evt, io_evt};
                wr = WaitForMultipleObjects(2, handles, FALSE, wait_ms);
                if (wr != WAIT_OBJECT_0 + 1) {
                    CancelIoEx(pipe, &ov);
                    GetOverlappedResult(pipe, &ov, &bytes_read, TRUE);
                    return false;
                }
            } else {
                wr = WaitForSingleObject(io_evt, wait_ms);
                if (wr != WAIT_OBJECT_0) {
                    CancelIoEx(pipe, &ov);
                    GetOverlappedResult(pipe, &ov, &bytes_read, TRUE);
                    return false;
                }
            }

            if (!GetOverlappedResult(pipe, &ov, &bytes_read, FALSE)) {
                return false;
            }
        }

        if (bytes_read == 0) {
            return false;
        }
        buffer.append(chunk, bytes_read);
    }
}

bool IpcClient::send_cmd_json_locked(const std::string &request_line, std::string &out_reply_line) {
    std::string payload = request_line;
    if (payload.empty() || payload.back() != '\n') {
        payload.push_back('\n');
    }

    // Try once on existing pipe; if broken pipe (server restarted), reconnect once and retry.
    for (int attempt = 0; attempt < 2; ++attempt) {
        const bool was_connected = (cmd_pipe_ != INVALID_HANDLE_VALUE);
        if (!ensure_cmd_connected_locked()) {
            return false;
        }
        if (write_overlapped(cmd_pipe_, cmd_io_event_, payload, kCmdWriteTimeoutMs) &&
            read_line_overlapped(cmd_pipe_, cmd_io_event_, nullptr, cmd_read_buf_, out_reply_line, kCmdReadTimeoutMs)) {
            return true;
        }
        close_cmd_locked();
        if (!was_connected) {
            // Fresh connection just failed; do not stall host app with a second retry.
            return false;
        }
    }
    return false;
}

bool IpcClient::parse_key_reply_json(const std::string &line, proto::KeyReply &out_reply) {
    auto j = json::parse(line, nullptr, false);
    if (j.is_discarded() || !j.is_object()) {
        return false;
    }
    parse_reply_object(j, out_reply);
    return true;
}

bool IpcClient::send_key_event(const proto::KeyEventRequest &req, proto::KeyReply &out_reply) {
    json j = {
        {"type", "key_event"},
        {"ic", req.ic},
        {"program", req.program},
        {"seq", req.seq},
        {"sym", req.sym},
        {"key", req.key},
        {"states", req.states},
        {"isRelease", req.is_release},
        {"password", req.password},
        {"privateMode", req.private_mode},
        {"ctx", req.ctx},
    };
    if (req.cursor.valid) {
        j["cursor"] = {
            {"x", req.cursor.x},
            {"y", req.cursor.y},
            {"w", req.cursor.w},
            {"h", req.cursor.h},
            {"scale", req.cursor.scale},
            {"valid", true},
        };
    }

    std::string reply_line;
    {
        std::lock_guard<std::mutex> lock(cmd_mu_);
        if (!send_cmd_json_locked(j.dump(), reply_line)) {
            return false;
        }
    }
    return parse_key_reply_json(reply_line, out_reply);
}

bool IpcClient::send_reset(const std::string &ic, const std::string &reason, std::string *out_commit) {
    json j = {
        {"type", "reset"},
        {"ic", ic},
        {"reason", reason},
    };

    std::string reply_line;
    {
        std::lock_guard<std::mutex> lock(cmd_mu_);
        if (!send_cmd_json_locked(j.dump(), reply_line)) {
            return false;
        }
    }

    if (out_commit) {
        out_commit->clear();
        auto r = json::parse(reply_line, nullptr, false);
        if (!r.is_discarded() && r.is_object()) {
            *out_commit = r.value("commit", std::string());
        }
    }
    return true;
}

bool IpcClient::send_toggle_mode(std::string *out_sub_mode) {
    json j = {
        {"type", "toggle_mode"},
    };

    std::string reply_line;
    {
        std::lock_guard<std::mutex> lock(cmd_mu_);
        if (!send_cmd_json_locked(j.dump(), reply_line)) {
            return false;
        }
    }

    if (out_sub_mode) {
        auto r = json::parse(reply_line, nullptr, false);
        if (!r.is_discarded() && r.is_object()) {
            if (r.contains("subMode")) {
                *out_sub_mode = r.value("subMode", std::string("\u4E2D"));
            } else if (r.contains("sub_mode")) {
                *out_sub_mode = r.value("sub_mode", std::string("\u4E2D"));
            }
        }
    }
    return true;
}

bool IpcClient::send_set_schema(const std::string &schema_id) {
    json j = {
        {"type", "set_schema"},
        {"schemaId", schema_id},
    };

    std::string reply_line;
    std::lock_guard<std::mutex> lock(cmd_mu_);
    return send_cmd_json_locked(j.dump(), reply_line);
}

void IpcClient::start_event_listener(HWND msg_hwnd, std::string ic) {
    stop_event_listener();

    {
        std::lock_guard<std::mutex> lock(evt_mu_);
        msg_hwnd_ = msg_hwnd;
        ic_filter_ = std::move(ic);
        evt_stop_.store(false);
        if (evt_stop_event_) {
            ResetEvent(evt_stop_event_);
        }
    }

    evt_thread_ = std::thread(&IpcClient::event_loop, this);
}

void IpcClient::stop_event_listener() {
    evt_stop_.store(true);
    if (evt_stop_event_) {
        SetEvent(evt_stop_event_);
    }

    {
        std::lock_guard<std::mutex> lock(evt_mu_);
        if (evt_pipe_ != INVALID_HANDLE_VALUE) {
            CancelIoEx(evt_pipe_, nullptr);
            CloseHandle(evt_pipe_);
            evt_pipe_ = INVALID_HANDLE_VALUE;
        }
    }

    if (evt_thread_.joinable()) {
        evt_thread_.join();
    }
}

void IpcClient::event_loop() {
    HANDLE io_evt = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!io_evt) {
        return;
    }

    DWORD backoff_ms = 500;
    while (!evt_stop_.load()) {
        HANDLE pipe = CreateFileW(
            evt_pipe_name_.c_str(),
            GENERIC_READ | GENERIC_WRITE,
            0,
            nullptr,
            OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED,
            nullptr);

        if (pipe == INVALID_HANDLE_VALUE) {
            DWORD wait_res = WaitForSingleObject(evt_stop_event_, backoff_ms);
            if (wait_res == WAIT_OBJECT_0 || evt_stop_.load()) {
                break;
            }
            backoff_ms = std::min<DWORD>(backoff_ms * 2, 2000);
            continue;
        }

        {
            std::lock_guard<std::mutex> lock(evt_mu_);
            if (evt_stop_.load()) {
                CloseHandle(pipe);
                break;
            }
            evt_pipe_ = pipe;
        }

        backoff_ms = 500;

        const std::string sub_req = "{\"type\":\"subscribe_events\"}\n";
        bool subscribed = write_overlapped(pipe, io_evt, sub_req, 500);

        std::string read_buf;
        std::string line;
        while (subscribed && !evt_stop_.load()) {
            if (!read_line_overlapped(pipe, io_evt, evt_stop_event_, read_buf, line, INFINITE)) {
                break;
            }
            if (line.empty()) continue;

            auto j = json::parse(line, nullptr, false);
            if (j.is_discarded() || !j.is_object()) continue;

            const std::string type = j.value("type", std::string());
            if (type == "subscribed") {
                continue;
            }

            const std::string ev_ic = j.value("ic", std::string());
            HWND target_hwnd = nullptr;
            std::string my_ic;
            {
                std::lock_guard<std::mutex> lock(evt_mu_);
                target_hwnd = msg_hwnd_;
                my_ic = ic_filter_;
            }
            if (!target_hwnd || !IsWindow(target_hwnd)) {
                continue;
            }
            if (!ev_ic.empty() && !my_ic.empty() && ev_ic != my_ic) {
                continue;
            }

            if (type == "state_update") {
                auto *payload = new proto::KeyReply();
                parse_reply_object(j, *payload);
                if (!PostMessageW(target_hwnd, WM_NEXIME_STATE_UPDATE, 0, reinterpret_cast<LPARAM>(payload))) {
                    delete payload;
                }
            } else if (type == "commit") {
                std::string text = j.contains("text")
                    ? j.value("text", std::string())
                    : j.value("commit", std::string());
                if (!text.empty()) {
                    auto *payload = new CommitNotification{ev_ic, std::move(text)};
                    if (!PostMessageW(target_hwnd, WM_NEXIME_COMMIT, 0, reinterpret_cast<LPARAM>(payload))) {
                        delete payload;
                    }
                }
            }
        }

        {
            std::lock_guard<std::mutex> lock(evt_mu_);
            if (evt_pipe_ == pipe) {
                CancelIoEx(evt_pipe_, nullptr);
                CloseHandle(evt_pipe_);
                evt_pipe_ = INVALID_HANDLE_VALUE;
            }
        }

        if (!evt_stop_.load()) {
            DWORD wait_res = WaitForSingleObject(evt_stop_event_, backoff_ms);
            if (wait_res == WAIT_OBJECT_0 || evt_stop_.load()) {
                break;
            }
            backoff_ms = std::min<DWORD>(backoff_ms * 2, 2000);
        }
    }

    CloseHandle(io_evt);
}

bool IpcClient::is_in_app_container() const {
    HANDLE token = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) {
        return false;
    }
    DWORD is_ac = 0;
    DWORD ret_len = 0;
    BOOL ok = GetTokenInformation(token, kTokenIsAppContainer, &is_ac, sizeof(is_ac), &ret_len);
    CloseHandle(token);
    return ok && is_ac != 0;
}

std::wstring IpcClient::locate_server_exe() const {
    namespace fs = std::filesystem;

    // 1. Same directory as NeximeTSF.dll / NeximeTSF32.dll
    if (g_hInst) {
        wchar_t mod_buf[MAX_PATH * 4]{};
        DWORD n = GetModuleFileNameW(g_hInst, mod_buf, static_cast<DWORD>(std::size(mod_buf)));
        if (n > 0 && n < std::size(mod_buf)) {
            fs::path candidate = fs::path(std::wstring_view(mod_buf, n)).parent_path() / L"NeximeServer.exe";
            std::error_code ec;
            if (fs::exists(candidate, ec) && fs::is_regular_file(candidate, ec)) {
                return candidate.wstring();
            }
        }
    }

    // 2. Program Files\Nexime\NeximeServer.exe (handle both 64-bit and WOW64 ProgramW6432)
    const wchar_t *pf_vars[] = {L"ProgramW6432", L"ProgramFiles"};
    for (const wchar_t *var : pf_vars) {
        if (const wchar_t *val = _wgetenv(var); val && val[0]) {
            fs::path candidate = fs::path(val) / L"Nexime" / L"NeximeServer.exe";
            std::error_code ec;
            if (fs::exists(candidate, ec) && fs::is_regular_file(candidate, ec)) {
                return candidate.wstring();
            }
        }
    }

    // 3. Fallback default path
    {
        fs::path candidate(L"C:\\Program Files\\Nexime\\NeximeServer.exe");
        std::error_code ec;
        if (fs::exists(candidate, ec) && fs::is_regular_file(candidate, ec)) {
            return candidate.wstring();
        }
    }

    return {};
}

void IpcClient::try_launch_server() {
    if (is_in_app_container()) {
        return;
    }

    const uint64_t now = GetTickCount64();
    uint64_t prev = last_launch_tick_ms_.load();
    if (prev != 0 && (now - prev) < kLaunchThrottleMs) {
        return;
    }
    if (!last_launch_tick_ms_.compare_exchange_strong(prev, now)) {
        return;
    }

    const std::wstring exe_path = locate_server_exe();
    if (exe_path.empty()) {
        return;
    }

    std::wstring cmdline = L"\"" + exe_path + L"\"";
    std::wstring workdir = std::filesystem::path(exe_path).parent_path().wstring();

    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};

    DWORD flags = DETACHED_PROCESS | CREATE_NO_WINDOW | CREATE_BREAKAWAY_FROM_JOB;
    BOOL ok = CreateProcessW(
        exe_path.c_str(),
        cmdline.data(),
        nullptr,
        nullptr,
        FALSE,
        flags,
        nullptr,
        workdir.empty() ? nullptr : workdir.c_str(),
        &si,
        &pi);

    if (!ok) {
        // Retry without CREATE_BREAKAWAY_FROM_JOB if host job object denies breakaway.
        flags = DETACHED_PROCESS | CREATE_NO_WINDOW;
        ok = CreateProcessW(
            exe_path.c_str(),
            cmdline.data(),
            nullptr,
            nullptr,
            FALSE,
            flags,
            nullptr,
            workdir.empty() ? nullptr : workdir.c_str(),
            &si,
            &pi);
    }

    if (ok) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }
}

} // namespace nexime::tsf
