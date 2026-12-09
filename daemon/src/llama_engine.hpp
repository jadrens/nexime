#pragma once

#include "lexicon_db.hpp"

#include <llama.h>
#include <atomic>
#include <chrono>
#include <functional>
#include <list>
#include <mutex>
#include <optional>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace qwen_pinyin {

struct EngineConfig {
    std::string model_path;
    std::string lexicon_path;
    std::string typo_graph_path;
    int n_threads = 3;
    int n_gpu_layers = 0;
    int num_beams = 4;
    int max_new_tokens = 24;
    int n_ctx = 384;
    int idle_sleep_sec = 120;
    bool lazy_load = false;
};

struct PredictOptions {
    std::string ctx;
    std::string py_raw;
    int top_k = 5;
    bool use_hybrid = true;
    bool typo_tolerant = true;
    double typo_penalty_scale = 1.0;
    std::function<bool()> should_cancel;
    std::vector<std::string> hint_candidates;
    std::string scheme = "quanpin";
    std::optional<int> gpu_layers;
};

struct PredictResult {
    bool ok = false;
    std::vector<std::string> candidates;
    std::vector<std::string> segments;
    double latency_ms = 0.0;
    std::string error;
};

class LlamaPinyinEngine {
public:
    LlamaPinyinEngine() = default;
    ~LlamaPinyinEngine();

    LlamaPinyinEngine(const LlamaPinyinEngine &) = delete;
    LlamaPinyinEngine &operator=(const LlamaPinyinEngine &) = delete;

    bool init(const EngineConfig &cfg);
    PredictResult predict(const PredictOptions &opts);
    void clear_caches();
    bool wakeup(std::optional<int> gpu_layers = std::nullopt);
    bool sleep_now();
    bool maybe_hibernate_idle();
    bool is_sleeping() const { return sleeping_.load(std::memory_order_acquire); }

    const LexiconDB &lexicon() const { return lex_; }

private:
    bool load_model_locked();
    void unload_model_locked();
    void update_gpu_layers_locked(std::optional<int> gpu_layers);

    std::vector<llama_token> tokenize_plain(const std::string &text) const;
    std::string detokenize_plain(const std::vector<llama_token> &toks) const;
    llama_token resolve_scheme_token(const std::string &scheme) const;
    std::vector<llama_token> build_prompt_ids(
        const std::string &ctx, const std::vector<std::string> &seg_tokens,
        const std::string &scheme) const;

    bool eval_prompt_with_kv_reuse(const std::vector<llama_token> &prompt_ids,
                                   std::vector<float> &out_last_logits);

    std::vector<std::pair<std::string, double>>
    run_beam_search(const std::vector<llama_token> &prompt_ids,
                    const std::vector<float> &first_logits,
                    int num_beams, int min_keep_finished,
                    int max_steps,
                    const std::function<bool()> &should_cancel,
                    bool &out_ok);

    std::vector<double>
    score_candidates_batched(const std::vector<llama_token> &prompt_ids,
                             const std::vector<float> &first_logits,
                             const std::vector<std::string> &candidates,
                             const std::function<bool()> &should_cancel,
                             bool &out_ok);

    EngineConfig cfg_;
    LexiconDB lex_;
    bool initialized_ = false;

    llama_model *model_ = nullptr;
    llama_context *ctx_ = nullptr;
    const llama_vocab *vocab_ = nullptr;
    llama_batch_ext *batch_ = nullptr;
    int32_t n_vocab_ = 0;
    int32_t n_seq_max_ = 8;

    std::atomic<bool> sleeping_{true};
    std::chrono::steady_clock::time_point last_active_tp_{};

    llama_token ctx_id_ = LLAMA_TOKEN_NULL;
    llama_token py_id_ = LLAMA_TOKEN_NULL;
    llama_token out_id_ = LLAMA_TOKEN_NULL;
    llama_token eos_id_ = LLAMA_TOKEN_NULL;
    llama_token scheme_quanpin_id_ = LLAMA_TOKEN_NULL;
    llama_token scheme_xiaohe_id_ = LLAMA_TOKEN_NULL;
    llama_token scheme_ziranma_id_ = LLAMA_TOKEN_NULL;
    llama_token scheme_microsoft_id_ = LLAMA_TOKEN_NULL;
    llama_token scheme_chiboard_id_ = LLAMA_TOKEN_NULL;
    std::unordered_map<std::string, llama_token> py_tok_to_id_;
    std::vector<bool> blocked_decode_tok_;

    std::vector<llama_token> cached_prompt_ids_;

    // Small exact query LRU cache (keeps repeated/unchanged keystrokes instant)
    struct CacheEntry {
        std::string key;
        PredictResult res;
    };
    std::list<CacheEntry> lru_;
    static constexpr size_t kMaxCacheEntries = 32;

    std::mutex mu_;
};

} // namespace qwen_pinyin
