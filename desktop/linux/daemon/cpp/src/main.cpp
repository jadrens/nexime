#include "llama_engine.hpp"
#include "pinyin_segment.hpp"

#include <atomic>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <list>
#include <memory>
#include <mutex>
#include <nlohmann/json.hpp>
#include <poll.h>
#include <sstream>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {

constexpr size_t kMaxLineBufferBytes = 64 * 1024;
constexpr size_t kMaxConcurrentClients = 64;

volatile sig_atomic_t g_stop = 0;
std::atomic<uint64_t> g_latest_predict_gen{0};

void handle_signal(int) {
    g_stop = 1;
}

bool is_client_alive(int cfd) {
    if (cfd < 0) {
        return false;
    }
    pollfd pfd{cfd, 0, 0};
    int rc = poll(&pfd, 1, 0);
    if (rc < 0) {
        return errno == EINTR;
    }
    if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) {
        return false;
    }
    return true;
}

std::string json_string_or(const nlohmann::json &obj, const char *key,
                           const std::string &def_val) {
    auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        return def_val;
    }
    if (it->is_string()) {
        return it->get<std::string>();
    }
    throw std::invalid_argument(std::string("Field '") + key + "' must be a string");
}

std::optional<int> request_gpu_layers(const nlohmann::json &req, int gpu_layers) {
    const auto device = req.find("device");
    if (device == req.end()) return std::nullopt;
    if (*device == "cpu") return 0;
    if (*device == "gpu") return gpu_layers;
    throw std::invalid_argument("Field 'device' must be 'cpu' or 'gpu'");
}

int json_int_or(const nlohmann::json &obj, const char *key, int def_val) {
    auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        return def_val;
    }
    if (it->is_number_integer()) {
        return it->get<int>();
    }
    throw std::invalid_argument(std::string("Field '") + key + "' must be an integer");
}

bool json_bool_or(const nlohmann::json &obj, const char *key, bool def_val) {
    auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        return def_val;
    }
    if (it->is_boolean()) {
        return it->get<bool>();
    }
    throw std::invalid_argument(std::string("Field '") + key + "' must be a boolean");
}

double json_double_or(const nlohmann::json &obj, const char *key, double def_val) {
    auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        return def_val;
    }
    if (it->is_number()) {
        return it->get<double>();
    }
    throw std::invalid_argument(std::string("Field '") + key + "' must be a number");
}

std::string get_xdg_data_home() {
    const char *xdg = std::getenv("XDG_DATA_HOME");
    if (xdg && std::strlen(xdg) > 0) {
        return std::string(xdg);
    }
    const char *home = std::getenv("HOME");
    return std::string(home ? home : "/tmp") + "/.local/share";
}

std::string resolve_data_asset(const std::string &filename, const char *env_var = nullptr) {
    if (env_var) {
        const char *val = std::getenv(env_var);
        if (val && std::strlen(val) > 0) {
            return std::string(val);
        }
    }
    const std::string xdg_data = get_xdg_data_home();
    const std::string nexime_path = xdg_data + "/nexime/" + filename;
    if (std::filesystem::exists(nexime_path)) {
        return nexime_path;
    }
    const std::string legacy_path = xdg_data + "/qwen-pinyin/" + filename;
    if (std::filesystem::exists(legacy_path)) {
        return legacy_path;
    }
    return nexime_path;
}

std::string default_socket_path() {
    const char *xdg = std::getenv("XDG_RUNTIME_DIR");
    if (xdg && std::strlen(xdg) > 0) {
        return std::string(xdg) + "/qwen-pinyin.sock";
    }
    return "/tmp/qwen-pinyin-" + std::to_string(getuid()) + ".sock";
}

double read_rss_mb() {
    std::ifstream ifs("/proc/self/status");
    std::string line;
    while (std::getline(ifs, line)) {
        if (line.rfind("VmRSS:", 0) == 0) {
            std::istringstream iss(line.substr(6));
            double kb = 0.0;
            iss >> kb;
            return kb / 1024.0;
        }
    }
    return 0.0;
}

bool send_all(int fd, const std::string &data) {
    size_t sent = 0;
    while (sent < data.size()) {
        ssize_t n = send(fd, data.data() + sent, data.size() - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) {
                if (g_stop && sent == 0) {
                    return false;
                }
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                pollfd pfd{fd, POLLOUT, 0};
                int prc = poll(&pfd, 1, 1000);
                if (prc <= 0) {
                    return false;
                }
                continue;
            }
            return false;
        }
        if (n == 0) {
            return false;
        }
        sent += static_cast<size_t>(n);
    }
    return true;
}

void handle_client_connection(
    int cfd,
    qwen_pinyin::LlamaPinyinEngine &engine,
    qwen_pinyin::LlamaPinyinEngine *chiboard_engine,
    int gpu_layers) {
    try {
        std::string buf;
        char tmp[4096];
        while (!g_stop) {
            ssize_t n = recv(cfd, tmp, sizeof(tmp), 0);
            if (n < 0) {
                if (errno == EINTR && !g_stop) {
                    continue;
                }
                break;
            }
            if (n == 0) {
                break;
            }
            if (buf.size() + static_cast<size_t>(n) > kMaxLineBufferBytes) {
                const std::string err_msg =
                    "{\"ok\":false,\"error\":\"Request line exceeds maximum size\"}\n";
                send_all(cfd, err_msg);
                return;
            }
            buf.append(tmp, static_cast<size_t>(n));
            size_t nl;
            while (!g_stop && (nl = buf.find('\n')) != std::string::npos) {
                std::string line = buf.substr(0, nl);
                buf.erase(0, nl + 1);
                if (!line.empty() && line.back() == '\r') {
                    line.pop_back();
                }
                if (line.empty()) continue;

                nlohmann::json resp;
                try {
                    auto req = nlohmann::json::parse(line);
                    if (!req.is_object()) {
                        throw std::invalid_argument("Request must be a JSON object");
                    }
                    std::string op = json_string_or(req, "op", "predict");
                    std::string req_scheme = json_string_or(req, "scheme", "quanpin");
                    qwen_pinyin::LlamaPinyinEngine &active_engine =
                        (req_scheme == "chiboard" && chiboard_engine != nullptr)
                            ? *chiboard_engine
                            : engine;
                    if (req.contains("req_id")) {
                        resp["req_id"] = req["req_id"];
                    }
                    if (op == "ping" || op == "status") {
                        resp["ok"] = true;
                        resp["sleeping"] = active_engine.is_sleeping();
                        resp["chiboard_loaded"] =
                            chiboard_engine != nullptr && !chiboard_engine->is_sleeping();
                        resp["rss_mb"] = read_rss_mb();
                    } else if (op == "warmup") {
                        bool ok = active_engine.wakeup(request_gpu_layers(req, gpu_layers));
                        resp["ok"] = ok;
                        resp["sleeping"] = active_engine.is_sleeping();
                        resp["rss_mb"] = read_rss_mb();
                        if (!ok) {
                            resp["error"] = "Failed to wake model";
                        }
                    } else if (op == "sleep") {
                        engine.sleep_now();
                        if (chiboard_engine) {
                            chiboard_engine->sleep_now();
                        }
                        resp["ok"] = true;
                        resp["sleeping"] = engine.is_sleeping();
                        resp["rss_mb"] = read_rss_mb();
                    } else if (op == "clear_cache") {
                        engine.clear_caches();
                        if (chiboard_engine) {
                            chiboard_engine->clear_caches();
                        }
                        resp["ok"] = true;
                    } else if (op == "predict") {
                        const uint64_t my_gen =
                            g_latest_predict_gen.fetch_add(1, std::memory_order_relaxed) + 1;
                        qwen_pinyin::PredictOptions opts;
                        opts.gpu_layers = request_gpu_layers(req, gpu_layers);
                        opts.ctx = qwen_pinyin::utf8_tail(
                            json_string_or(req, "ctx", ""), 140);
                        opts.py_raw = json_string_or(req, "py", "");
                        opts.scheme = req_scheme;
                        opts.top_k = json_int_or(req, "top_k", 5);
                        opts.use_hybrid = json_bool_or(req, "hybrid", true);
                        opts.typo_tolerant = json_bool_or(req, "typo_tolerant", true);
                        opts.typo_penalty_scale = json_double_or(req, "typo_penalty", 1.0);
                        if (auto hit = req.find("hint_candidates");
                            hit != req.end() && !hit->is_null()) {
                            if (!hit->is_array()) {
                                throw std::invalid_argument(
                                    "Field 'hint_candidates' must be an array of strings");
                            }
                            for (const auto &el : *hit) {
                                if (el.is_string()) {
                                    std::string s = el.get<std::string>();
                                    if (!s.empty() && opts.hint_candidates.size() < 8) {
                                        opts.hint_candidates.push_back(std::move(s));
                                    }
                                }
                            }
                        }
                        opts.should_cancel = [cfd, my_gen]() {
                            return g_stop != 0 ||
                                   g_latest_predict_gen.load(std::memory_order_relaxed) != my_gen ||
                                   !is_client_alive(cfd);
                        };

                        auto r = active_engine.predict(opts);
                        if (!r.ok && r.error == "cancelled" &&
                            (g_stop != 0 || !is_client_alive(cfd))) {
                            return;
                        }
                        resp["ok"] = r.ok;
                        resp["candidates"] = r.candidates;
                        resp["segments"] = r.segments;
                        resp["ms"] = r.latency_ms;
                        if (!r.ok && !r.error.empty()) {
                            resp["error"] = r.error;
                        }
                    } else {
                        resp["ok"] = false;
                        resp["error"] = "Unknown op: " + op;
                    }
                } catch (const std::exception &e) {
                    resp["ok"] = false;
                    resp["error"] = e.what();
                }

                std::string wire;
                try {
                    wire = resp.dump(-1, ' ', false,
                                     nlohmann::json::error_handler_t::replace);
                    wire.push_back('\n');
                } catch (const std::exception &) {
                    wire = "{\"ok\":false,\"error\":\"Response serialization failed\"}\n";
                }
                if (!send_all(cfd, wire)) {
                    return;
                }
            }
        }
    } catch (...) {
        // Never allow exceptions to escape onto std::thread and terminate the daemon
    }
}

void run_benchmark(qwen_pinyin::LlamaPinyinEngine &engine) {
    struct BenchCase {
        std::string ctx;
        std::string py;
        bool hybrid;
        bool typo;
    };
    std::vector<BenchCase> cases = {
        {"", "jintiantianqizhenhao", true, true},
        {"芳文社", "x", true, true},
        {"芳文社", "xi", true, true},
        {"芳文社", "xia", true, true},
        {"芳文社", "xian", true, true},
        {"芳文社", "xiang", true, true},
        {"芳文社", "xiangf", true, true},
        {"芳文社", "xiangfeng", true, true},
        {"芳文社", "xiangfengzhi", true, true},
        {"芳文社", "xiangfengzhinai", true, true},
        {"原神", "leidianjiangjun", true, true},
        {"他", "sila", true, true},
        {"这啥", "dingxi", true, true},
        {"", "smdingxi", true, true},
        {"他这种态度让人非常", "fangan", true, true},
        {"", "jttqzh", true, true},
    };
    // Warmup
    engine.predict({"", "nihao", 5, true, true, 1.0, {}});
    engine.clear_caches();

    double total_ms = 0.0;
    for (const auto &c : cases) {
        auto r = engine.predict({c.ctx, c.py, 5, c.hybrid, c.typo, 1.0, {}});
        total_ms += r.latency_ms;
        std::cout << "ctx=[" << c.ctx << "] py=[" << c.py << "] ("
                  << r.latency_ms << " ms): ";
        for (size_t i = 0; i < r.candidates.size(); ++i) {
            if (i > 0) std::cout << " | ";
            std::cout << (i + 1) << "." << r.candidates[i];
        }
        std::cout << "\n";
    }
    std::cout << "AVG_MS=" << (total_ms / cases.size())
              << " RSS_MB=" << read_rss_mb() << "\n";
}

} // namespace

int main(int argc, char **argv) {
    qwen_pinyin::EngineConfig cfg;
    cfg.model_path = resolve_data_asset("qwen3-0.6b-pinyin-v2-q4_k_m.gguf", "NEXIME_MODEL_PATH");
    if (!std::filesystem::exists(cfg.model_path)) {
        for (const char *cand : {
                 "qwen3-0.6b-pinyin-v2-q5_k_m.gguf",
                 "qwen3-0.6b-pinyin-v2-q8_0.gguf",
                 "qwen3-0.6b-v3-4scheme-5pct-q8_0.gguf",
                 "qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf",
                 "qwen3-0.6b-pinyin-v3-q4_k_m.gguf"}) {
            const std::string p = resolve_data_asset(cand, nullptr);
            if (std::filesystem::exists(p)) {
                cfg.model_path = p;
                break;
            }
        }
    }
    std::string chiboard_model_path =
        resolve_data_asset("qwen3-0.6b-v3-chiboard-5pct-q8_0.gguf", "NEXIME_CHIBOARD_MODEL_PATH");
    if (!std::filesystem::exists(chiboard_model_path)) {
        const std::string cb_q4 =
            resolve_data_asset("qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf", nullptr);
        if (std::filesystem::exists(cb_q4)) {
            chiboard_model_path = cb_q4;
        }
    }
    cfg.lexicon_path = resolve_data_asset("pinyin_lexicon.sqlite", "NEXIME_LEXICON_PATH");
    cfg.typo_graph_path = resolve_data_asset("typo_graph.json", "NEXIME_TYPO_GRAPH_PATH");
    std::string socket_path = default_socket_path();

    bool oneshot = false;
    bool bench = false;
    qwen_pinyin::PredictOptions shot_opts;

    try {
        for (int i = 1; i < argc; ++i) {
            std::string a = argv[i];
            auto next = [&]() -> std::string {
                if (i + 1 >= argc) {
                    std::cerr << "Missing argument after " << a << "\n";
                    std::exit(2);
                }
                return argv[++i];
            };
            if (a == "--model") cfg.model_path = next();
            else if (a == "--chiboard-model") chiboard_model_path = next();
            else if (a == "--lexicon") cfg.lexicon_path = next();
            else if (a == "--typo-graph") cfg.typo_graph_path = next();
            else if (a == "--socket") socket_path = next();
            else if (a == "--threads") cfg.n_threads = std::stoi(next());
            else if (a == "--ngl") cfg.n_gpu_layers = std::stoi(next());
            else if (a == "--beams") cfg.num_beams = std::stoi(next());
            else if (a == "--n-ctx") cfg.n_ctx = std::stoi(next());
            else if (a == "--idle-sleep-sec") cfg.idle_sleep_sec = std::stoi(next());
            else if (a == "--lazy-load") cfg.lazy_load = true;
            else if (a == "--oneshot") oneshot = true;
            else if (a == "--bench") bench = true;
            else if (a == "--ctx") shot_opts.ctx = next();
            else if (a == "--py") shot_opts.py_raw = next();
            else if (a == "--scheme") shot_opts.scheme = next();
            else if (a == "--top-k") shot_opts.top_k = std::stoi(next());
            else if (a == "--no-hybrid") shot_opts.use_hybrid = false;
            else if (a == "--no-typo") shot_opts.typo_tolerant = false;
            else if (a == "--typo-penalty") shot_opts.typo_penalty_scale = std::stod(next());
            else if (a == "--hint") shot_opts.hint_candidates.push_back(next());
            else {
                std::cerr << "Unknown flag: " << a << "\n";
                return 2;
            }
        }
    } catch (const std::exception &e) {
        std::cerr << "Invalid CLI argument: " << e.what() << "\n";
        return 2;
    }

    qwen_pinyin::LlamaPinyinEngine engine;
    if (!engine.init(cfg)) {
        return 1;
    }

    std::unique_ptr<qwen_pinyin::LlamaPinyinEngine> chiboard_engine;
    if (!chiboard_model_path.empty() && std::filesystem::exists(chiboard_model_path) &&
        chiboard_model_path != cfg.model_path) {
        qwen_pinyin::EngineConfig cb_cfg = cfg;
        cb_cfg.model_path = chiboard_model_path;
        cb_cfg.lazy_load = true;
        cb_cfg.max_new_tokens = std::max(56, cfg.max_new_tokens);
        auto cb = std::make_unique<qwen_pinyin::LlamaPinyinEngine>();
        if (cb->init(cb_cfg)) {
            chiboard_engine = std::move(cb);
            std::cerr << "[qwen-pinyin-daemon] Registered lazy Chiboard v3 model: "
                      << chiboard_model_path << "\n";
        }
    }

    if (oneshot) {
        shot_opts.ctx = qwen_pinyin::utf8_tail(shot_opts.ctx, 140);
        auto &shot_eng = (shot_opts.scheme == "chiboard" && chiboard_engine)
                             ? *chiboard_engine
                             : engine;
        auto r = shot_eng.predict(shot_opts);
        nlohmann::json j{
            {"ok", r.ok},
            {"candidates", r.candidates},
            {"segments", r.segments},
            {"ms", r.latency_ms},
            {"rss_mb", read_rss_mb()},
        };
        if (!r.ok && !r.error.empty()) {
            j["error"] = r.error;
        }
        std::cout << j.dump(2, ' ', false, nlohmann::json::error_handler_t::replace)
                  << "\n";
        return r.ok ? 0 : 1;
    }

    if (bench) {
        run_benchmark(engine);
        return 0;
    }

    // Unix domain socket daemon (install signal handlers without SA_RESTART so blocking I/O wakes)
    struct sigaction sa{};
    sa.sa_handler = handle_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
    std::signal(SIGPIPE, SIG_IGN);

    const auto parent_dir = std::filesystem::path(socket_path).parent_path();
    if (!parent_dir.empty()) {
        std::error_code ec;
        std::filesystem::create_directories(parent_dir, ec);
    }
    unlink(socket_path.c_str());

#ifdef SOCK_CLOEXEC
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
#else
    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
#endif
    if (sfd < 0) {
        std::perror("socket");
        return 1;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (socket_path.size() >= sizeof(addr.sun_path)) {
        std::cerr << "Socket path too long: " << socket_path << "\n";
        close(sfd);
        return 1;
    }
    std::strncpy(addr.sun_path, socket_path.c_str(), sizeof(addr.sun_path) - 1);

    if (bind(sfd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) != 0) {
        std::perror("bind");
        close(sfd);
        return 1;
    }
    chmod(socket_path.c_str(), 0600);

    if (listen(sfd, 16) != 0) {
        std::perror("listen");
        close(sfd);
        unlink(socket_path.c_str());
        return 1;
    }

    std::cerr << "[qwen-pinyin-daemon] Listening on " << socket_path
              << " sleeping=" << (engine.is_sleeping() ? "true" : "false")
              << " RSS=" << read_rss_mb() << " MB\n";

    struct ClientSlot {
        int fd = -1;
        std::atomic<bool> done{false};
        std::thread worker;
    };
    std::mutex clients_mu;
    std::list<std::unique_ptr<ClientSlot>> clients;

    auto reap_finished_clients = [&]() -> size_t {
        std::vector<std::unique_ptr<ClientSlot>> finished_slots;
        size_t remaining = 0;
        {
            std::lock_guard<std::mutex> lk(clients_mu);
            for (auto it = clients.begin(); it != clients.end();) {
                if ((*it)->done.load(std::memory_order_acquire)) {
                    finished_slots.push_back(std::move(*it));
                    it = clients.erase(it);
                } else {
                    ++remaining;
                    ++it;
                }
            }
        }
        for (auto &slot : finished_slots) {
            if (slot->worker.joinable()) {
                slot->worker.join();
            }
        }
        return remaining;
    };

    int idle_ticks = 0;
    while (!g_stop) {
        pollfd pfd{sfd, POLLIN, 0};
        int rc = poll(&pfd, 1, 250);
        reap_finished_clients();
        if (++idle_ticks >= 20) {
            idle_ticks = 0;
            engine.maybe_hibernate_idle();
            if (chiboard_engine) {
                chiboard_engine->maybe_hibernate_idle();
            }
        }
        if (rc <= 0 || g_stop) continue;

#ifdef SOCK_CLOEXEC
        int cfd = accept4(sfd, nullptr, nullptr, SOCK_CLOEXEC);
#else
        int cfd = accept(sfd, nullptr, nullptr);
#endif
        if (cfd < 0) continue;

        if (reap_finished_clients() >= kMaxConcurrentClients) {
            send_all(cfd, "{\"ok\":false,\"error\":\"Too many concurrent connections\"}\n");
            close(cfd);
            continue;
        }

        auto slot = std::make_unique<ClientSlot>();
        slot->fd = cfd;
        ClientSlot *slot_ptr = slot.get();

        std::lock_guard<std::mutex> lk(clients_mu);
        try {
            slot->worker = std::thread(
                [cfd, slot_ptr, &clients_mu, &engine, cb_ptr = chiboard_engine.get(),
                 gpu_layers = cfg.n_gpu_layers != 0 ? cfg.n_gpu_layers : 99]() {
                    handle_client_connection(cfd, engine, cb_ptr, gpu_layers);
                    std::lock_guard<std::mutex> clk(clients_mu);
                    if (slot_ptr->fd >= 0) {
                        close(slot_ptr->fd);
                        slot_ptr->fd = -1;
                    }
                    slot_ptr->done.store(true, std::memory_order_release);
                });
            clients.push_back(std::move(slot));
        } catch (const std::exception &) {
            close(cfd);
        }
    }

    close(sfd);
    unlink(socket_path.c_str());

    // Signal active predictions and unblock any client sockets blocked in recv()/send()
    g_latest_predict_gen.fetch_add(1, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(clients_mu);
        for (auto &slot : clients) {
            if (slot->fd >= 0) {
                shutdown(slot->fd, SHUT_RDWR);
            }
        }
    }

    // Join all worker threads before `engine` is destroyed
    std::list<std::unique_ptr<ClientSlot>> remaining_clients;
    {
        std::lock_guard<std::mutex> lk(clients_mu);
        remaining_clients.swap(clients);
    }
    for (auto &slot : remaining_clients) {
        if (slot->worker.joinable()) {
            slot->worker.join();
        }
    }

    return 0;
}
