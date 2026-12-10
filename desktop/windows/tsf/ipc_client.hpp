#pragma once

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

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

#include "common/protocol.hpp"

namespace nexime::tsf {

// Module instance handle set in DllMain.
extern HINSTANCE g_hInst;

// Custom HWND_MESSAGE notifications posted from the event subscriber thread to the TSF UI thread.
// LPARAM owns a heap-allocated payload that the window proc MUST delete.
inline constexpr UINT WM_NEXIME_STATE_UPDATE = WM_APP + 0x101;
inline constexpr UINT WM_NEXIME_COMMIT       = WM_APP + 0x102;

struct CommitNotification {
    std::string ic;
    std::string text;
};

class IpcClient {
public:
    IpcClient();
    ~IpcClient();

    IpcClient(const IpcClient &) = delete;
    IpcClient &operator=(const IpcClient &) = delete;

    // Synchronous command pipe requests (bounded timeouts so host apps never hang).
    bool send_key_event(const proto::KeyEventRequest &req, proto::KeyReply &out_reply);
    bool send_reset(const std::string &ic, const std::string &reason, std::string *out_commit = nullptr);
    bool send_toggle_mode(std::string *out_sub_mode = nullptr);
    bool send_set_schema(const std::string &schema_id);

    // Background event pipe subscriber.
    void start_event_listener(HWND msg_hwnd, std::string ic);
    void stop_event_listener();

    // Explicitly close the command pipe handle.
    void disconnect_cmd();

private:
    bool ensure_cmd_connected_locked();
    void close_cmd_locked();
    bool send_cmd_json_locked(const std::string &request_line, std::string &out_reply_line);

    bool write_overlapped(HANDLE pipe, HANDLE io_evt, const std::string &data, DWORD timeout_ms);
    bool read_line_overlapped(
        HANDLE pipe,
        HANDLE io_evt,
        HANDLE stop_evt,
        std::string &buffer,
        std::string &out_line,
        DWORD timeout_ms);

    void event_loop();
    void try_launch_server();
    bool is_in_app_container() const;
    std::wstring locate_server_exe() const;

    static bool parse_key_reply_json(const std::string &line, proto::KeyReply &out_reply);

    uint32_t session_id_ = 0;
    std::wstring cmd_pipe_name_;
    std::wstring evt_pipe_name_;

    // Command pipe state
    std::mutex cmd_mu_;
    HANDLE cmd_pipe_ = INVALID_HANDLE_VALUE;
    HANDLE cmd_io_event_ = nullptr;
    std::string cmd_read_buf_;

    // Throttled auto-launch state
    std::atomic<uint64_t> last_launch_tick_ms_{0};

    // Event subscriber state
    std::mutex evt_mu_;
    HANDLE evt_pipe_ = INVALID_HANDLE_VALUE;
    HANDLE evt_stop_event_ = nullptr;
    std::atomic<bool> evt_stop_{false};
    HWND msg_hwnd_ = nullptr;
    std::string ic_filter_;
    std::thread evt_thread_;
};

} // namespace nexime::tsf
