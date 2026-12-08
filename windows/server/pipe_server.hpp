#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif

#include "common/protocol.hpp"
#include "engine/pipeline.hpp"

namespace nexime::server {

class PipeServer {
public:
    using UiUpdateCallback = std::function<void(const proto::KeyReply &)>;
    using UiHideCallback = std::function<void()>;
    using QuitCallback = std::function<void()>;

    explicit PipeServer(engine::NeximeEngine &engine);
    ~PipeServer();

    PipeServer(const PipeServer &) = delete;
    PipeServer &operator=(const PipeServer &) = delete;

    void set_ui_update_callback(UiUpdateCallback cb);
    void set_ui_hide_callback(UiHideCallback cb);
    void set_quit_callback(QuitCallback cb);

    bool start(uint32_t session_id);
    void stop();
    bool is_running() const { return running_.load(); }

    void broadcast_state_update(const proto::KeyReply &reply);
    void broadcast_commit(const std::string &ic, const std::string &text);

    // JSON serialization helpers (shared with CLI tools)
    static std::string serialize_key_reply(const proto::KeyReply &reply, const char *type = "key_reply");
    static std::string serialize_status_snapshot(const engine::EngineStatusSnapshot &snap);

    // Client utility for CLI (--status, --quit, --simulate)
    static bool send_command_request(
        uint32_t session_id,
        const std::string &json_line,
        std::string &out_response,
        DWORD timeout_ms = 2000);

private:
    struct EventSubscriber {
        HANDLE pipe = INVALID_HANDLE_VALUE;
        std::mutex write_mu;
    };

    HANDLE create_pipe_instance(const std::wstring &pipe_name) const;
    void cmd_accept_loop();
    void evt_accept_loop();
    void handle_cmd_client(HANDLE pipe);
    void handle_evt_handshake(HANDLE pipe);
    std::string process_command_json(const std::string &line, bool &request_quit);
    void broadcast_json_line(const std::string &line);
    void wake_accept_loop(const std::wstring &pipe_name);
    void register_cmd_handle(HANDLE h);
    void unregister_cmd_handle(HANDLE h);

    static bool write_all(HANDLE pipe, const std::string &data);
    static bool read_line(HANDLE pipe, std::string &buffer, std::string &out_line);

    engine::NeximeEngine &engine_;
    uint32_t session_id_ = 0;
    std::wstring cmd_pipe_name_;
    std::wstring evt_pipe_name_;

    PSECURITY_DESCRIPTOR sd_ = nullptr;
    SECURITY_ATTRIBUTES sa_{};
    bool has_sa_ = false;

    std::atomic<bool> running_{false};
    std::thread cmd_accept_thread_;
    std::thread evt_accept_thread_;

    std::mutex cb_mu_;
    UiUpdateCallback ui_update_cb_;
    UiHideCallback ui_hide_cb_;
    QuitCallback quit_cb_;

    std::mutex sub_mu_;
    std::vector<std::shared_ptr<EventSubscriber>> subscribers_;

    std::mutex active_cmd_mu_;
    std::vector<HANDLE> active_cmd_handles_;

    std::mutex worker_mu_;
    std::condition_variable worker_cv_;
    int active_workers_ = 0;
};

} // namespace nexime::server
