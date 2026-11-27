#include "llama_engine.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <iostream>
#include <limits>
#include <malloc.h>
#include <queue>
#include <unordered_set>

#ifndef LLAMA_BACKEND_DIR
#define LLAMA_BACKEND_DIR ""
#endif

namespace qwen_pinyin {

namespace {

float compute_logsumexp(const float *logits, int32_t n) {
    float max_v = -std::numeric_limits<float>::infinity();
    for (int32_t i = 0; i < n; ++i) {
        if (logits[i] > max_v) {
            max_v = logits[i];
        }
    }
    double sum = 0.0;
    for (int32_t i = 0; i < n; ++i) {
        sum += std::exp(static_cast<double>(logits[i] - max_v));
    }
    return max_v + static_cast<float>(std::log(sum));
}

struct TokLogit {
    llama_token id;
    float val;
    bool operator>(const TokLogit &o) const { return val > o.val; }
};

std::vector<std::pair<llama_token, float>>
top_k_logprobs(const float *logits, int32_t n_vocab, float lse, int k,
               const std::vector<bool> &blocked, bool disallow_tok,
               llama_token disallowed) {
    // Min-heap of size k
    std::priority_queue<TokLogit, std::vector<TokLogit>, std::greater<TokLogit>> pq;
    for (llama_token tid = 0; tid < n_vocab; ++tid) {
        if (blocked[tid]) continue;
        if (disallow_tok && tid == disallowed) continue;
        float v = logits[tid];
        if (static_cast<int>(pq.size()) < k) {
            pq.push({tid, v});
        } else if (v > pq.top().val) {
            pq.pop();
            pq.push({tid, v});
        }
    }
    std::vector<std::pair<llama_token, float>> res;
    res.reserve(pq.size());
    while (!pq.empty()) {
        auto top = pq.top();
        pq.pop();
        res.emplace_back(top.id, top.val - lse);
    }
    std::reverse(res.begin(), res.end());
    return res;
}

std::string trim_ws(const std::string &s) {
    size_t a = 0;
    while (a < s.size() && (s[a] == ' ' || s[a] == '\t' || s[a] == '\n' || s[a] == '\r')) {
        ++a;
    }
    size_t b = s.size();
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\n' || s[b - 1] == '\r')) {
        --b;
    }
    return s.substr(a, b - a);
}

bool is_valid_utf8(const std::string &s) {
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const unsigned char b0 = static_cast<unsigned char>(s[i]);
        if (b0 < 0x80) {
            i += 1;
        } else if (b0 >= 0xC2 && b0 <= 0xDF) {
            if (i + 1 >= n) return false;
            const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
            if ((b1 & 0xC0) != 0x80) return false;
            i += 2;
        } else if (b0 >= 0xE0 && b0 <= 0xEF) {
            if (i + 2 >= n) return false;
            const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
            const unsigned char b2 = static_cast<unsigned char>(s[i + 2]);
            if (b0 == 0xE0 && (b1 < 0xA0 || b1 > 0xBF)) return false;
            if (b0 == 0xED && (b1 < 0x80 || b1 > 0x9F)) return false;
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) return false;
            i += 3;
        } else if (b0 >= 0xF0 && b0 <= 0xF4) {
            if (i + 3 >= n) return false;
            const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
            const unsigned char b2 = static_cast<unsigned char>(s[i + 2]);
            const unsigned char b3 = static_cast<unsigned char>(s[i + 3]);
            if (b0 == 0xF0 && (b1 < 0x90 || b1 > 0xBF)) return false;
            if (b0 == 0xF4 && (b1 < 0x80 || b1 > 0x8F)) return false;
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) {
                return false;
            }
            i += 4;
        } else {
            return false;
        }
    }
    return true;
}

} // namespace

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
    mparams.n_gpu_layers = cfg_.n_gpu_layers;
    mparams.use_extra_bufts = true;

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
        blocked_decode_tok_.swap(local_blocked);
        py_tok_to_id_.swap(local_py_map);
    }

    cached_prompt_ids_.clear();
    sleeping_.store(false, std::memory_order_release);
    last_active_tp_ = std::chrono::steady_clock::now();

    std::cerr << "[LlamaPinyinEngine] Loaded GGUF vocab=" << n_vocab_
              << " special=(" << ctx_id_ << "," << py_id_ << "," << out_id_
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

bool LlamaPinyinEngine::wakeup() {
    std::lock_guard<std::mutex> lock(mu_);
    if (!initialized_) {
        return false;
    }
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

std::vector<llama_token>
LlamaPinyinEngine::tokenize_plain(const std::string &text) const {
    if (text.empty() || !vocab_) return {};
    int32_t est = -llama_tokenize(vocab_, text.data(), static_cast<int32_t>(text.size()),
                                  nullptr, 0, false, false);
    if (est <= 0) return {};
    std::vector<llama_token> toks(static_cast<size_t>(est));
    int32_t n = llama_tokenize(vocab_, text.data(), static_cast<int32_t>(text.size()),
                               toks.data(), est, false, false);
    if (n < 0) return {};
    toks.resize(static_cast<size_t>(n));
    return toks;
}

std::string
LlamaPinyinEngine::detokenize_plain(const std::vector<llama_token> &toks) const {
    if (toks.empty() || !vocab_) return {};
    int32_t cap = static_cast<int32_t>(toks.size()) * 16 + 32;
    std::string out(static_cast<size_t>(cap), '\0');
    int32_t n = llama_detokenize(vocab_, toks.data(), static_cast<int32_t>(toks.size()),
                                 out.data(), cap, false, false);
    if (n < 0) {
        cap = -n + 8;
        out.resize(static_cast<size_t>(cap));
        n = llama_detokenize(vocab_, toks.data(), static_cast<int32_t>(toks.size()),
                             out.data(), cap, false, false);
    }
    if (n <= 0) return {};
    out.resize(static_cast<size_t>(n));
    return out;
}

std::vector<llama_token> LlamaPinyinEngine::build_prompt_ids(
    const std::string &ctx, const std::vector<std::string> &seg_tokens) const {
    std::vector<llama_token> py_ids;
    py_ids.reserve(seg_tokens.size() + 4);
    for (const auto &tok : seg_tokens) {
        auto it = py_tok_to_id_.find(tok);
        if (it != py_tok_to_id_.end()) {
            py_ids.push_back(it->second);
        } else if (tok.size() > 5 && tok.rfind("<py:", 0) == 0 && tok.back() == '>') {
            // Decompose unmatched <py:...> tokens (such as <py:zh|ch|sh>) into single-letter <py:x> IDs
            for (size_t k = 4; k + 1 < tok.size(); ++k) {
                char c = tok[k];
                if (c >= 'A' && c <= 'Z') {
                    c = static_cast<char>(c - 'A' + 'a');
                }
                std::string single_key = std::string("<py:") + c + ">";
                auto sit = py_tok_to_id_.find(single_key);
                if (sit != py_tok_to_id_.end()) {
                    py_ids.push_back(sit->second);
                } else {
                    std::string one(1, tok[k]);
                    auto plain = tokenize_plain(one);
                    py_ids.insert(py_ids.end(), plain.begin(), plain.end());
                }
            }
        } else {
            auto plain = tokenize_plain(tok);
            py_ids.insert(py_ids.end(), plain.begin(), plain.end());
        }
    }

    auto ctx_ids = tokenize_plain(ctx);
    const size_t actual_n_ctx =
        ctx_ ? static_cast<size_t>(llama_n_ctx(ctx_))
             : static_cast<size_t>(std::max(64, cfg_.n_ctx));
    const size_t reserve_gen =
        3 + static_cast<size_t>(std::max(16, std::max(1, cfg_.max_new_tokens))) + 4;
    const size_t max_prompt_body =
        (actual_n_ctx > reserve_gen)
            ? (actual_n_ctx - reserve_gen)
            : (actual_n_ctx > 4 ? actual_n_ctx - 4 : 1);
    const size_t total_budget = std::min<size_t>(200, max_prompt_body);
    if (py_ids.size() > total_budget) {
        py_ids.resize(total_budget);
    }

    const size_t ctx_budget =
        (py_ids.size() < total_budget)
            ? std::min<size_t>(96, total_budget - py_ids.size())
            : 0;
    if (ctx_ids.size() > ctx_budget) {
        if (ctx_budget == 0) {
            ctx_ids.clear();
        } else {
            ctx_ids.erase(ctx_ids.begin(),
                          ctx_ids.end() - static_cast<ptrdiff_t>(ctx_budget));
            // Drop up to 3 leading byte-fallback BPE tokens if slicing split a multi-byte UTF-8 char
            for (int guard = 0; guard < 3 && !ctx_ids.empty(); ++guard) {
                std::string detok = detokenize_plain(ctx_ids);
                if (detok.empty() ||
                    (static_cast<unsigned char>(detok[0]) & 0xC0) != 0x80) {
                    break;
                }
                ctx_ids.erase(ctx_ids.begin());
            }
        }
    }

    std::vector<llama_token> prompt;
    prompt.reserve(3 + ctx_ids.size() + py_ids.size());
    prompt.push_back(ctx_id_);
    prompt.insert(prompt.end(), ctx_ids.begin(), ctx_ids.end());
    prompt.push_back(py_id_);
    prompt.insert(prompt.end(), py_ids.begin(), py_ids.end());
    prompt.push_back(out_id_);
    return prompt;
}

bool LlamaPinyinEngine::eval_prompt_with_kv_reuse(
    const std::vector<llama_token> &prompt_ids,
    std::vector<float> &out_last_logits) {
    const size_t P = prompt_ids.size();
    const size_t max_ctx = ctx_ ? static_cast<size_t>(llama_n_ctx(ctx_)) : 0;
    if (P == 0 || !ctx_ || !batch_ || P >= max_ctx) {
        return false;
    }

    llama_memory_t mem = llama_get_memory(ctx_);
    // Clean up any leftover sequences 1..n_seq_max_-1
    for (int32_t s = 1; s < n_seq_max_; ++s) {
        llama_memory_seq_rm(mem, s, -1, -1);
    }

    size_t lcp = 0;
    const size_t lim = std::min(cached_prompt_ids_.size(), P);
    while (lcp < lim && cached_prompt_ids_[lcp] == prompt_ids[lcp]) {
        ++lcp;
    }
    // Re-evaluate at least the final token P-1 so fresh logits are available
    size_t keep = std::min(lcp, P - 1);
    if (keep > 0) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(keep), -1)) {
            llama_memory_seq_rm(mem, 0, -1, -1);
            keep = 0;
        }
    } else {
        llama_memory_seq_rm(mem, 0, -1, -1);
    }

    const size_t batch_cap =
        std::max<size_t>(1, static_cast<size_t>(llama_n_batch(ctx_)));
    int32_t last_idx = -1;

    for (size_t chunk_start = keep; chunk_start < P; chunk_start += batch_cap) {
        const size_t chunk_end = std::min(P, chunk_start + batch_cap);
        llama_batch_ext_clear(batch_);
        last_idx = -1;

        for (size_t i = chunk_start; i < chunk_end; ++i) {
            int32_t idx = llama_batch_ext_add_token(batch_, 0, prompt_ids[i]);
            if (idx < 0) {
                cached_prompt_ids_.clear();
                llama_memory_clear(mem, true);
                llama_batch_ext_clear(batch_);
                return false;
            }
            llama_pos pos = static_cast<llama_pos>(i);
            if (!llama_batch_ext_set_pos(batch_, idx, &pos)) {
                cached_prompt_ids_.clear();
                llama_memory_clear(mem, true);
                llama_batch_ext_clear(batch_);
                return false;
            }
            if (i + 1 == P) {
                if (!llama_batch_ext_set_output_logits(batch_, idx, true)) {
                    cached_prompt_ids_.clear();
                    llama_memory_clear(mem, true);
                    llama_batch_ext_clear(batch_);
                    return false;
                }
                last_idx = idx;
            }
        }

        if (llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_) != 0) {
            cached_prompt_ids_.clear();
            llama_memory_clear(mem, true);
            llama_batch_ext_clear(batch_);
            return false;
        }
    }

    if (last_idx < 0) {
        cached_prompt_ids_.clear();
        llama_memory_clear(mem, true);
        llama_batch_ext_clear(batch_);
        return false;
    }

    const float *logits = llama_get_logits_ith(ctx_, last_idx);
    if (!logits) {
        cached_prompt_ids_.clear();
        llama_memory_clear(mem, true);
        llama_batch_ext_clear(batch_);
        return false;
    }
    out_last_logits.assign(logits, logits + n_vocab_);
    llama_batch_ext_clear(batch_);
    cached_prompt_ids_ = prompt_ids;
    return true;
}

std::vector<std::pair<std::string, double>>
LlamaPinyinEngine::run_beam_search(const std::vector<llama_token> &prompt_ids,
                                   const std::vector<float> &first_logits,
                                   int num_beams, int min_keep_finished,
                                   int max_steps,
                                   const std::function<bool()> &should_cancel,
                                   bool &out_ok) {
    out_ok = true;

    struct Beam {
        llama_seq_id seq_id = 0;
        int32_t batch_idx = 0;
        std::vector<llama_token> tokens;
        double score = 0.0;
    };

    const llama_pos P = static_cast<llama_pos>(prompt_ids.size());
    llama_memory_t mem = llama_get_memory(ctx_);
    const int B = std::max(1, std::min(num_beams, n_seq_max_ - 1));
    const int target_finished = std::max(1, min_keep_finished);

    auto cleanup_beam_seqs = [&]() {
        llama_batch_ext_clear(batch_);
        for (int32_t s = 1; s < n_seq_max_; ++s) {
            llama_memory_seq_rm(mem, s, -1, -1);
        }
    };
    auto abort_decode_error = [&]() {
        out_ok = false;
        cached_prompt_ids_.clear();
        llama_memory_clear(mem, true);
        llama_batch_ext_clear(batch_);
    };

    if (should_cancel && should_cancel()) {
        cleanup_beam_seqs();
        return {};
    }

    std::unordered_map<std::string, double> finished;
    auto record_finished = [&](const std::vector<llama_token> &toks, double sc) {
        std::string txt = trim_ws(detokenize_plain(toks));
        if (txt.empty() || !is_valid_utf8(txt)) return;
        auto it = finished.find(txt);
        if (it == finished.end() || sc > it->second) {
            finished[txt] = sc;
        }
    };

    // Step 0: branch from prompt logits into slots 1..B
    float lse0 = compute_logsumexp(first_logits.data(), n_vocab_);
    auto top0 = top_k_logprobs(first_logits.data(), n_vocab_, lse0,
                               std::max(B * 4, B + 16),
                               blocked_decode_tok_, true, eos_id_);

    std::vector<Beam> active;
    active.reserve(static_cast<size_t>(B));
    llama_batch_ext_clear(batch_);
    for (size_t i = 0; i < top0.size() && static_cast<int>(active.size()) < B; ++i) {
        llama_token tid = top0[i].first;
        if (tid == eos_id_ || llama_vocab_is_eog(vocab_, tid) ||
            llama_vocab_is_control(vocab_, tid)) {
            continue;
        }
        if (trim_ws(detokenize_plain({tid})).empty()) {
            continue;
        }
        double lp = static_cast<double>(top0[i].second);
        llama_seq_id sid = static_cast<llama_seq_id>(1 + static_cast<int>(active.size()));
        llama_memory_seq_rm(mem, sid, -1, -1);
        llama_memory_seq_cp(mem, 0, sid, 0, P);

        int32_t idx = llama_batch_ext_add_token(batch_, sid, tid);
        if (idx < 0) {
            abort_decode_error();
            return {};
        }
        llama_pos pos = P;
        if (!llama_batch_ext_set_pos(batch_, idx, &pos) ||
            !llama_batch_ext_set_output_logits(batch_, idx, true)) {
            abort_decode_error();
            return {};
        }

        Beam bm;
        bm.seq_id = sid;
        bm.batch_idx = idx;
        bm.tokens.push_back(tid);
        bm.score = lp;
        active.push_back(std::move(bm));
    }

    if (active.empty()) {
        cleanup_beam_seqs();
        return {};
    }
    if (should_cancel && should_cancel()) {
        cleanup_beam_seqs();
        return {};
    }
    if (llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_) != 0) {
        abort_decode_error();
        return {};
    }

    // Steps 1 .. max_steps - 1
    struct Expansion {
        double score;
        int parent_idx;
        llama_token tok;
    };

    const int expand_k = std::max(4, B * 2);
    for (int step = 1; step < max_steps && !active.empty(); ++step) {
        if (should_cancel && should_cancel()) {
            cleanup_beam_seqs();
            return {};
        }

        std::vector<Expansion> expansions;
        expansions.reserve(active.size() * static_cast<size_t>(expand_k));

        for (size_t bi = 0; bi < active.size(); ++bi) {
            const float *logits = llama_get_logits_ith(ctx_, active[bi].batch_idx);
            if (!logits) continue;
            float lse = compute_logsumexp(logits, n_vocab_);
            auto tops = top_k_logprobs(logits, n_vocab_, lse, expand_k,
                                       blocked_decode_tok_, false, LLAMA_TOKEN_NULL);
            for (const auto &[tid, lp] : tops) {
                double nsc = active[bi].score + static_cast<double>(lp);
                if (tid == eos_id_ || llama_vocab_is_eog(vocab_, tid)) {
                    record_finished(active[bi].tokens, nsc);
                } else if (!llama_vocab_is_control(vocab_, tid)) {
                    expansions.push_back({nsc, static_cast<int>(bi), tid});
                }
            }
        }

        // Check early-stop criterion
        double finish_threshold = -std::numeric_limits<double>::infinity();
        if (finished.size() >= static_cast<size_t>(target_finished)) {
            std::vector<double> fscores;
            fscores.reserve(finished.size());
            for (const auto &[_, s] : finished) fscores.push_back(s);
            std::sort(fscores.begin(), fscores.end(), std::greater<double>());
            finish_threshold = fscores[static_cast<size_t>(target_finished - 1)];
        }

        std::sort(expansions.begin(), expansions.end(),
                  [](const Expansion &a, const Expansion &b) {
                      return a.score > b.score;
                  });

        if (expansions.empty() ||
            (finished.size() >= static_cast<size_t>(target_finished) &&
             expansions[0].score <= finish_threshold)) {
            break;
        }

        std::vector<Expansion> chosen;
        chosen.reserve(static_cast<size_t>(B));
        for (size_t ei = 0;
             ei < expansions.size() && static_cast<int>(chosen.size()) < B;
             ++ei) {
            if (finished.size() >= static_cast<size_t>(target_finished) &&
                expansions[ei].score <= finish_threshold) {
                break;
            }
            chosen.push_back(expansions[ei]);
        }
        if (chosen.empty()) {
            break;
        }

        // Ref-count slots 1..B so surviving branches reuse slots in-place without needing 2*B seqs
        std::vector<int> slot_refs(static_cast<size_t>(B + 1), 0);
        for (const auto &ex : chosen) {
            const llama_seq_id psid = active[static_cast<size_t>(ex.parent_idx)].seq_id;
            if (psid >= 1 && psid <= B) {
                ++slot_refs[static_cast<size_t>(psid)];
            }
        }
        std::vector<llama_seq_id> free_slots;
        free_slots.reserve(static_cast<size_t>(B));
        for (int s = 1; s <= B; ++s) {
            if (slot_refs[static_cast<size_t>(s)] == 0) {
                llama_memory_seq_rm(mem, s, -1, -1);
                free_slots.push_back(static_cast<llama_seq_id>(s));
            }
        }

        std::vector<Beam> next_active;
        next_active.reserve(chosen.size());
        llama_batch_ext_clear(batch_);

        for (const auto &ex : chosen) {
            const auto &parent = active[static_cast<size_t>(ex.parent_idx)];
            int &rem = slot_refs[static_cast<size_t>(parent.seq_id)];
            llama_seq_id dst;
            if (rem > 1) {
                --rem;
                dst = free_slots.back();
                free_slots.pop_back();
                llama_memory_seq_rm(mem, dst, -1, -1);
                llama_memory_seq_cp(mem, parent.seq_id, dst, 0, P + step);
            } else {
                rem = 0;
                dst = parent.seq_id;
                llama_memory_seq_rm(mem, dst, P + step, -1);
            }

            int32_t idx = llama_batch_ext_add_token(batch_, dst, ex.tok);
            if (idx < 0) {
                abort_decode_error();
                return {};
            }
            llama_pos pos = P + step;
            if (!llama_batch_ext_set_pos(batch_, idx, &pos) ||
                !llama_batch_ext_set_output_logits(batch_, idx, true)) {
                abort_decode_error();
                return {};
            }

            Beam nb;
            nb.seq_id = dst;
            nb.batch_idx = idx;
            nb.tokens = parent.tokens;
            nb.tokens.push_back(ex.tok);
            nb.score = ex.score;
            next_active.push_back(std::move(nb));
        }

        if (should_cancel && should_cancel()) {
            cleanup_beam_seqs();
            return {};
        }
        if (llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_) != 0) {
            abort_decode_error();
            return {};
        }
        active = std::move(next_active);
    }

    // Include unfinished longest beams only if nothing finished
    if (finished.empty()) {
        for (const auto &bm : active) {
            record_finished(bm.tokens, bm.score - 2.0);
        }
    }

    cleanup_beam_seqs();

    std::vector<std::pair<std::string, double>> out(finished.begin(), finished.end());
    std::sort(out.begin(), out.end(), [](const auto &a, const auto &b) {
        return a.second > b.second;
    });
    return out;
}

std::vector<double> LlamaPinyinEngine::score_candidates_batched(
    const std::vector<llama_token> &prompt_ids,
    const std::vector<float> &first_logits,
    const std::vector<std::string> &candidates,
    const std::function<bool()> &should_cancel,
    bool &out_ok) {
    out_ok = true;
    std::vector<double> scores(candidates.size(), -1e6);
    if (candidates.empty()) return scores;

    const llama_pos P = static_cast<llama_pos>(prompt_ids.size());
    const llama_pos max_ctx = static_cast<llama_pos>(llama_n_ctx(ctx_));
    float lse0 = compute_logsumexp(first_logits.data(), n_vocab_);
    llama_memory_t mem = llama_get_memory(ctx_);

    struct CandSeq {
        size_t orig_idx;
        std::vector<llama_token> toks;
        double sum_lp;
        std::vector<int32_t> batch_indices;
    };

    std::vector<CandSeq> items;
    items.reserve(candidates.size());
    for (size_t i = 0; i < candidates.size(); ++i) {
        auto tids = tokenize_plain(candidates[i]);
        if (tids.empty() || tids.size() > 16) continue;
        if (P + static_cast<llama_pos>(tids.size()) > max_ctx) continue;
        if (tids[0] < 0 || tids[0] >= n_vocab_) continue;
        double s0 = static_cast<double>(first_logits[tids[0]] - lse0);
        items.push_back({i, std::move(tids), s0, {}});
    }

    const int max_seqs_per_chunk = std::max(1, std::min(n_seq_max_ - 1, 14));
    const int max_toks_per_chunk =
        std::max<int>(16, std::min<int>(56, static_cast<int>(llama_n_batch(ctx_))));
    size_t pos_cursor = 0;
    while (pos_cursor < items.size()) {
        if (should_cancel && should_cancel()) {
            llama_batch_ext_clear(batch_);
            for (int32_t s = 1; s < n_seq_max_; ++s) {
                llama_memory_seq_rm(mem, s, -1, -1);
            }
            return scores;
        }
        llama_batch_ext_clear(batch_);
        size_t chunk_end = pos_cursor;
        int tok_count = 0;
        int slot = 1;

        while (chunk_end < items.size() && slot <= max_seqs_per_chunk) {
            auto &it = items[chunk_end];
            if (tok_count + static_cast<int>(it.toks.size()) > max_toks_per_chunk &&
                chunk_end > pos_cursor) {
                break;
            }
            llama_memory_seq_rm(mem, slot, -1, -1);
            llama_memory_seq_cp(mem, 0, slot, 0, P);

            it.batch_indices.clear();
            it.batch_indices.reserve(it.toks.size());
            for (size_t k = 0; k < it.toks.size(); ++k) {
                int32_t idx = llama_batch_ext_add_token(batch_, slot, it.toks[k]);
                if (idx < 0) {
                    out_ok = false;
                    cached_prompt_ids_.clear();
                    llama_memory_clear(mem, true);
                    llama_batch_ext_clear(batch_);
                    return scores;
                }
                llama_pos p = P + static_cast<llama_pos>(k);
                if (!llama_batch_ext_set_pos(batch_, idx, &p) ||
                    !llama_batch_ext_set_output_logits(batch_, idx, true)) {
                    out_ok = false;
                    cached_prompt_ids_.clear();
                    llama_memory_clear(mem, true);
                    llama_batch_ext_clear(batch_);
                    return scores;
                }
                it.batch_indices.push_back(idx);
            }
            tok_count += static_cast<int>(it.toks.size());
            ++slot;
            ++chunk_end;
        }

        if (llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_) != 0) {
            out_ok = false;
            cached_prompt_ids_.clear();
            llama_memory_clear(mem, true);
            llama_batch_ext_clear(batch_);
            return scores;
        }

        for (size_t ci = pos_cursor; ci < chunk_end; ++ci) {
            auto &it = items[ci];
            double lp_sum = it.sum_lp;
            for (size_t k = 0; k < it.toks.size(); ++k) {
                const float *logits = llama_get_logits_ith(ctx_, it.batch_indices[k]);
                if (!logits) {
                    out_ok = false;
                    cached_prompt_ids_.clear();
                    llama_memory_clear(mem, true);
                    llama_batch_ext_clear(batch_);
                    return scores;
                }
                float lse = compute_logsumexp(logits, n_vocab_);
                llama_token nxt = (k + 1 < it.toks.size()) ? it.toks[k + 1] : eos_id_;
                if (nxt < 0 || nxt >= n_vocab_) {
                    lp_sum = -1e6;
                    break;
                }
                lp_sum += static_cast<double>(logits[nxt] - lse);
            }
            scores[it.orig_idx] = lp_sum;
        }

        llama_batch_ext_clear(batch_);
        for (int s = 1; s < slot; ++s) {
            llama_memory_seq_rm(mem, s, -1, -1);
        }
        pos_cursor = chunk_end;
    }

    return scores;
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
    auto seg_tokens = segment_pinyin(opts.py_raw, lex_.syllable_set());
    res.segments = seg_tokens;
    if (seg_tokens.empty()) {
        res.ok = true;
        return res;
    }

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
    const std::string cache_key =
        opts.ctx + "\x1f" + opts.py_raw + "\x1f" +
        std::to_string(opts.top_k) + "|" +
        (opts.use_hybrid ? "1" : "0") + "|" +
        (opts.typo_tolerant ? "1" : "0") + "|" +
        std::to_string(static_cast<int>(std::llround(opts.typo_penalty_scale * 100.0)));
    for (auto it = lru_.begin(); it != lru_.end(); ++it) {
        if (it->key == cache_key) {
            PredictResult cached = it->res;
            cached.latency_ms = 0.01;
            lru_.splice(lru_.begin(), lru_, it);
            return cached;
        }
    }

    const auto t0 = std::chrono::steady_clock::now();

    auto prompt_ids = build_prompt_ids(opts.ctx, seg_tokens);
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
    const int max_steps = std::max(
        1, std::min({std::max(1, cfg_.max_new_tokens),
                     std::max(6, static_cast<int>(seg_tokens.size()) * 2 + 2),
                     ctx_headroom}));
    int num_beams = std::min(std::max(1, cfg_.num_beams), std::max(4, top_k + 1));

    if (!opts.use_hybrid) {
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

    // Stage 3: Phonetic Consistency Filter
    struct PoolMeta {
        double boost = 0.0;
        double fuzzy_pen = 0.0;
        double abbrev_pen = 0.0;
        double typo_cost = 0.0;
        double net() const { return boost - fuzzy_pen - abbrev_pen - typo_cost; }
    };
    std::unordered_map<std::string, PoolMeta> pool_meta;

    for (const auto &c : beam_cands) {
        auto exact_m = lex_.match_pinyin_to_hanzi(c, opts.py_raw);
        if (exact_m.matched) {
            double exact_b = lex_.lookup_exact_boost(c, pp.py_clean);
            double lex_b = 0.0;
            auto lit = lex_map.find(c);
            if (lit != lex_map.end() && lit->second.fuzzy_penalty == 0.0) {
                lex_b = lit->second.boost;
            }
            pool_meta[c] = {std::max(exact_b, lex_b), 0.0,
                            1.2 * exact_m.n_abbrevs, 0.0};
        } else if (opts.typo_tolerant) {
            auto typo_m = lex_.match_pinyin_to_hanzi_typo(c, opts.py_raw, 2);
            if (typo_m.matched) {
                pool_meta[c] = {0.0, 0.0, 1.2 * typo_m.n_abbrevs,
                                typo_m.typo_cost * opts.typo_penalty_scale};
            } else if (auto lit = lex_map.find(c); lit != lex_map.end()) {
                pool_meta[c] = {lit->second.boost, lit->second.fuzzy_penalty,
                                1.2 * lit->second.n_abbrevs, 0.0};
            }
        } else if (auto lit = lex_map.find(c); lit != lex_map.end()) {
            pool_meta[c] = {lit->second.boost, lit->second.fuzzy_penalty,
                            1.2 * lit->second.n_abbrevs, 0.0};
        }
    }

    for (const auto &it : lex_recalls) {
        if (!pool_meta.count(it.word) && is_valid_utf8(it.word)) {
            pool_meta[it.word] = {it.boost, it.fuzzy_penalty,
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
    std::unordered_set<std::string> beam_keep_set;
    for (const auto &c : beam_cands) {
        if (pool_meta.count(c) && beam_keep_set.insert(c).second) {
            beam_keep.push_back(c);
        }
    }
    std::vector<std::string> lex_extra;
    for (const auto &[w, _] : pool_meta) {
        if (!beam_keep_set.count(w)) {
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

    std::vector<std::pair<double, std::string>> ranked;
    ranked.reserve(cand_list.size());
    for (const auto &c : cand_list) {
        double total = lm_scores[c] + pool_meta[c].net();
        ranked.emplace_back(total, c);
    }
    std::sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &b) {
        return a.first > b.first;
    });

    for (size_t i = 0; i < ranked.size() && static_cast<int>(i) < top_k; ++i) {
        res.candidates.push_back(ranked[i].second);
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
