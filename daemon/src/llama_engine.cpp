#include "llama_engine.hpp"
#include "llama_engine_internal.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <iostream>
#include <malloc.h>
#include <unordered_set>

#ifndef LLAMA_BACKEND_DIR
#define LLAMA_BACKEND_DIR ""
#endif

namespace qwen_pinyin {

using detail::is_valid_utf8;
using detail::trim_ws;

template <typename ModelParams>
static void set_cpu_mmap(ModelParams &params) {
    if constexpr (requires { params.load_mode; }) {
        using LoadMode = decltype(params.load_mode);
        params.load_mode = LoadMode::LLAMA_LOAD_MODE_MMAP;
    } else {
        params.use_mmap = true;
        params.use_mlock = false;
    }
}

LlamaPinyinEngine::~LlamaPinyinEngine() {
    std::lock_guard<std::mutex> lock(mu_);
    initialized_ = false;
    unload_model_locked();
}

bool LlamaPinyinEngine::init(const EngineConfig &cfg) {
    std::lock_guard<std::mutex> lock(mu_);
    initialized_ = false;
    if (batch_ || ctx_ || model_) {
        unload_model_locked();
    }
    lru_.clear();
    py_tok_to_id_.clear();
    blocked_decode_tok_.clear();
    ctx_id_ = LLAMA_TOKEN_NULL;
    py_id_ = LLAMA_TOKEN_NULL;
    out_id_ = LLAMA_TOKEN_NULL;
    eos_id_ = LLAMA_TOKEN_NULL;
    scheme_quanpin_id_ = LLAMA_TOKEN_NULL;
    scheme_xiaohe_id_ = LLAMA_TOKEN_NULL;
    scheme_ziranma_id_ = LLAMA_TOKEN_NULL;
    scheme_microsoft_id_ = LLAMA_TOKEN_NULL;
    scheme_chiboard_id_ = LLAMA_TOKEN_NULL;

    cfg_ = cfg;
    if (!lex_.init(cfg_.lexicon_path, cfg_.typo_graph_path)) {
        return false;
    }

    static std::once_flag s_backend_once;
    std::call_once(s_backend_once, []() {
        llama_log_set(
            [](enum ggml_log_level level, const char *text, void *) {
                if (level >= GGML_LOG_LEVEL_ERROR && text) {
                    std::fputs(text, stderr);
                }
            },
            nullptr);

        llama_backend_init();
        if (std::strlen(LLAMA_BACKEND_DIR) > 0 && ggml_backend_reg_count() < 2) {
            ggml_backend_load_all_from_path(LLAMA_BACKEND_DIR);
        }
    });

    last_active_tp_ = std::chrono::steady_clock::now();
    if (!cfg_.lazy_load) {
        if (!load_model_locked()) {
            return false;
        }
        initialized_ = true;
        return true;
    }

    sleeping_.store(true, std::memory_order_release);
    initialized_ = true;
    std::cerr << "[LlamaPinyinEngine] Lazy-load ready (0 MB GPU GTT at boot; idle_sleep_sec="
              << cfg_.idle_sleep_sec << ")\n";
    return true;
}

bool LlamaPinyinEngine::load_model_locked() {
    if (model_ && ctx_ && batch_ && !sleeping_.load(std::memory_order_relaxed)) {
        return true;
    }
    if (batch_ || ctx_ || model_) {
        unload_model_locked();
    }

    llama_model_params mparams = llama_model_default_params();
    ggml_backend_dev_t cpu_only_devices[] = {nullptr};
    mparams.n_gpu_layers = cfg_.n_gpu_layers;
    mparams.use_extra_bufts = cfg_.n_gpu_layers != 0;
    if (cfg_.n_gpu_layers == 0) {
        mparams.devices = cpu_only_devices;
        set_cpu_mmap(mparams);
    }

    model_ = llama_model_load_from_file(cfg_.model_path.c_str(), mparams);
    if (!model_) {
        std::cerr << "[ERROR] Failed to load GGUF model: " << cfg_.model_path << "\n";
        return false;
    }
    vocab_ = llama_model_get_vocab(model_);
    n_vocab_ = vocab_ ? llama_vocab_n_tokens(vocab_) : 0;
    if (!vocab_ || n_vocab_ <= 0) {
        std::cerr << "[ERROR] Invalid GGUF vocabulary\n";
        unload_model_locked();
        return false;
    }

    const int32_t max_parallel = std::max<int32_t>(
        2, static_cast<int32_t>(llama_max_parallel_sequences()));
    const int32_t max_beams = std::max<int32_t>(1, cfg_.num_beams);
    n_seq_max_ = std::min<int32_t>(
        std::max<int32_t>(8, 1 + std::max<int32_t>(4, max_beams) + 2),
        max_parallel);

    const uint32_t eff_n_ctx = static_cast<uint32_t>(std::max(64, cfg_.n_ctx));
    const uint32_t eff_n_batch = std::min<uint32_t>(256, eff_n_ctx);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = eff_n_ctx;
    cparams.n_batch = eff_n_batch;
    cparams.n_ubatch = eff_n_batch;
    cparams.n_seq_max = static_cast<uint32_t>(n_seq_max_);
    cparams.n_outputs_max = std::max<uint32_t>(64, static_cast<uint32_t>(n_seq_max_));
    cparams.n_outputs_max_per_seq = std::min<uint32_t>(16, cparams.n_outputs_max);
    cparams.n_threads = std::max(1, cfg_.n_threads);
    cparams.n_threads_batch = std::max(1, cfg_.n_threads);
    cparams.kv_unified = true;
    cparams.no_perf = true;
    cparams.offload_kqv = (cfg_.n_gpu_layers > 0);
    cparams.type_k = GGML_TYPE_Q8_0;
    cparams.type_v = GGML_TYPE_Q8_0;

    ctx_ = llama_init_from_model(model_, cparams);
    if (!ctx_) {
        std::cerr << "[WARN] Q8_0 KV cache init returned nullptr; retrying once with F16 K/V\n";
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
        ctx_ = llama_init_from_model(model_, cparams);
    }
    if (!ctx_) {
        std::cerr << "[ERROR] Failed to init llama_context\n";
        unload_model_locked();
        return false;
    }
    n_seq_max_ = std::max<int32_t>(2, static_cast<int32_t>(llama_n_seq_max(ctx_)));

    batch_ = llama_batch_ext_init(ctx_);
    if (!batch_) {
        std::cerr << "[ERROR] Failed to allocate llama_batch_ext\n";
        unload_model_locked();
        return false;
    }

    if (blocked_decode_tok_.size() != static_cast<size_t>(n_vocab_) || py_tok_to_id_.empty()) {
        std::vector<bool> local_blocked(static_cast<size_t>(n_vocab_), false);
        std::unordered_map<std::string, llama_token> tok_map;
        for (llama_token tid = 0; tid < n_vocab_; ++tid) {
            const char *txt = llama_vocab_get_text(vocab_, tid);
            if (!txt) continue;
            std::string s(txt);
            if (s.rfind("<py:", 0) == 0 || s.rfind("<|", 0) == 0) {
                tok_map[s] = tid;
                local_blocked[static_cast<size_t>(tid)] = true;
            }
        }

        auto find_req = [&](const std::string &tok) -> llama_token {
            auto it = tok_map.find(tok);
            return it == tok_map.end() ? LLAMA_TOKEN_NULL : it->second;
        };
        auto valid_tok = [&](llama_token t) -> bool {
            return t != LLAMA_TOKEN_NULL && t >= 0 && t < n_vocab_;
        };

        llama_token local_ctx_id = find_req("<|ctx|>");
        llama_token local_py_id = find_req("<|py|>");
        llama_token local_out_id = find_req("<|out|>");
        llama_token local_eos_id = find_req("<|endoftext|>");
        if (!valid_tok(local_eos_id)) {
            local_eos_id = llama_vocab_eos(vocab_);
        }

        // Optional v2/v3 scheme & mode control tokens (null on legacy v1 GGUFs for 100% backwards compat)
        llama_token local_sc_qp = find_req("<|scheme:quanpin|>");
        llama_token local_sc_xh = find_req("<|scheme:xiaohe|>");
        llama_token local_sc_zrm = find_req("<|scheme:ziranma|>");
        llama_token local_sc_ms = find_req("<|scheme:microsoft|>");
        llama_token local_sc_cb = find_req("<|scheme:chiboard|>");
        if (!valid_tok(local_sc_qp)) local_sc_qp = LLAMA_TOKEN_NULL;
        if (!valid_tok(local_sc_xh)) local_sc_xh = LLAMA_TOKEN_NULL;
        if (!valid_tok(local_sc_zrm)) local_sc_zrm = LLAMA_TOKEN_NULL;
        if (!valid_tok(local_sc_ms)) local_sc_ms = LLAMA_TOKEN_NULL;
        if (!valid_tok(local_sc_cb)) local_sc_cb = LLAMA_TOKEN_NULL;

        if (!valid_tok(local_ctx_id) || !valid_tok(local_py_id) ||
            !valid_tok(local_out_id) || !valid_tok(local_eos_id)) {
            std::cerr << "[ERROR] Missing special tokens in GGUF vocab: "
                      << "ctx=" << local_ctx_id << " py=" << local_py_id
                      << " out=" << local_out_id << " eos=" << local_eos_id << "\n";
            unload_model_locked();
            return false;
        }
        // EOS is allowed during generation!
        local_blocked[static_cast<size_t>(local_eos_id)] = false;

        std::unordered_map<std::string, llama_token> local_py_map;
        local_py_map.reserve(lex_.syllable_set().size() + 32);
        for (const auto &syl : lex_.syllable_set()) {
            std::string key = "<py:" + syl + ">";
            llama_token tid = find_req(key);
            if (!valid_tok(tid)) {
                std::cerr << "[ERROR] Missing syllable token in GGUF: " << key << "\n";
                unload_model_locked();
                return false;
            }
            local_py_map[key] = tid;
        }
        for (char c = 'a'; c <= 'z'; ++c) {
            std::string key = std::string("<py:") + c + ">";
            llama_token tid = find_req(key);
            if (!valid_tok(tid)) {
                std::cerr << "[ERROR] Missing letter token in GGUF: " << key << "\n";
                unload_model_locked();
                return false;
            }
            local_py_map[key] = tid;
        }

        ctx_id_ = local_ctx_id;
        py_id_ = local_py_id;
        out_id_ = local_out_id;
        eos_id_ = local_eos_id;
        scheme_quanpin_id_ = local_sc_qp;
        scheme_xiaohe_id_ = local_sc_xh;
        scheme_ziranma_id_ = local_sc_zrm;
        scheme_microsoft_id_ = local_sc_ms;
        scheme_chiboard_id_ = local_sc_cb;
        blocked_decode_tok_.swap(local_blocked);
        py_tok_to_id_.swap(local_py_map);
    }

    cached_prompt_ids_.clear();
    sleeping_.store(false, std::memory_order_release);
    last_active_tp_ = std::chrono::steady_clock::now();

    std::cerr << "[LlamaPinyinEngine] Loaded GGUF vocab=" << n_vocab_
              << " special=(" << ctx_id_ << "," << py_id_ << "," << out_id_
              << ") schemes=(" << scheme_quanpin_id_ << "," << scheme_xiaohe_id_
              << "," << scheme_ziranma_id_ << "," << scheme_microsoft_id_
              << "," << scheme_chiboard_id_
              << ") eos=" << eos_id_
              << " py_tokens=" << py_tok_to_id_.size()
              << " ngl=" << cfg_.n_gpu_layers
              << " threads=" << cfg_.n_threads
              << " n_ctx=" << cfg_.n_ctx
              << " beams=" << cfg_.num_beams << "\n";
    return true;
}

void LlamaPinyinEngine::unload_model_locked() {
    if (batch_) {
        llama_batch_ext_free(batch_);
        batch_ = nullptr;
    }
    if (ctx_) {
        llama_free(ctx_);
        ctx_ = nullptr;
    }
    if (model_) {
        llama_model_free(model_);
        model_ = nullptr;
    }
    vocab_ = nullptr;
    cached_prompt_ids_.clear();
    lex_.release_memory();
    malloc_trim(0);
    sleeping_.store(true, std::memory_order_release);
}

void LlamaPinyinEngine::update_gpu_layers_locked(std::optional<int> gpu_layers) {
    if (!gpu_layers || *gpu_layers == cfg_.n_gpu_layers) return;
    if (!sleeping_.load(std::memory_order_relaxed)) unload_model_locked();
    lru_.clear();
    cfg_.n_gpu_layers = *gpu_layers;
}

bool LlamaPinyinEngine::wakeup(std::optional<int> gpu_layers) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!initialized_) {
        return false;
    }
    update_gpu_layers_locked(gpu_layers);
    last_active_tp_ = std::chrono::steady_clock::now();
    if (sleeping_.load(std::memory_order_relaxed)) {
        if (!load_model_locked()) {
            return false;
        }
    }
    return model_ != nullptr && ctx_ != nullptr && batch_ != nullptr;
}

bool LlamaPinyinEngine::sleep_now() {
    std::lock_guard<std::mutex> lock(mu_);
    if (!initialized_) {
        return false;
    }
    if (!sleeping_.load(std::memory_order_relaxed)) {
        unload_model_locked();
        return true;
    }
    return false;
}

bool LlamaPinyinEngine::maybe_hibernate_idle() {
    std::unique_lock<std::mutex> lk(mu_, std::try_to_lock);
    if (!lk.owns_lock() || !initialized_) {
        return false;
    }
    if (!sleeping_.load(std::memory_order_relaxed) && cfg_.idle_sleep_sec > 0) {
        const auto now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::seconds>(now - last_active_tp_).count() >=
            cfg_.idle_sleep_sec) {
            unload_model_locked();
            std::cerr << "[qwen-pinyin-daemon] Hibernated after idle timeout (0 MB VRAM)\n";
            return true;
        }
    }
    return false;
}

void LlamaPinyinEngine::clear_caches() {
    std::lock_guard<std::mutex> lock(mu_);
    lru_.clear();
    cached_prompt_ids_.clear();
    if (ctx_) {
        llama_memory_clear(llama_get_memory(ctx_), false);
    }
}

PredictResult LlamaPinyinEngine::predict(const PredictOptions &opts) {
    const auto is_cancelled = [&]() -> bool {
        return static_cast<bool>(opts.should_cancel) && opts.should_cancel();
    };
    if (is_cancelled()) {
        PredictResult cancelled;
        cancelled.error = "cancelled";
        return cancelled;
    }

    std::lock_guard<std::mutex> lock(mu_);
    PredictResult res;
    if (!initialized_) {
        res.error = "Engine not initialized";
        return res;
    }
    if (is_cancelled()) {
        res.error = "cancelled";
        return res;
    }

    // Segment before touching idle timer or waking hibernated model
    const bool is_chiboard = (opts.scheme == "chiboard");
    auto seg_tokens = is_chiboard
                          ? segment_chiboard_keys(opts.py_raw)
                          : segment_pinyin(opts.py_raw, lex_.syllable_set());
    res.segments = seg_tokens;
    if (seg_tokens.empty()) {
        res.ok = true;
        return res;
    }
    update_gpu_layers_locked(opts.gpu_layers);

    last_active_tp_ = std::chrono::steady_clock::now();
    struct ActiveTouch {
        std::chrono::steady_clock::time_point &tp;
        ~ActiveTouch() { tp = std::chrono::steady_clock::now(); }
    } active_touch{last_active_tp_};

    if (sleeping_.load(std::memory_order_relaxed)) {
        if (!load_model_locked()) {
            return {false, {}, {}, 0.0, "Failed to wake model"};
        }
    }
    if (!ctx_ || !vocab_ || !batch_) {
        res.error = "Engine not initialized";
        return res;
    }

    // Check exact LRU cache
    std::string cache_key =
        opts.scheme + "\x1f" + opts.ctx + "\x1f" + opts.py_raw + "\x1f" +
        std::to_string(opts.top_k) + "|" +
        (opts.use_hybrid ? "1" : "0") + "|" +
        (opts.typo_tolerant ? "1" : "0") + "|" +
        std::to_string(static_cast<int>(std::llround(opts.typo_penalty_scale * 100.0)));
    if (!opts.hint_candidates.empty()) {
        cache_key.push_back('\x1f');
        for (size_t i = 0; i < opts.hint_candidates.size(); ++i) {
            if (i > 0) cache_key.push_back('\x1e');
            cache_key += opts.hint_candidates[i];
        }
    }
    for (auto it = lru_.begin(); it != lru_.end(); ++it) {
        if (it->key == cache_key) {
            PredictResult cached = it->res;
            cached.latency_ms = 0.01;
            lru_.splice(lru_.begin(), lru_, it);
            return cached;
        }
    }

    const auto t0 = std::chrono::steady_clock::now();

    auto prompt_ids = build_prompt_ids(opts.ctx, seg_tokens, opts.scheme);
    std::vector<float> first_logits;
    if (!eval_prompt_with_kv_reuse(prompt_ids, first_logits)) {
        res.error = "Failed prompt evaluation";
        return res;
    }
    if (is_cancelled()) {
        res.error = "cancelled";
        return res;
    }

    const int top_k = std::max(1, std::min(opts.top_k, 12));
    const int ctx_headroom =
        static_cast<int>(llama_n_ctx(ctx_)) - static_cast<int>(prompt_ids.size());
    const int desired_max_new = is_chiboard
                                    ? std::max(56, cfg_.max_new_tokens)
                                    : std::max(1, cfg_.max_new_tokens);
    const int len_bound = is_chiboard
                              ? std::max(10, static_cast<int>(seg_tokens.size()) + 8)
                              : std::max(6, static_cast<int>(seg_tokens.size()) * 2 + 2);
    const int max_steps = std::max(1, std::min({desired_max_new, len_bound, ctx_headroom}));
    int num_beams = is_chiboard
                        ? std::min(std::max(1, cfg_.num_beams), std::max(2, top_k))
                        : std::min(std::max(1, cfg_.num_beams), std::max(4, top_k + 1));

    if (!opts.use_hybrid || is_chiboard) {
        bool beam_ok = true;
        auto beams = run_beam_search(prompt_ids, first_logits,
                                     num_beams, top_k, max_steps,
                                     opts.should_cancel, beam_ok);
        if (is_cancelled()) {
            res.error = "cancelled";
            return res;
        }
        if (!beam_ok) {
            res.error = "Failed beam decode";
            return res;
        }
        for (size_t i = 0; i < beams.size() && static_cast<int>(i) < top_k; ++i) {
            res.candidates.push_back(beams[i].first);
        }
        res.ok = true;
        res.latency_ms =
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0)
                .count();
        lru_.push_front({cache_key, res});
        if (lru_.size() > kMaxCacheEntries) lru_.pop_back();
        return res;
    }

    // Stage 1: LLM Beam Recall
    bool beam_ok = true;
    auto beam_pairs = run_beam_search(prompt_ids, first_logits,
                                      num_beams, num_beams, max_steps,
                                      opts.should_cancel, beam_ok);
    if (is_cancelled()) {
        res.error = "cancelled";
        return res;
    }
    if (!beam_ok) {
        res.error = "Failed beam decode";
        return res;
    }
    std::vector<std::string> beam_cands;
    std::unordered_map<std::string, double> beam_lp_map;
    for (const auto &[w, lp] : beam_pairs) {
        beam_cands.push_back(w);
        beam_lp_map[w] = lp;
    }

    // Stage 2: SQLite Lexicon Recall
    auto lex_recalls = lex_.recall(opts.py_raw, seg_tokens, 20);
    std::unordered_map<std::string, RecallItem> lex_map;
    for (const auto &it : lex_recalls) {
        lex_map[it.word] = it;
    }
    ParsedPinyin pp = parse_py_input(opts.py_raw);

    // Stage 3: Phonetic Consistency Filter + Sub-span Proper-Noun Boost + Hint Ingestion
    struct PoolMeta {
        double boost = 0.0;
        double fuzzy_pen = 0.0;
        double abbrev_pen = 0.0;
        double typo_cost = 0.0;
        double net() const { return boost - fuzzy_pen - abbrev_pen - typo_cost; }
    };
    std::unordered_map<std::string, PoolMeta> pool_meta;
    const double long_typo_extra = (seg_tokens.size() >= 4 ? 0.6 : 0.0);

    auto compute_exact_or_subspan_boost = [&](const std::string &cand) -> double {
        double b = lex_.lookup_exact_boost(cand, pp.py_clean);
        if (b == 0.0) {
            b = lex_.lookup_subspan_boost(cand, seg_tokens);
        }
        return b;
    };

    for (const auto &c : beam_cands) {
        auto exact_m = lex_.match_pinyin_to_hanzi(c, opts.py_raw);
        if (exact_m.matched) {
            double exact_b = compute_exact_or_subspan_boost(c);
            double lex_b = 0.0;
            auto lit = lex_map.find(c);
            if (lit != lex_map.end() && lit->second.fuzzy_penalty == 0.0) {
                lex_b = lit->second.boost;
            }
            pool_meta[c] = {std::max(exact_b, lex_b), 0.0,
                            1.2 * exact_m.n_abbrevs, 0.0};
        } else if (opts.typo_tolerant) {
            auto typo_m = lex_.match_pinyin_to_hanzi_typo(c, opts.py_raw, 2, opts.scheme);
            if (typo_m.matched) {
                pool_meta[c] = {0.0, 0.0, 1.2 * typo_m.n_abbrevs,
                                (typo_m.typo_cost + long_typo_extra) *
                                    opts.typo_penalty_scale};
            } else if (auto lit = lex_map.find(c); lit != lex_map.end()) {
                pool_meta[c] = {lit->second.boost, lit->second.fuzzy_penalty,
                                1.2 * lit->second.n_abbrevs, 0.0};
            }
        } else if (auto lit = lex_map.find(c); lit != lex_map.end()) {
            pool_meta[c] = {lit->second.boost, lit->second.fuzzy_penalty,
                            1.2 * lit->second.n_abbrevs, 0.0};
        }
    }

    // Ingest optional hint_candidates (e.g. from @nexime/core sentence_dag / user_dict)
    std::vector<std::string> hint_keep;
    std::unordered_set<std::string> hint_seen;
    for (const auto &raw_h : opts.hint_candidates) {
        std::string h = trim_ws(raw_h);
        if (h.empty() || !is_valid_utf8(h) || !hint_seen.insert(h).second) {
            continue;
        }
        if (pool_meta.count(h)) {
            hint_keep.push_back(h);
            continue;
        }
        auto exact_m = lex_.match_pinyin_to_hanzi(h, opts.py_raw);
        if (exact_m.matched) {
            double exact_b = compute_exact_or_subspan_boost(h);
            double lex_b = 0.0;
            auto lit = lex_map.find(h);
            if (lit != lex_map.end() && lit->second.fuzzy_penalty == 0.0) {
                lex_b = lit->second.boost;
            }
            pool_meta[h] = {std::max(exact_b, lex_b), 0.0,
                            1.2 * exact_m.n_abbrevs, 0.0};
            hint_keep.push_back(h);
        } else if (opts.typo_tolerant) {
            double fpen = 0.0;
            if (lex_.match_pinyin_to_hanzi_fuzzy(h, opts.py_raw, fpen)) {
                double sub_b = lex_.lookup_subspan_boost(h, seg_tokens);
                pool_meta[h] = {sub_b, fpen, 0.0, 0.0};
                hint_keep.push_back(h);
            } else {
                auto typo_m = lex_.match_pinyin_to_hanzi_typo(h, opts.py_raw, 2, opts.scheme);
                if (typo_m.matched) {
                    pool_meta[h] = {0.0, 0.0, 1.2 * typo_m.n_abbrevs,
                                    (typo_m.typo_cost + long_typo_extra) *
                                        opts.typo_penalty_scale};
                    hint_keep.push_back(h);
                }
            }
        }
    }

    for (const auto &it : lex_recalls) {
        if (!pool_meta.count(it.word) && is_valid_utf8(it.word)) {
            double boost = it.boost;
            if (it.fuzzy_penalty == 0.0 && boost == 0.0) {
                boost = lex_.lookup_subspan_boost(it.word, seg_tokens);
            }
            pool_meta[it.word] = {boost, it.fuzzy_penalty,
                                  1.2 * it.n_abbrevs, 0.0};
        }
    }

    if (pool_meta.empty()) {
        for (size_t i = 0; i < beam_cands.size() && static_cast<int>(i) < top_k; ++i) {
            res.candidates.push_back(beam_cands[i]);
        }
        res.ok = true;
        res.latency_ms =
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0)
                .count();
        return res;
    }

    std::vector<std::string> beam_keep;
    std::unordered_set<std::string> included_set;
    for (const auto &c : beam_cands) {
        if (pool_meta.count(c) && included_set.insert(c).second) {
            beam_keep.push_back(c);
        }
    }
    for (const auto &h : hint_keep) {
        if (pool_meta.count(h) && included_set.insert(h).second) {
            beam_keep.push_back(h);
        }
    }
    std::vector<std::string> lex_extra;
    for (const auto &[w, _] : pool_meta) {
        if (!included_set.count(w)) {
            lex_extra.push_back(w);
        }
    }
    std::sort(lex_extra.begin(), lex_extra.end(), [&](const std::string &a, const std::string &b) {
        return pool_meta[a].net() > pool_meta[b].net();
    });

    std::vector<std::string> cand_list = beam_keep;
    for (const auto &w : lex_extra) {
        if (cand_list.size() >= 24) break;
        cand_list.push_back(w);
    }

    if (cand_list.size() == 1) {
        res.candidates = cand_list;
        res.ok = true;
        res.latency_ms =
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0)
                .count();
        lru_.push_front({cache_key, res});
        if (lru_.size() > kMaxCacheEntries) lru_.pop_back();
        return res;
    }

    // Stage 4: Score only candidates that don't already have exact beam logprobs
    if (is_cancelled()) {
        res.error = "cancelled";
        return res;
    }
    std::vector<std::string> need_score;
    for (const auto &c : cand_list) {
        if (!beam_lp_map.count(c)) {
            need_score.push_back(c);
        }
    }
    bool score_ok = true;
    auto scored_extra = score_candidates_batched(
        prompt_ids, first_logits, need_score, opts.should_cancel, score_ok);
    if (is_cancelled()) {
        res.error = "cancelled";
        return res;
    }
    if (!score_ok) {
        res.error = "Failed candidate scoring";
        return res;
    }
    std::unordered_map<std::string, double> lm_scores = beam_lp_map;
    for (size_t i = 0; i < need_score.size(); ++i) {
        lm_scores[need_score[i]] = scored_extra[i];
    }

    struct RankedCand {
        double score;
        std::string text;
        bool is_typo;
        std::string prefix2;
    };
    std::vector<RankedCand> ranked;
    ranked.reserve(cand_list.size());
    int n_exact_avail = 0;
    for (const auto &c : cand_list) {
        const auto &meta = pool_meta[c];
        double total = lm_scores[c] + meta.net();
        bool is_typo = (meta.typo_cost > 0.0);
        if (!is_typo) {
            ++n_exact_avail;
        }
        std::string pref2;
        auto chars = split_utf8_chars(c);
        if (chars.size() >= 4) {
            pref2 = chars[0] + chars[1];
        }
        ranked.push_back({total, c, is_typo, std::move(pref2)});
    }
    std::sort(ranked.begin(), ranked.end(), [](const RankedCand &a, const RankedCand &b) {
        return a.score > b.score;
    });

    // Typo-tolerant quota + 2-char prefix diversity selection
    const int max_typo_pass1 =
        (n_exact_avail >= 2)
            ? (seg_tokens.size() >= 4 ? 1 : std::min(2, std::max(1, top_k / 2)))
            : (n_exact_avail == 1 ? std::min(2, std::max(1, top_k - 1)) : top_k);
    const int max_typo_total =
        (n_exact_avail >= 1) ? std::min(2, std::max(1, top_k - 1)) : top_k;

    std::vector<bool> picked(ranked.size(), false);
    std::unordered_map<std::string, int> prefix2_counts;
    int typo_selected = 0;

    // Pass 1: respect typo quota and at most 1 per 2-char prefix for >=4-char sentences
    for (size_t i = 0;
         i < ranked.size() && static_cast<int>(res.candidates.size()) < top_k;
         ++i) {
        const auto &rc = ranked[i];
        if (rc.is_typo && typo_selected >= max_typo_pass1) {
            continue;
        }
        if (!rc.prefix2.empty() && prefix2_counts[rc.prefix2] >= 1) {
            continue;
        }
        picked[i] = true;
        res.candidates.push_back(rc.text);
        if (rc.is_typo) {
            ++typo_selected;
        }
        if (!rc.prefix2.empty()) {
            ++prefix2_counts[rc.prefix2];
        }
    }

    // Pass 2a: backfill exact-reading candidates (allowing up to 2 per prefix2)
    for (size_t i = 0;
         i < ranked.size() && static_cast<int>(res.candidates.size()) < top_k;
         ++i) {
        if (picked[i] || ranked[i].is_typo) continue;
        if (!ranked[i].prefix2.empty() && prefix2_counts[ranked[i].prefix2] >= 2) {
            continue;
        }
        picked[i] = true;
        res.candidates.push_back(ranked[i].text);
        if (!ranked[i].prefix2.empty()) {
            ++prefix2_counts[ranked[i].prefix2];
        }
    }

    // Pass 2b: backfill remaining exact-reading candidates
    for (size_t i = 0;
         i < ranked.size() && static_cast<int>(res.candidates.size()) < top_k;
         ++i) {
        if (picked[i] || ranked[i].is_typo) continue;
        picked[i] = true;
        res.candidates.push_back(ranked[i].text);
    }

    // Pass 2c: backfill typo-mutated candidates up to max_typo_total (never flooding exact outputs)
    for (size_t i = 0;
         i < ranked.size() && static_cast<int>(res.candidates.size()) < top_k;
         ++i) {
        if (picked[i]) continue;
        if (ranked[i].is_typo && typo_selected >= max_typo_total) {
            continue;
        }
        picked[i] = true;
        res.candidates.push_back(ranked[i].text);
        if (ranked[i].is_typo) {
            ++typo_selected;
        }
    }
    res.ok = true;
    res.latency_ms =
        std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0)
            .count();

    lru_.push_front({cache_key, res});
    if (lru_.size() > kMaxCacheEntries) lru_.pop_back();
    return res;
}

} // namespace qwen_pinyin
