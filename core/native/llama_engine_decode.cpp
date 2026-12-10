#include "llama_engine.hpp"
#include "llama_engine_internal.hpp"

#include <algorithm>
#include <cmath>
#include <limits>
#include <queue>
#include <unordered_map>
#include <vector>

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

} // namespace

using detail::is_valid_utf8;
using detail::trim_ws;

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

llama_token LlamaPinyinEngine::resolve_scheme_token(const std::string &scheme) const {
    if (scheme == "chiboard") {
        return scheme_chiboard_id_ != LLAMA_TOKEN_NULL ? scheme_chiboard_id_ : scheme_quanpin_id_;
    }
    if (scheme == "xiaohe" || scheme == "moqi") {
        return scheme_xiaohe_id_ != LLAMA_TOKEN_NULL ? scheme_xiaohe_id_ : scheme_quanpin_id_;
    }
    if (scheme == "ziranma") {
        return scheme_ziranma_id_ != LLAMA_TOKEN_NULL ? scheme_ziranma_id_ : scheme_quanpin_id_;
    }
    if (scheme == "microsoft" || scheme == "sogou") {
        return scheme_microsoft_id_ != LLAMA_TOKEN_NULL ? scheme_microsoft_id_ : scheme_quanpin_id_;
    }
    return scheme_quanpin_id_;
}

std::vector<llama_token> LlamaPinyinEngine::build_prompt_ids(
    const std::string &ctx, const std::vector<std::string> &seg_tokens,
    const std::string &scheme) const {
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
    const llama_token scheme_tok = resolve_scheme_token(scheme);
    const size_t n_struct = (scheme_tok != LLAMA_TOKEN_NULL) ? 4 : 3;
    const size_t eff_gen_toks =
        (scheme == "chiboard")
            ? static_cast<size_t>(std::max(56, cfg_.max_new_tokens))
            : static_cast<size_t>(std::max(16, std::max(1, cfg_.max_new_tokens)));
    const size_t reserve_gen = n_struct + eff_gen_toks + 4;
    const size_t max_prompt_body =
        (actual_n_ctx > reserve_gen)
            ? (actual_n_ctx - reserve_gen)
            : (actual_n_ctx > 4 ? actual_n_ctx - 4 : 1);
    const size_t total_budget = std::min<size_t>(264, max_prompt_body);
    if (py_ids.size() > total_budget) {
        py_ids.resize(total_budget);
    }

    const size_t ctx_budget =
        (py_ids.size() < total_budget)
            ? std::min<size_t>(128, total_budget - py_ids.size())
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
    prompt.reserve(n_struct + ctx_ids.size() + py_ids.size());
    prompt.push_back(ctx_id_);
    prompt.insert(prompt.end(), ctx_ids.begin(), ctx_ids.end());
    if (scheme_tok != LLAMA_TOKEN_NULL) {
        prompt.push_back(scheme_tok);
    }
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

    const size_t max_cand_toks =
        static_cast<size_t>(std::max(24, cfg_.max_new_tokens));
    std::vector<CandSeq> items;
    items.reserve(candidates.size());
    for (size_t i = 0; i < candidates.size(); ++i) {
        auto tids = tokenize_plain(candidates[i]);
        if (tids.empty() || tids.size() > max_cand_toks) continue;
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

} // namespace qwen_pinyin
