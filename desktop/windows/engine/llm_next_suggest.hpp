#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <list>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <thread>
#include <unordered_map>
#include <vector>

#include "engine/config.hpp"

namespace nexime::engine {

// Validates and normalizes an OpenAI-compatible base URL into a `/chat/completions` URL.
// Allows `https://` for any host, and `http://` ONLY for loopback or private LAN hosts.
std::optional<std::string> NormalizeChatCompletionsUrl(std::string_view base_url);

// Parses post-commit next-word/next-phrase suggestions from either an OpenAI
// `/v1/chat/completions` JSON response or raw assistant text.
// Strips `<think>...</think>`, markdown fences, filters noise/duplicates/echoes.
std::vector<std::string> ParseSuggestionsFromCompletion(
    std::string_view raw_response,
    std::string_view trailing_ctx,
    size_t limit = 6);

class LlmNextSuggester {
public:
    struct HttpRequest {
        std::string url;
        std::string api_key;
        std::string body_json;
        int timeout_ms = 2200;
    };

    struct HttpResponse {
        bool ok = false;
        bool cancelled = false;
        int status_code = 0;
        std::string body;
    };

    using CancelPredicate = std::function<bool()>;
    using TransportFn = std::function<HttpResponse(const HttpRequest &, const CancelPredicate &)>;
    using ClockFn = std::function<int64_t()>;
    using SuggestionCallback = std::function<void(
        uint64_t generation,
        std::vector<std::string> suggestions,
        double latency_ms)>;

    static constexpr size_t kDefaultMaxCacheEntries = 128;
    static constexpr int64_t kDefaultCacheTtlMs = 10LL * 60LL * 1000LL;         // 10 minutes
    static constexpr int kDefaultCircuitStrikes = 2;                             // 2 strikes
    static constexpr int64_t kDefaultCircuitCooldownMs = 2LL * 60LL * 1000LL;    // 2 minutes

    explicit LlmNextSuggester(
        size_t max_cache_entries = kDefaultMaxCacheEntries,
        int64_t cache_ttl_ms = kDefaultCacheTtlMs,
        int circuit_strikes = kDefaultCircuitStrikes,
        int64_t circuit_cooldown_ms = kDefaultCircuitCooldownMs);
    ~LlmNextSuggester();

    LlmNextSuggester(const LlmNextSuggester &) = delete;
    LlmNextSuggester &operator=(const LlmNextSuggester &) = delete;

    void UpdateConfig(const LlmSuggestConfig &cfg);
    LlmSuggestConfig Config() const;

    void SetTransportForTesting(TransportFn fn);
    void SetClockForTesting(ClockFn fn);

    void ClearCache();
    void ResetCircuitBreaker();
    bool IsCircuitOpen() const;

    // Synchronous fetch (used by worker thread and deterministic unit tests).
    std::vector<std::string> FetchSuggestionsSync(
        std::string_view rolling_ctx,
        const CancelPredicate &should_cancel = {},
        size_t limit = 6,
        double *out_latency_ms = nullptr);

    // Schedules a debounced async suggestion fetch; supersedes any prior pending task.
    void RequestAsync(
        std::string rolling_ctx,
        uint64_t generation,
        int debounce_ms,
        SuggestionCallback callback,
        size_t limit = 6);

    // Immediately cancels any pending debounce or in-flight request.
    void Cancel();

    // Stops background worker thread cleanly.
    void Shutdown();

private:
    struct CacheEntry {
        std::string key;
        std::vector<std::string> suggestions;
        int64_t stored_at_ms = 0;
    };

    struct PendingTask {
        std::string rolling_ctx;
        uint64_t external_generation = 0;
        uint64_t internal_epoch = 0;
        size_t limit = 6;
        std::chrono::steady_clock::time_point due;
        SuggestionCallback callback;
    };

    int64_t NowMsLocked() const;
    std::optional<std::vector<std::string>> LookupCacheLocked(const std::string &key, int64_t now_ms);
    void PutCacheLocked(const std::string &key, const std::vector<std::string> &suggestions, int64_t now_ms);
    void RecordFailureLocked(int64_t now_ms);
    void RecordSuccessLocked();
    void EnsureWorkerStartedLocked();
    void WorkerLoop();

    static HttpResponse DefaultTransport(const HttpRequest &req, const CancelPredicate &should_cancel);

    const size_t max_cache_entries_;
    const int64_t cache_ttl_ms_;
    const int circuit_strikes_;
    const int64_t circuit_cooldown_ms_;

    mutable std::mutex mu_;
    LlmSuggestConfig cfg_;
    TransportFn transport_;
    ClockFn clock_fn_;

    std::list<CacheEntry> lru_list_;
    std::unordered_map<std::string, std::list<CacheEntry>::iterator> lru_map_;

    int consecutive_failures_ = 0;
    int64_t circuit_open_until_ms_ = 0;

    // Async worker state
    std::mutex worker_mu_;
    std::condition_variable worker_cv_;
    std::atomic<uint64_t> epoch_{0};
    bool worker_started_ = false;
    bool worker_stop_ = false;
    std::optional<PendingTask> pending_task_;
    std::thread worker_thread_;
};

} // namespace nexime::engine
