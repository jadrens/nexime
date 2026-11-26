#include "llama_engine.hpp"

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

volatile sig_atomic_t g_stop = 0;
std::atomic<uint64_t> g_latest_predict_gen{0};

void handle_signal(int) {
    g_stop = 1;
}

bool is_client_alive(int cfd) {
    pollfd pfd{cfd, POLLIN, 0};
    int rc = poll(&pfd, 1, 0);
    if (rc < 0 && errno != EINTR) {
        return false;
    }
    if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) {
        return false;
    }
    char tmp;
    ssize_t r = recv(cfd, &tmp, 1, MSG_PEEK | MSG_DONTWAIT);
    if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
        return false;
    }
    return true;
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
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

void handle_client_connection(int cfd, qwen_pinyin::LlamaPinyinEngine &engine) {
    std::string buf;
    char tmp[4096];
    while (!g_stop) {
        ssize_t n = recv(cfd, tmp, sizeof(tmp), 0);
        if (n <= 0) break;
        buf.append(tmp, static_cast<size_t>(n));
        size_t nl;
        while ((nl = buf.find('\n')) != std::string::npos) {
            std::string line = buf.substr(0, nl);
            buf.erase(0, nl + 1);
            if (line.empty()) continue;

            nlohmann::json resp;
            try {
                auto req = nlohmann::json::parse(line);
                std::string op = req.value("op", "predict");
                if (req.contains("req_id")) {
                    resp["req_id"] = req["req_id"];
                }
                if (op == "ping" || op == "status") {
                    resp["ok"] = true;
                    resp["sleeping"] = engine.is_sleeping();
                    resp["rss_mb"] = read_rss_mb();
                } else if (op == "warmup") {
                    bool ok = engine.wakeup();
                    resp["ok"] = ok;
                    resp["sleeping"] = engine.is_sleeping();
                    resp["rss_mb"] = read_rss_mb();
                    if (!ok) {
                        resp["error"] = "Failed to wake model";
                    }
                } else if (op == "sleep") {
                    engine.sleep_now();
                    resp["ok"] = true;
                    resp["sleeping"] = engine.is_sleeping();
                    resp["rss_mb"] = read_rss_mb();
                } else if (op == "clear_cache") {
                    engine.clear_caches();
                    resp["ok"] = true;
                } else if (op == "predict") {
                    const uint64_t my_gen =
                        g_latest_predict_gen.fetch_add(1, std::memory_order_relaxed) + 1;
                    qwen_pinyin::PredictOptions opts;
                    opts.ctx = req.value("ctx", "");
                    opts.py_raw = req.value("py", "");
                    opts.top_k = req.value("top_k", 5);
                    opts.use_hybrid = req.value("hybrid", true);
                    opts.typo_tolerant = req.value("typo_tolerant", true);
                    opts.typo_penalty_scale = req.value("typo_penalty", 1.0);
                    opts.should_cancel = [cfd, my_gen]() {
                        return g_latest_predict_gen.load(std::memory_order_relaxed) != my_gen ||
                               !is_client_alive(cfd);
                    };

                    auto r = engine.predict(opts);
                    if (!r.ok && r.error == "cancelled" && !is_client_alive(cfd)) {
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
            if (!send_all(cfd, resp.dump() + "\n")) {
                return;
            }
        }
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
    engine.predict({"", "nihao", 5, true, true, 1.0});
    engine.clear_caches();

    double total_ms = 0.0;
    for (const auto &c : cases) {
        auto r = engine.predict({c.ctx, c.py, 5, c.hybrid, c.typo, 1.0});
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
    cfg.model_path = resolve_data_asset("qwen3-0.6b-pinyin-v3-q4_k_m.gguf", "NEXIME_MODEL_PATH");
    cfg.lexicon_path = resolve_data_asset("pinyin_lexicon.sqlite", "NEXIME_LEXICON_PATH");
    cfg.typo_graph_path = resolve_data_asset("typo_graph.json", "NEXIME_TYPO_GRAPH_PATH");
    std::string socket_path = default_socket_path();

    bool oneshot = false;
    bool bench = false;
    qwen_pinyin::PredictOptions shot_opts;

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
        else if (a == "--top-k") shot_opts.top_k = std::stoi(next());
        else if (a == "--no-hybrid") shot_opts.use_hybrid = false;
        else if (a == "--no-typo") shot_opts.typo_tolerant = false;
        else if (a == "--typo-penalty") shot_opts.typo_penalty_scale = std::stod(next());
        else {
            std::cerr << "Unknown flag: " << a << "\n";
            return 2;
        }
    }

    qwen_pinyin::LlamaPinyinEngine engine;
    if (!engine.init(cfg)) {
        return 1;
    }

    if (oneshot) {
        auto r = engine.predict(shot_opts);
        nlohmann::json j{
            {"ok", r.ok},
            {"candidates", r.candidates},
            {"segments", r.segments},
            {"ms", r.latency_ms},
            {"rss_mb", read_rss_mb()},
        };
        std::cout << j.dump(2) << "\n";
        return r.ok ? 0 : 1;
    }

    if (bench) {
        run_benchmark(engine);
        return 0;
    }

    // Unix domain socket daemon
    std::signal(SIGINT, handle_signal);
    std::signal(SIGTERM, handle_signal);
    std::signal(SIGPIPE, SIG_IGN);

    std::filesystem::create_directories(
        std::filesystem::path(socket_path).parent_path());
    unlink(socket_path.c_str());

    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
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

    int idle_ticks = 0;
    while (!g_stop) {
        pollfd pfd{sfd, POLLIN, 0};
        int rc = poll(&pfd, 1, 250);
        if (++idle_ticks >= 20) {
            idle_ticks = 0;
            engine.maybe_hibernate_idle();
        }
        if (rc <= 0) continue;
        int cfd = accept(sfd, nullptr, nullptr);
        if (cfd < 0) continue;
        std::thread([cfd, &engine]() {
            handle_client_connection(cfd, engine);
            close(cfd);
        }).detach();
    }

    close(sfd);
    unlink(socket_path.c_str());
    return 0;
}
