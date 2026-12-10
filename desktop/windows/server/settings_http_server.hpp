#pragma once

#include <atomic>
#include <cstdint>
#include <filesystem>
#include <string>
#include <thread>

#include "engine/pipeline.hpp"

namespace nexime::server {

struct HttpRequest {
    std::string method;
    std::string path;
    std::string body;
};

struct HttpResponse {
    int status = 200;
    std::string content_type = "application/json; charset=utf-8";
    std::string body;
};

class SettingsHttpServer {
public:
    explicit SettingsHttpServer(
        engine::NeximeEngine &engine,
        std::filesystem::path data_dir = {},
        std::filesystem::path config_dir = {});
    ~SettingsHttpServer();

    SettingsHttpServer(const SettingsHttpServer &) = delete;
    SettingsHttpServer &operator=(const SettingsHttpServer &) = delete;

    // Binds strictly to 127.0.0.1 (preferred_port or ephemeral port 0 fallback).
    bool start(uint16_t preferred_port = 18991);
    void stop();

    bool is_running() const { return running_.load(); }
    int port() const { return port_.load(); }

    // Pure request router (also directly callable from cross-platform unit tests).
    HttpResponse handle_request(const HttpRequest &req);

private:
    static constexpr uintptr_t kInvalidSock = ~static_cast<uintptr_t>(0);

    void accept_loop();
    void handle_client(uintptr_t client_sock);
    std::string load_settings_html() const;
    bool try_load_static_ui_asset(
        const std::string &rel_path,
        std::string &out_body,
        std::string &out_mime) const;
    nlohmann::json build_settings_json() const;

    engine::NeximeEngine &engine_;
    std::filesystem::path data_dir_;
    std::filesystem::path config_dir_;
    std::filesystem::path exe_dir_;

    std::atomic<bool> running_{false};
    std::atomic<int> port_{0};
    uintptr_t listen_sock_ = kInvalidSock;
    bool wsa_started_ = false;
    std::thread accept_thread_;
};

} // namespace nexime::server
