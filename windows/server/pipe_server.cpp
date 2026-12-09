#include "server/pipe_server.hpp"

#include <sddl.h>

#include <algorithm>
#include <cstring>
#include <utility>

#include <nlohmann/json.hpp>

namespace nexime::server {

using json = nlohmann::json;

namespace {

constexpr DWORD kPipeBufferBytes = 64 * 1024;
constexpr size_t kMaxLineBytes = 512 * 1024;

// Allow Authenticated Users, AppContainer (UWP/Edge/Chrome), SYSTEM, and Administrators.
constexpr wchar_t kPipeSddl[] = L"D:(A;;GRGW;;;AU)(A;;GRGW;;;AC)(A;;GA;;;SY)(A;;GA;;;BA)";
// Fallback SDDL if OS rejects AC (AppContainer) SID on legacy Windows versions.
constexpr wchar_t kPipeSddlFallback[] = L"D:(A;;GRGW;;;AU)(A;;GA;;;SY)(A;;GA;;;BA)";

json serialize_candidates(const std::vector<proto::CandidateItem> &items) {
    json arr = json::array();
    for (const auto &c : items) {
        json obj = {
            {"id", c.id},
            {"text", c.text},
            {"comment", c.comment},
            {"badge", c.badge},
            {"source", c.source},
            {"score", c.score},
            {"consumedSyllables", c.consumed_syllables},
        };
        if (!c.action.empty()) {
            obj["action"] = c.action;
        }
        arr.push_back(std::move(obj));
    }
    return arr;
}

} // namespace

PipeServer::PipeServer(engine::NeximeEngine &engine) : engine_(engine) {}

PipeServer::~PipeServer() {
    stop();
}

void PipeServer::set_ui_update_callback(UiUpdateCallback cb) {
    std::lock_guard<std::mutex> lock(cb_mu_);
    ui_update_cb_ = std::move(cb);
}

void PipeServer::set_ui_hide_callback(UiHideCallback cb) {
    std::lock_guard<std::mutex> lock(cb_mu_);
    ui_hide_cb_ = std::move(cb);
}

void PipeServer::set_quit_callback(QuitCallback cb) {
    std::lock_guard<std::mutex> lock(cb_mu_);
    quit_cb_ = std::move(cb);
}

bool PipeServer::start(uint32_t session_id) {
    if (running_.load()) return true;

    session_id_ = session_id;
    cmd_pipe_name_ = proto::cmd_pipe_name(session_id);
    evt_pipe_name_ = proto::evt_pipe_name(session_id);

    if (sd_) {
        LocalFree(sd_);
        sd_ = nullptr;
    }
    has_sa_ = false;
    if (ConvertStringSecurityDescriptorToSecurityDescriptorW(
            kPipeSddl, SDDL_REVISION_1, &sd_, nullptr) ||
        ConvertStringSecurityDescriptorToSecurityDescriptorW(
            kPipeSddlFallback, SDDL_REVISION_1, &sd_, nullptr)) {
        sa_.nLength = sizeof(SECURITY_ATTRIBUTES);
        sa_.lpSecurityDescriptor = sd_;
        sa_.bInheritHandle = FALSE;
        has_sa_ = true;
    }

    running_.store(true);
    cmd_accept_thread_ = std::thread(&PipeServer::cmd_accept_loop, this);
    evt_accept_thread_ = std::thread(&PipeServer::evt_accept_loop, this);
    return true;
}

void PipeServer::stop() {
    bool expected = true;
    if (!running_.compare_exchange_strong(expected, false)) {
        return;
    }

    // Wake up both blocking ConnectNamedPipe calls immediately with dummy client opens.
    wake_accept_loop(cmd_pipe_name_);
    wake_accept_loop(evt_pipe_name_);

    // Close all active event subscribers.
    {
        std::lock_guard<std::mutex> lock(sub_mu_);
        for (auto &sub : subscribers_) {
            std::lock_guard<std::mutex> wlock(sub->write_mu);
            if (sub->pipe != INVALID_HANDLE_VALUE) {
                CancelIoEx(sub->pipe, nullptr);
                DisconnectNamedPipe(sub->pipe);
                CloseHandle(sub->pipe);
                sub->pipe = INVALID_HANDLE_VALUE;
            }
        }
        subscribers_.clear();
    }

    // Cancel and close any in-flight command client connections so handler threads exit.
    {
        std::lock_guard<std::mutex> lock(active_cmd_mu_);
        for (HANDLE h : active_cmd_handles_) {
            if (h != INVALID_HANDLE_VALUE) {
                CancelIoEx(h, nullptr);
                DisconnectNamedPipe(h);
            }
        }
    }

    if (cmd_accept_thread_.joinable()) {
        cmd_accept_thread_.join();
    }
    if (evt_accept_thread_.joinable()) {
        evt_accept_thread_.join();
    }

    // Wait briefly for detached client worker threads to unwind cleanly.
    {
        std::unique_lock<std::mutex> lock(worker_mu_);
        worker_cv_.wait_for(lock, std::chrono::milliseconds(1500), [this]() {
            return active_workers_ == 0;
        });
    }

    if (sd_) {
        LocalFree(sd_);
        sd_ = nullptr;
    }
    has_sa_ = false;
}

HANDLE PipeServer::create_pipe_instance(const std::wstring &pipe_name) const {
    return CreateNamedPipeW(
        pipe_name.c_str(),
        PIPE_ACCESS_DUPLEX,
        PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT,
        PIPE_UNLIMITED_INSTANCES,
        kPipeBufferBytes,
        kPipeBufferBytes,
        0,
        has_sa_ ? const_cast<LPSECURITY_ATTRIBUTES>(&sa_) : nullptr);
}

void PipeServer::wake_accept_loop(const std::wstring &pipe_name) {
    if (pipe_name.empty()) return;
    HANDLE dummy = CreateFileW(
        pipe_name.c_str(),
        GENERIC_READ | GENERIC_WRITE,
        0,
        nullptr,
        OPEN_EXISTING,
        0,
        nullptr);
    if (dummy != INVALID_HANDLE_VALUE) {
        CloseHandle(dummy);
    }
}

void PipeServer::register_cmd_handle(HANDLE h) {
    std::lock_guard<std::mutex> lock(active_cmd_mu_);
    active_cmd_handles_.push_back(h);
}

void PipeServer::unregister_cmd_handle(HANDLE h) {
    std::lock_guard<std::mutex> lock(active_cmd_mu_);
    auto it = std::find(active_cmd_handles_.begin(), active_cmd_handles_.end(), h);
    if (it != active_cmd_handles_.end()) {
        active_cmd_handles_.erase(it);
    }
}

void PipeServer::cmd_accept_loop() {
    while (running_.load()) {
        HANDLE pipe = create_pipe_instance(cmd_pipe_name_);
        if (pipe == INVALID_HANDLE_VALUE) {
            if (!running_.load()) break;
            Sleep(50);
            continue;
        }

        BOOL connected = ConnectNamedPipe(pipe, nullptr)
                             ? TRUE
                             : (GetLastError() == ERROR_PIPE_CONNECTED);

        if (!running_.load() || !connected) {
            DisconnectNamedPipe(pipe);
            CloseHandle(pipe);
            if (!running_.load()) break;
            continue;
        }

        {
            std::lock_guard<std::mutex> lock(worker_mu_);
            ++active_workers_;
        }

        std::thread([this, pipe]() {
            handle_cmd_client(pipe);
            std::lock_guard<std::mutex> lock(worker_mu_);
            --active_workers_;
            if (active_workers_ == 0) {
                worker_cv_.notify_all();
            }
        }).detach();
    }
}

void PipeServer::evt_accept_loop() {
    while (running_.load()) {
        HANDLE pipe = create_pipe_instance(evt_pipe_name_);
        if (pipe == INVALID_HANDLE_VALUE) {
            if (!running_.load()) break;
            Sleep(50);
            continue;
        }

        BOOL connected = ConnectNamedPipe(pipe, nullptr)
                             ? TRUE
                             : (GetLastError() == ERROR_PIPE_CONNECTED);

        if (!running_.load() || !connected) {
            DisconnectNamedPipe(pipe);
            CloseHandle(pipe);
            if (!running_.load()) break;
            continue;
        }

        {
            std::lock_guard<std::mutex> lock(worker_mu_);
            ++active_workers_;
        }

        std::thread([this, pipe]() {
            handle_evt_handshake(pipe);
            std::lock_guard<std::mutex> lock(worker_mu_);
            --active_workers_;
            if (active_workers_ == 0) {
                worker_cv_.notify_all();
            }
        }).detach();
    }
}

bool PipeServer::write_all(HANDLE pipe, const std::string &data) {
    if (pipe == INVALID_HANDLE_VALUE) return false;
    const char *ptr = data.data();
    size_t remaining = data.size();
    while (remaining > 0) {
        DWORD to_write = static_cast<DWORD>(std::min<size_t>(remaining, 65536));
        DWORD written = 0;
        if (!WriteFile(pipe, ptr, to_write, &written, nullptr) || written == 0) {
            return false;
        }
        ptr += written;
        remaining -= written;
    }
    return true;
}

bool PipeServer::read_line(HANDLE pipe, std::string &buffer, std::string &out_line) {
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

        char chunk[4096];
        DWORD bytes_read = 0;
        BOOL ok = ReadFile(pipe, chunk, sizeof(chunk), &bytes_read, nullptr);
        if (!ok || bytes_read == 0) {
            if (!buffer.empty()) {
                out_line = std::move(buffer);
                buffer.clear();
                if (!out_line.empty() && out_line.back() == '\r') {
                    out_line.pop_back();
                }
                return true;
            }
            return false;
        }
        buffer.append(chunk, bytes_read);
    }
}

void PipeServer::handle_cmd_client(HANDLE pipe) {
    register_cmd_handle(pipe);
    std::string read_buf;
    std::string line;

    while (running_.load() && read_line(pipe, read_buf, line)) {
        if (line.empty()) continue;

        bool request_quit = false;
        std::string reply = process_command_json(line, request_quit);
        reply.push_back('\n');

        if (!write_all(pipe, reply)) {
            break;
        }

        if (request_quit) {
            FlushFileBuffers(pipe);
            QuitCallback qcb;
            {
                std::lock_guard<std::mutex> lock(cb_mu_);
                qcb = quit_cb_;
            }
            if (qcb) qcb();
            break;
        }
    }

    unregister_cmd_handle(pipe);
    DisconnectNamedPipe(pipe);
    CloseHandle(pipe);
}

void PipeServer::handle_evt_handshake(HANDLE pipe) {
    std::string read_buf;
    std::string line;
    bool subscribed = false;

    if (running_.load() && read_line(pipe, read_buf, line)) {
        auto j = json::parse(line, nullptr, false);
        if (!j.is_discarded() && j.is_object() &&
            j.value("type", std::string()) == "subscribe_events") {
            const std::string ack = "{\"type\":\"subscribed\"}\n";
            if (write_all(pipe, ack)) {
                auto sub = std::make_shared<EventSubscriber>();
                sub->pipe = pipe;
                std::lock_guard<std::mutex> lock(sub_mu_);
                if (running_.load()) {
                    subscribers_.push_back(std::move(sub));
                    subscribed = true;
                }
            }
        }
    }

    if (!subscribed) {
        DisconnectNamedPipe(pipe);
        CloseHandle(pipe);
    }
}

std::string PipeServer::process_command_json(const std::string &line, bool &request_quit) {
    request_quit = false;
    auto j = json::parse(line, nullptr, false);
    if (j.is_discarded() || !j.is_object()) {
        return json({{"type", "error"}, {"ok", false}, {"error", "invalid_json"}}).dump();
    }

    const std::string type = j.value("type", std::string());

    if (type == "ping") {
        return json({{"type", "pong"}, {"ok", true}}).dump();
    }

    if (type == "status") {
        return serialize_status_snapshot(engine_.status());
    }

    if (type == "key_event") {
        proto::KeyEventRequest req;
        req.ic = j.value("ic", std::string());
        req.program = j.value("program", std::string());
        req.seq = j.value("seq", static_cast<uint64_t>(0));
        req.sym = j.value("sym", static_cast<uint32_t>(0));
        req.key = j.value("key", std::string());
        req.states = j.value("states", static_cast<uint32_t>(0));
        if (j.contains("isRelease")) {
            req.is_release = j.value("isRelease", false);
        } else {
            req.is_release = j.value("is_release", false);
        }
        req.ctx = j.value("ctx", std::string());
        req.password = j.value("password", false);
        req.private_mode = j.value("privateMode", false);

        if (j.contains("cursor") && j["cursor"].is_object()) {
            const auto &c = j["cursor"];
            req.cursor.x = c.value("x", 0);
            req.cursor.y = c.value("y", 0);
            req.cursor.w = c.value("w", 2);
            req.cursor.h = c.value("h", 24);
            req.cursor.scale = c.value("scale", 1.0);
            req.cursor.valid = c.value("valid", true);
        }

        proto::KeyReply reply = engine_.handle_key_event(req);

        UiUpdateCallback ucb;
        {
            std::lock_guard<std::mutex> lock(cb_mu_);
            ucb = ui_update_cb_;
        }
        if (ucb) {
            ucb(reply);
        }

        return serialize_key_reply(reply, "key_reply");
    }

    if (type == "reset") {
        const std::string ic = j.value("ic", std::string());
        const std::string reason = j.value("reason", std::string("reset"));
        std::string commit = engine_.handle_reset(ic, reason);

        UiHideCallback hcb;
        {
            std::lock_guard<std::mutex> lock(cb_mu_);
            hcb = ui_hide_cb_;
        }
        if (hcb) {
            hcb();
        }

        return json({
            {"type", "ack"},
            {"ok", true},
            {"commit", commit},
        }).dump();
    }

    if (type == "select_candidate") {
        const std::string ic = j.value("ic", std::string());
        int global_index = 0;
        if (j.contains("globalIndex")) {
            global_index = j.value("globalIndex", 0);
        } else if (j.contains("global_index")) {
            global_index = j.value("global_index", 0);
        } else {
            global_index = j.value("index", 0);
        }

        proto::KeyReply reply = engine_.handle_select_candidate(ic, global_index, j.value("asyncId", std::string()));

        UiUpdateCallback ucb;
        {
            std::lock_guard<std::mutex> lock(cb_mu_);
            ucb = ui_update_cb_;
        }
        if (ucb) {
            ucb(reply);
        }

        return serialize_key_reply(reply, "key_reply");
    }

    if (type == "set_schema") {
        std::string schema_id = j.contains("schemaId")
                                    ? j.value("schemaId", std::string())
                                    : j.value("schema_id", std::string());
        if (!schema_id.empty()) {
            engine_.set_schema(schema_id);
        }
        return json({
            {"type", "ack"},
            {"ok", true},
            {"schemaId", engine_.config().schema_id},
        }).dump();
    }

    if (type == "toggle_mode") {
        engine_.toggle_english_mode();
        const std::string sub_mode = engine_.is_english_mode() ? "En" : "\u4E2D";
        return json({
            {"type", "ack"},
            {"ok", true},
            {"subMode", sub_mode},
        }).dump();
    }

    if (type == "quit") {
        request_quit = true;
        return json({{"type", "ack"}, {"ok", true}}).dump();
    }

    return json({
        {"type", "error"},
        {"ok", false},
        {"error", "unknown_command"},
        {"command", type},
    }).dump();
}

std::string PipeServer::serialize_key_reply(const proto::KeyReply &reply, const char *type) {
    json j = {
        {"type", type ? type : "key_reply"},
        {"ic", reply.ic},
        {"seq", reply.seq},
        {"handled", reply.handled},
        {"commit", reply.commit},
        {"preedit", reply.preedit},
        {"auxUp", reply.aux_up},
        {"subMode", reply.sub_mode},
        {"visible", reply.visible},
        {"aiRefined", reply.ai_refined},
        {"aiLatencyMs", reply.ai_latency_ms},
        {"page", reply.page},
        {"totalPages", reply.total_pages},
        {"pageSize", reply.page_size},
        {"cursorInPage", reply.cursor_in_page},
        {"totalCandidates", reply.total_candidates},
        {"candidates", serialize_candidates(reply.page_candidates)},
        {"asyncCandidates", serialize_candidates(reply.async_candidates)},
        {"asyncCursor", reply.async_cursor},
        {"reserveAsyncRow", reply.reserve_async_row},
    };
    return j.dump();
}

std::string PipeServer::serialize_status_snapshot(const engine::EngineStatusSnapshot &snap) {
    json j = {
        {"type", "status"},
        {"ok", true},
        {"schemaId", snap.schema_id},
        {"schemaName", snap.schema_name},
        {"englishMode", snap.english_mode},
        {"subMode", snap.english_mode ? "En" : "\u4E2D"},
        {"typoTolerant", snap.typo_tolerant},
        {"uiScale", snap.ui_scale},
        {"theme", snap.theme},
        {"layout", snap.layout},
        {"lexiconBaseLoaded", snap.lexicon_base_loaded},
        {"lexiconExtLoaded", snap.lexicon_ext_loaded},
        {"singleCharSyllables", snap.single_char_syllables},
        {"aiCompiled", snap.ai_compiled},
        {"aiAvailable", snap.ai_available},
        {"aiEnabled", snap.ai_enabled},
        {"aiSleeping", snap.ai_sleeping},
        {"modelPath", snap.model_path},
    };
    return j.dump();
}

void PipeServer::broadcast_json_line(const std::string &line) {
    std::string framed = line;
    if (framed.empty() || framed.back() != '\n') {
        framed.push_back('\n');
    }

    std::vector<std::shared_ptr<EventSubscriber>> snapshot;
    {
        std::lock_guard<std::mutex> lock(sub_mu_);
        snapshot = subscribers_;
    }

    if (snapshot.empty()) return;

    std::vector<std::shared_ptr<EventSubscriber>> broken;
    for (auto &sub : snapshot) {
        std::lock_guard<std::mutex> wlock(sub->write_mu);
        if (sub->pipe == INVALID_HANDLE_VALUE) {
            broken.push_back(sub);
            continue;
        }
        if (!write_all(sub->pipe, framed)) {
            DisconnectNamedPipe(sub->pipe);
            CloseHandle(sub->pipe);
            sub->pipe = INVALID_HANDLE_VALUE;
            broken.push_back(sub);
        }
    }

    if (!broken.empty()) {
        std::lock_guard<std::mutex> lock(sub_mu_);
        subscribers_.erase(
            std::remove_if(subscribers_.begin(), subscribers_.end(),
                           [&broken](const std::shared_ptr<EventSubscriber> &s) {
                               return std::find(broken.begin(), broken.end(), s) != broken.end();
                           }),
            subscribers_.end());
    }
}

void PipeServer::broadcast_state_update(const proto::KeyReply &reply) {
    broadcast_json_line(serialize_key_reply(reply, "state_update"));
}

void PipeServer::broadcast_commit(const std::string &ic, const std::string &text) {
    if (text.empty()) return;
    json j = {
        {"type", "commit"},
        {"ic", ic},
        {"text", text},
    };
    broadcast_json_line(j.dump());
}

bool PipeServer::send_command_request(
    uint32_t session_id,
    const std::string &json_line,
    std::string &out_response,
    DWORD timeout_ms) {
    const std::wstring pipe_name = proto::cmd_pipe_name(session_id);
    HANDLE pipe = INVALID_HANDLE_VALUE;

    for (int attempt = 0; attempt < 2; ++attempt) {
        pipe = CreateFileW(
            pipe_name.c_str(),
            GENERIC_READ | GENERIC_WRITE,
            0,
            nullptr,
            OPEN_EXISTING,
            0,
            nullptr);
        if (pipe != INVALID_HANDLE_VALUE) break;
        if (GetLastError() == ERROR_PIPE_BUSY) {
            if (!WaitNamedPipeW(pipe_name.c_str(), timeout_ms)) {
                return false;
            }
        } else {
            return false;
        }
    }

    if (pipe == INVALID_HANDLE_VALUE) {
        return false;
    }

    std::string payload = json_line;
    if (payload.empty() || payload.back() != '\n') {
        payload.push_back('\n');
    }

    bool ok = write_all(pipe, payload);
    if (ok) {
        std::string buf;
        ok = read_line(pipe, buf, out_response);
    }

    CloseHandle(pipe);
    return ok;
}

} // namespace nexime::server
