#pragma once

#include <filesystem>
#include <functional>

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
#include <shellapi.h>

#include "engine/pipeline.hpp"

namespace nexime::server {

// Launches Edge/WebView2 app-frame window (--app=http://127.0.0.1:<port>/settings --window-size=920,680)
// with graceful fallback to ShellExecuteW default browser.
bool open_shared_settings_window(int port);

class TrayIcon {
public:
    TrayIcon();
    ~TrayIcon();

    TrayIcon(const TrayIcon &) = delete;
    TrayIcon &operator=(const TrayIcon &) = delete;

    bool create(
        HWND msg_hwnd,
        UINT callback_msg,
        engine::NeximeEngine &engine,
        std::filesystem::path data_dir,
        std::function<void()> on_quit,
        std::function<void()> on_open_settings = {});

    void set_settings_port(int port) { settings_port_ = port; }
    void destroy();
    void refresh();

    // Returns true if the message was handled by TrayIcon.
    bool handle_message(UINT msg, WPARAM wParam, LPARAM lParam);

private:
    static HICON create_badge_icon(bool english_mode);
    void show_context_menu();
    void handle_menu_command(UINT cmd_id);
    void trigger_open_settings();
    void update_icon_and_tip(bool add_new);

    HWND hwnd_ = nullptr;
    UINT callback_msg_ = 0;
    UINT taskbar_created_msg_ = 0;
    engine::NeximeEngine *engine_ = nullptr;
    std::filesystem::path data_dir_;
    std::function<void()> on_quit_;
    std::function<void()> on_open_settings_;
    int settings_port_ = 0;
    bool pre_click_english_ = false;
    bool suppress_next_lbuttonup_ = false;

    NOTIFYICONDATAW nid_{};
    bool added_ = false;
    HICON icon_zh_ = nullptr;
    HICON icon_en_ = nullptr;
};

} // namespace nexime::server
