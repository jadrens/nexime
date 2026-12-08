#include "engine/llm_next_suggest.hpp"
#include "engine/llm_next_internal.hpp"

#include <algorithm>
#include <array>
#include <cstdlib>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <winhttp.h>
#endif

namespace nexime::engine {

namespace {

using namespace llm_detail;

struct ParsedUrl {
    bool is_https = false;
    std::string host;
    bool is_ipv6 = false;
    uint16_t port = 0;
    bool explicit_port = false;
    std::string path_and_query;
    std::string normalized;
};

int64_t default_steady_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// ---------------------------------------------------------------------------
// URL validation & normalization
// ---------------------------------------------------------------------------
bool parse_ipv4(std::string_view host, std::array<int, 4> &out) {
    size_t start = 0;
    int part_idx = 0;
    while (start <= host.size() && part_idx < 4) {
        size_t dot = host.find('.', start);
        std::string_view part = (dot == std::string_view::npos)
                                    ? host.substr(start)
                                    : host.substr(start, dot - start);
        if (part.empty() || part.size() > 3) return false;
        if (part.size() > 1 && part[0] == '0') return false;
        int val = 0;
        for (char c : part) {
            if (c < '0' || c > '9') return false;
            val = val * 10 + (c - '0');
        }
        if (val < 0 || val > 255) return false;
        out[static_cast<size_t>(part_idx++)] = val;
        if (dot == std::string_view::npos) {
            return part_idx == 4;
        }
        start = dot + 1;
    }
    return false;
}

bool is_private_or_loopback_ipv4(const std::array<int, 4> &o) {
    if (o[0] == 127) return true;                               // 127.0.0.0/8
    if (o[0] == 10) return true;                                // 10.0.0.0/8
    if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;   // 172.16.0.0/12
    if (o[0] == 192 && o[1] == 168) return true;                // 192.168.0.0/16
    if (o[0] == 169 && o[1] == 254) return true;                // 169.254.0.0/16
    if (o[0] == 100 && o[1] >= 64 && o[1] <= 127) return true;  // 100.64.0.0/10
    return false;
}

bool parse_hex_u16(std::string_view s, uint16_t &out) {
    if (s.empty() || s.size() > 4) return false;
    uint32_t v = 0;
    for (char c : s) {
        uint32_t d = 0;
        if (c >= '0' && c <= '9') d = static_cast<uint32_t>(c - '0');
        else if (c >= 'a' && c <= 'f') d = static_cast<uint32_t>(10 + c - 'a');
        else if (c >= 'A' && c <= 'F') d = static_cast<uint32_t>(10 + c - 'A');
        else return false;
        v = (v << 4) | d;
    }
    out = static_cast<uint16_t>(v);
    return true;
}

bool is_loopback_or_private_lan_host(std::string_view raw_host) {
    std::string host = to_lower_ascii(raw_host);
    if (!host.empty() && host.front() == '[' && host.back() == ']') {
        host = host.substr(1, host.size() - 2);
    }
    if (!host.empty() && host.back() == '.') {
        host.pop_back();
    }
    if (host.empty()) return false;
    if (host == "localhost" ||
        ends_with(host, ".localhost") ||
        ends_with(host, ".local") ||
        ends_with(host, ".lan") ||
        ends_with(host, ".internal") ||
        ends_with(host, ".home")) {
        return true;
    }

    std::array<int, 4> v4{};
    if (parse_ipv4(host, v4)) {
        return is_private_or_loopback_ipv4(v4);
    }

    if (host.find(':') != std::string::npos) {
        if (host == "::1" || host == "0:0:0:0:0:0:0:1") return true;
        if (starts_with(host, "::ffff:")) {
            std::string_view mapped = std::string_view(host).substr(7);
            if (parse_ipv4(mapped, v4)) {
                return is_private_or_loopback_ipv4(v4);
            }
            size_t colon = mapped.find(':');
            if (colon != std::string_view::npos) {
                uint16_t hi = 0;
                uint16_t lo = 0;
                if (parse_hex_u16(mapped.substr(0, colon), hi) &&
                    parse_hex_u16(mapped.substr(colon + 1), lo)) {
                    std::array<int, 4> mv4 = {
                        static_cast<int>((hi >> 8) & 0xFF),
                        static_cast<int>(hi & 0xFF),
                        static_cast<int>((lo >> 8) & 0xFF),
                        static_cast<int>(lo & 0xFF),
                    };
                    return is_private_or_loopback_ipv4(mv4);
                }
            }
        }
        size_t first_colon = host.find(':');
        uint16_t first_hex = 0;
        if (first_colon != std::string::npos && parse_hex_u16(host.substr(0, first_colon), first_hex)) {
            if ((first_hex & 0xFE00u) == 0xFC00u) return true; // fc00::/7 ULA
            if ((first_hex & 0xFFC0u) == 0xFE80u) return true; // fe80::/10 link-local
        }
    }

    return false;
}

std::optional<ParsedUrl> parse_and_normalize_url(std::string_view raw_url) {
    std::string trimmed = trim_ascii(raw_url);
    if (trimmed.empty()) return std::nullopt;
    for (unsigned char c : trimmed) {
        if (c <= 0x20 || c == 0x7F) return std::nullopt;
    }

    size_t scheme_end = trimmed.find("://");
    if (scheme_end == std::string::npos || scheme_end == 0) return std::nullopt;

    std::string scheme = to_lower_ascii(std::string_view(trimmed).substr(0, scheme_end));
    ParsedUrl out;
    if (scheme == "https") {
        out.is_https = true;
        out.port = 443;
    } else if (scheme == "http") {
        out.is_https = false;
        out.port = 80;
    } else {
        return std::nullopt;
    }

    std::string_view rest = std::string_view(trimmed).substr(scheme_end + 3);
    // Strip fragment
    if (size_t hash = rest.find('#'); hash != std::string_view::npos) {
        rest = rest.substr(0, hash);
    }

    size_t path_pos = rest.find_first_of("/?");
    std::string_view authority = (path_pos == std::string_view::npos) ? rest : rest.substr(0, path_pos);
    std::string_view path_query = (path_pos == std::string_view::npos) ? std::string_view{} : rest.substr(path_pos);

    if (authority.empty() || authority.find('@') != std::string_view::npos) {
        return std::nullopt;
    }

    std::string_view host_part;
    std::string_view port_part;
    if (authority.front() == '[') {
        size_t close_b = authority.find(']');
        if (close_b == std::string_view::npos || close_b <= 1) return std::nullopt;
        out.is_ipv6 = true;
        host_part = authority.substr(1, close_b - 1);
        std::string_view after = authority.substr(close_b + 1);
        if (!after.empty()) {
            if (after.front() != ':') return std::nullopt;
            port_part = after.substr(1);
            if (port_part.empty()) return std::nullopt;
        }
    } else {
        size_t colon = authority.rfind(':');
        if (colon != std::string_view::npos) {
            host_part = authority.substr(0, colon);
            port_part = authority.substr(colon + 1);
            if (port_part.empty()) return std::nullopt;
        } else {
            host_part = authority;
        }
    }

    if (host_part.empty()) return std::nullopt;
    out.host = to_lower_ascii(host_part);

    // Basic host character check
    for (char c : out.host) {
        bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
                  c == '.' || c == '-' || (out.is_ipv6 && c == ':');
        if (!ok) return std::nullopt;
    }

    if (!port_part.empty()) {
        int port_val = 0;
        for (char c : port_part) {
            if (c < '0' || c > '9') return std::nullopt;
            port_val = port_val * 10 + (c - '0');
            if (port_val > 65535) return std::nullopt;
        }
        if (port_val <= 0 || port_val > 65535) return std::nullopt;
        out.port = static_cast<uint16_t>(port_val);
        out.explicit_port = true;
    }

    if (!out.is_https && !is_loopback_or_private_lan_host(out.host)) {
        return std::nullopt;
    }

    // Split path & query
    std::string path_str;
    std::string query_str;
    if (!path_query.empty()) {
        size_t qpos = path_query.find('?');
        if (qpos == std::string_view::npos) {
            path_str = std::string(path_query);
        } else {
            path_str = std::string(path_query.substr(0, qpos));
            query_str = std::string(path_query.substr(qpos));
        }
    }

    while (!path_str.empty() && path_str.back() == '/') {
        path_str.pop_back();
    }
    if (path_str.empty()) {
        path_str = "/v1/chat/completions";
    } else if (!ends_with(path_str, "/chat/completions")) {
        if (path_str.front() != '/') path_str.insert(path_str.begin(), '/');
        path_str += "/chat/completions";
    }

    out.path_and_query = path_str + query_str;

    std::string norm = out.is_https ? "https://" : "http://";
    if (out.is_ipv6) {
        norm.push_back('[');
        norm += out.host;
        norm.push_back(']');
    } else {
        norm += out.host;
    }
    const uint16_t default_port = out.is_https ? 443 : 80;
    if (out.port != default_port) {
        norm.push_back(':');
        norm += std::to_string(out.port);
    }
    norm += out.path_and_query;
    out.normalized = std::move(norm);
    return out;
}

#ifdef _WIN32
std::wstring utf8_to_wide_local(std::string_view s) {
    if (s.empty()) return {};
    int needed = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (needed <= 0) return {};
    std::wstring out(static_cast<size_t>(needed), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), needed);
    return out;
}

struct WinHttpHandle {
    HINTERNET h = nullptr;
    WinHttpHandle() = default;
    explicit WinHttpHandle(HINTERNET handle) : h(handle) {}
    ~WinHttpHandle() {
        if (h) WinHttpCloseHandle(h);
    }
    WinHttpHandle(const WinHttpHandle &) = delete;
    WinHttpHandle &operator=(const WinHttpHandle &) = delete;
    explicit operator bool() const { return h != nullptr; }
};
#endif

} // namespace

// ---------------------------------------------------------------------------
// Public URL helper
// ---------------------------------------------------------------------------
std::optional<std::string> NormalizeChatCompletionsUrl(std::string_view base_url) {
    auto parsed = parse_and_normalize_url(base_url);
    if (!parsed.has_value()) return std::nullopt;
    return parsed->normalized;
}

// ---------------------------------------------------------------------------
// LlmNextSuggester
// ---------------------------------------------------------------------------
LlmNextSuggester::LlmNextSuggester(
    size_t max_cache_entries,
    int64_t cache_ttl_ms,
    int circuit_strikes,
    int64_t circuit_cooldown_ms)
    : max_cache_entries_(std::max<size_t>(1, max_cache_entries)),
      cache_ttl_ms_(std::max<int64_t>(1, cache_ttl_ms)),
      circuit_strikes_(std::max(1, circuit_strikes)),
      circuit_cooldown_ms_(std::max<int64_t>(1, circuit_cooldown_ms)) {}

LlmNextSuggester::~LlmNextSuggester() {
    Shutdown();
}

void LlmNextSuggester::UpdateConfig(const LlmSuggestConfig &cfg) {
    std::lock_guard<std::mutex> lock(mu_);
    cfg_ = cfg;
    if (cfg_.base_url.empty()) cfg_.base_url = "https://api.openai.com/v1";
    if (cfg_.model.empty()) cfg_.model = "gpt-4o-mini";
    cfg_.timeout_ms = std::clamp(cfg_.timeout_ms, kMinTimeoutMs, kMaxTimeoutMs);
}

LlmSuggestConfig LlmNextSuggester::Config() const {
    std::lock_guard<std::mutex> lock(mu_);
    return cfg_;
}

void LlmNextSuggester::SetTransportForTesting(TransportFn fn) {
    std::lock_guard<std::mutex> lock(mu_);
    transport_ = std::move(fn);
}

void LlmNextSuggester::SetClockForTesting(ClockFn fn) {
    std::lock_guard<std::mutex> lock(mu_);
    clock_fn_ = std::move(fn);
}

void LlmNextSuggester::ClearCache() {
    std::lock_guard<std::mutex> lock(mu_);
    lru_list_.clear();
    lru_map_.clear();
}

void LlmNextSuggester::ResetCircuitBreaker() {
    std::lock_guard<std::mutex> lock(mu_);
    consecutive_failures_ = 0;
    circuit_open_until_ms_ = 0;
}

bool LlmNextSuggester::IsCircuitOpen() const {
    std::lock_guard<std::mutex> lock(mu_);
    return circuit_open_until_ms_ > NowMsLocked();
}

int64_t LlmNextSuggester::NowMsLocked() const {
    return clock_fn_ ? clock_fn_() : default_steady_ms();
}

std::optional<std::vector<std::string>> LlmNextSuggester::LookupCacheLocked(
    const std::string &key,
    int64_t now_ms) {
    auto it = lru_map_.find(key);
    if (it == lru_map_.end()) return std::nullopt;
    auto list_it = it->second;
    if (now_ms - list_it->stored_at_ms >= cache_ttl_ms_) {
        lru_list_.erase(list_it);
        lru_map_.erase(it);
        return std::nullopt;
    }
    // Promote to front (MRU)
    lru_list_.splice(lru_list_.begin(), lru_list_, list_it);
    return list_it->suggestions;
}

void LlmNextSuggester::PutCacheLocked(
    const std::string &key,
    const std::vector<std::string> &suggestions,
    int64_t now_ms) {
    auto it = lru_map_.find(key);
    if (it != lru_map_.end()) {
        it->second->suggestions = suggestions;
        it->second->stored_at_ms = now_ms;
        lru_list_.splice(lru_list_.begin(), lru_list_, it->second);
        return;
    }
    lru_list_.push_front(CacheEntry{key, suggestions, now_ms});
    lru_map_[key] = lru_list_.begin();
    while (lru_list_.size() > max_cache_entries_) {
        const auto &back = lru_list_.back();
        lru_map_.erase(back.key);
        lru_list_.pop_back();
    }
}

void LlmNextSuggester::RecordFailureLocked(int64_t now_ms) {
    ++consecutive_failures_;
    if (consecutive_failures_ >= circuit_strikes_) {
        circuit_open_until_ms_ = now_ms + circuit_cooldown_ms_;
        consecutive_failures_ = 0;
    }
}

void LlmNextSuggester::RecordSuccessLocked() {
    consecutive_failures_ = 0;
    circuit_open_until_ms_ = 0;
}

std::vector<std::string> LlmNextSuggester::FetchSuggestionsSync(
    std::string_view rolling_ctx,
    const CancelPredicate &should_cancel,
    size_t limit,
    double *out_latency_ms) {
    if (out_latency_ms) *out_latency_ms = 0.0;
    if (limit == 0) return {};
    if (should_cancel && should_cancel()) return {};

    LlmSuggestConfig cfg;
    TransportFn transport;
    int64_t now_ms = 0;
    std::string trailing_ctx = utf8_tail_codepoints(trim_ascii(rolling_ctx), kMaxCtxCodepoints);
    if (trailing_ctx.empty()) return {};

    std::string endpoint;
    std::string cache_key;

    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg = cfg_;
        transport = transport_;
        now_ms = NowMsLocked();

        if (!cfg.enabled) return {};
        auto norm = NormalizeChatCompletionsUrl(cfg.base_url);
        if (!norm.has_value()) return {};
        endpoint = std::move(*norm);

        cfg.model = trim_ascii(cfg.model);
        if (cfg.model.empty()) return {};

        cache_key = endpoint + "|" + cfg.model + "|" + trailing_ctx;
        if (auto cached = LookupCacheLocked(cache_key, now_ms); cached.has_value()) {
            auto result = std::move(*cached);
            if (result.size() > limit) result.resize(limit);
            return result;
        }

        if (circuit_open_until_ms_ > now_ms) {
            return {};
        }
        if (circuit_open_until_ms_ > 0 && now_ms >= circuit_open_until_ms_) {
            circuit_open_until_ms_ = 0;
        }
    }

    if (should_cancel && should_cancel()) return {};

    std::string api_key = trim_ascii(cfg.api_key);
    if (api_key.empty()) {
        if (const char *env_key = std::getenv("NEXIME_LLM_API_KEY"); env_key && env_key[0] != '\0') {
            api_key = trim_ascii(env_key);
        }
    }

    HttpRequest req;
    req.url = endpoint;
    req.api_key = std::move(api_key);
    req.body_json = build_chat_completions_body(cfg.model, trailing_ctx);
    req.timeout_ms = std::clamp(cfg.timeout_ms, kMinTimeoutMs, kMaxTimeoutMs);

    const auto started = std::chrono::steady_clock::now();
    HttpResponse resp = transport ? transport(req, should_cancel) : DefaultTransport(req, should_cancel);
    const auto elapsed_ms =
        std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
    if (out_latency_ms) *out_latency_ms = elapsed_ms;

    if (resp.cancelled || (should_cancel && should_cancel())) {
        // Caller cancellation must NOT trip circuit breaker
        return {};
    }

    if (!resp.ok || resp.status_code < 200 || resp.status_code >= 300) {
        std::lock_guard<std::mutex> lock(mu_);
        RecordFailureLocked(NowMsLocked());
        return {};
    }

    if (resp.body.size() > kMaxResponseBytes) {
        resp.body.resize(kMaxResponseBytes);
    }
    auto parsed = ParseSuggestionsFromCompletion(resp.body, trailing_ctx, std::max<size_t>(limit, 6));
    {
        std::lock_guard<std::mutex> lock(mu_);
        RecordSuccessLocked();
        PutCacheLocked(cache_key, parsed, NowMsLocked());
    }

    if (parsed.size() > limit) parsed.resize(limit);
    return parsed;
}

void LlmNextSuggester::EnsureWorkerStartedLocked() {
    if (!worker_started_) {
        worker_stop_ = false;
        worker_started_ = true;
        worker_thread_ = std::thread(&LlmNextSuggester::WorkerLoop, this);
    }
}

void LlmNextSuggester::RequestAsync(
    std::string rolling_ctx,
    uint64_t generation,
    int debounce_ms,
    SuggestionCallback callback,
    size_t limit) {
    uint64_t next_epoch = epoch_.fetch_add(1, std::memory_order_acq_rel) + 1;
    PendingTask task;
    task.rolling_ctx = std::move(rolling_ctx);
    task.external_generation = generation;
    task.internal_epoch = next_epoch;
    task.limit = limit;
    task.due = std::chrono::steady_clock::now() + std::chrono::milliseconds(std::max(0, debounce_ms));
    task.callback = std::move(callback);

    {
        std::lock_guard<std::mutex> lock(worker_mu_);
        EnsureWorkerStartedLocked();
        pending_task_ = std::move(task);
    }
    worker_cv_.notify_one();
}

void LlmNextSuggester::Cancel() {
    epoch_.fetch_add(1, std::memory_order_acq_rel);
    {
        std::lock_guard<std::mutex> lock(worker_mu_);
        pending_task_.reset();
    }
    worker_cv_.notify_one();
}

void LlmNextSuggester::Shutdown() {
    epoch_.fetch_add(1, std::memory_order_acq_rel);
    {
        std::lock_guard<std::mutex> lock(worker_mu_);
        worker_stop_ = true;
        pending_task_.reset();
    }
    worker_cv_.notify_all();
    if (worker_thread_.joinable()) {
        worker_thread_.join();
    }
    {
        std::lock_guard<std::mutex> lock(worker_mu_);
        worker_started_ = false;
    }
}

void LlmNextSuggester::WorkerLoop() {
    while (true) {
        std::optional<PendingTask> task;
        {
            std::unique_lock<std::mutex> lock(worker_mu_);
            worker_cv_.wait(lock, [this] {
                return worker_stop_ || pending_task_.has_value();
            });
            if (worker_stop_) break;

            const auto due = pending_task_->due;
            const uint64_t waiting_epoch = pending_task_->internal_epoch;
            if (std::chrono::steady_clock::now() < due) {
                worker_cv_.wait_until(lock, due, [this, waiting_epoch] {
                    return worker_stop_ || !pending_task_.has_value() ||
                           pending_task_->internal_epoch != waiting_epoch;
                });
                if (worker_stop_) break;
                if (!pending_task_.has_value() || pending_task_->internal_epoch != waiting_epoch) {
                    continue;
                }
            }

            task = std::move(pending_task_);
            pending_task_.reset();
        }

        if (!task.has_value()) continue;
        const uint64_t task_epoch = task->internal_epoch;
        if (epoch_.load(std::memory_order_acquire) != task_epoch) continue;

        auto should_cancel = [this, task_epoch]() {
            return epoch_.load(std::memory_order_acquire) != task_epoch;
        };

        double latency_ms = 0.0;
        auto suggestions = FetchSuggestionsSync(task->rolling_ctx, should_cancel, task->limit, &latency_ms);
        if (should_cancel()) continue;

        if (task->callback) {
            task->callback(task->external_generation, std::move(suggestions), latency_ms);
        }
    }
}

LlmNextSuggester::HttpResponse LlmNextSuggester::DefaultTransport(
    const HttpRequest &req,
    const CancelPredicate &should_cancel) {
    HttpResponse resp;
    if (should_cancel && should_cancel()) {
        resp.cancelled = true;
        return resp;
    }

#ifdef _WIN32
    auto parsed = parse_and_normalize_url(req.url);
    if (!parsed.has_value()) return resp;

    WinHttpHandle session(WinHttpOpen(
        L"NexIME-Windows/1.0",
        WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
        WINHTTP_NO_PROXY_NAME,
        WINHTTP_NO_PROXY_BYPASS,
        0));
    if (!session) return resp;

    const int timeout = std::clamp(req.timeout_ms, kMinTimeoutMs, kMaxTimeoutMs);
    WinHttpSetTimeouts(session.h, timeout, timeout, timeout, timeout);

    std::wstring w_host = utf8_to_wide_local(parsed->host);
    WinHttpHandle connect(WinHttpConnect(session.h, w_host.c_str(), parsed->port, 0));
    if (!connect) return resp;

    std::wstring w_path = utf8_to_wide_local(parsed->path_and_query);
    DWORD flags = parsed->is_https ? WINHTTP_FLAG_SECURE : 0;
    WinHttpHandle request(WinHttpOpenRequest(
        connect.h,
        L"POST",
        w_path.c_str(),
        nullptr,
        WINHTTP_NO_REFERER,
        WINHTTP_DEFAULT_ACCEPT_TYPES,
        flags));
    if (!request) return resp;

    std::wstring headers = L"Content-Type: application/json\r\n";
    if (!req.api_key.empty()) {
        headers += L"Authorization: Bearer ";
        headers += utf8_to_wide_local(req.api_key);
        headers += L"\r\n";
    }
    WinHttpAddRequestHeaders(
        request.h,
        headers.c_str(),
        static_cast<DWORD>(headers.size()),
        WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE);

    if (should_cancel && should_cancel()) {
        resp.cancelled = true;
        return resp;
    }

    const DWORD body_len = static_cast<DWORD>(req.body_json.size());
    BOOL sent = WinHttpSendRequest(
        request.h,
        WINHTTP_NO_ADDITIONAL_HEADERS,
        0,
        body_len > 0 ? const_cast<char *>(req.body_json.data()) : WINHTTP_NO_REQUEST_DATA,
        body_len,
        body_len,
        0);
    if (!sent) return resp;

    if (should_cancel && should_cancel()) {
        resp.cancelled = true;
        return resp;
    }

    if (!WinHttpReceiveResponse(request.h, nullptr)) {
        return resp;
    }

    DWORD status_code = 0;
    DWORD status_size = sizeof(status_code);
    if (WinHttpQueryHeaders(
            request.h,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            WINHTTP_HEADER_NAME_BY_INDEX,
            &status_code,
            &status_size,
            WINHTTP_NO_HEADER_INDEX)) {
        resp.status_code = static_cast<int>(status_code);
    }

    std::string body;
    DWORD available = 0;
    while (WinHttpQueryDataAvailable(request.h, &available) && available > 0) {
        if (should_cancel && should_cancel()) {
            resp.cancelled = true;
            return resp;
        }
        const size_t chunk_len = std::min<size_t>(available, 8192);
        std::string chunk(chunk_len, '\0');
        DWORD read_bytes = 0;
        if (!WinHttpReadData(request.h, chunk.data(), static_cast<DWORD>(chunk_len), &read_bytes)) {
            return resp;
        }
        if (read_bytes == 0) break;
        chunk.resize(read_bytes);
        if (body.size() + chunk.size() > kMaxResponseBytes) {
            body.append(chunk.data(), kMaxResponseBytes - body.size());
            break;
        }
        body.append(chunk);
    }

    resp.body = std::move(body);
    resp.ok = (resp.status_code >= 200 && resp.status_code < 300);
    return resp;
#else
    (void)req;
    return resp;
#endif
}

} // namespace nexime::engine
